package site.webbing.audiorec

import android.content.Context
import android.media.AudioAttributes
import android.media.MediaPlayer
import android.net.Uri
import android.os.ParcelFileDescriptor
import android.util.Log
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import java.io.File
import java.io.FileInputStream

private const val POSITION_TICK_MS = 200L
private const val PREPARE_TIMEOUT_MS = 10_000L
private const val TAG = "AudioPlayerController"

class AudioPlayerController(
    private val context: Context,
    private val scope: CoroutineScope,
    private val onError: (String) -> Unit,
) {
    private var mediaPlayer: MediaPlayer? = null
    private var activePfd: ParcelFileDescriptor? = null
    private var activeFis: FileInputStream? = null
    private var activeTempFile: File? = null
    private var prepareJob: Job? = null
    private var tickJob: Job? = null
    private var currentPath: String? = null

    /**
     * 切换播放：未播放此文件则开始播放，正在播放则暂停，已暂停则继续。
     */
    fun toggle(path: String, contentUri: String? = null) {
        when (val status = PlaybackStateStore.status.value) {
            is PlaybackStatus.Playing -> {
                if (status.path == path) pause() else play(path, contentUri)
            }
            is PlaybackStatus.Paused -> {
                if (status.path == path) resume() else play(path, contentUri)
            }
            PlaybackStatus.Idle -> play(path, contentUri)
        }
    }

    fun stop() {
        prepareJob?.cancel()
        prepareJob = null
        cancelTick()
        mediaPlayer?.let {
            runCatching { it.reset() }
            runCatching { it.release() }
        }
        mediaPlayer = null
        runCatching { activePfd?.close() }
        activePfd = null
        runCatching { activeFis?.close() }
        activeFis = null
        runCatching { activeTempFile?.delete() }
        activeTempFile = null
        currentPath = null
        PlaybackStateStore.update(PlaybackStatus.Idle)
    }

    fun release() {
        stop()
    }

    /**
     * 三级兜底播放（在 IO 线程同步 prepare，避免 MagicOS 上 MediaPlayer.prepareAsync(contentUri)
     * 静默卡死无反应）：
     * 1. 通过 ContentResolver.openFileDescriptor(uri, "r") 拿 FileDescriptor 直接播放；
     * 2. 尝试直接打开本地路径 FileInputStream(path).fd；
     * 3. 通过 openInputStream(uri) 拷贝到应用私有缓存文件后播放（播完自动清理）。
     */
    private fun play(path: String, contentUri: String? = null) {
        stop()
        currentPath = path

        prepareJob = scope.launch {
            val prepared = try {
                withTimeout(PREPARE_TIMEOUT_MS) {
                    withContext(Dispatchers.IO) {
                        prepareWithFallbacks(path, contentUri)
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.e(TAG, "prepare failed for path=$path uri=$contentUri", e)
                onError("播放失败：${e.message ?: "无法读取音频文件"}")
                stop()
                return@launch
            }

            if (!isActive || currentPath != path) {
                prepared.release()
                return@launch
            }

            mediaPlayer = prepared.player
            activePfd = prepared.pfd
            activeFis = prepared.fis
            activeTempFile = prepared.tempFile

            prepared.player.setOnCompletionListener {
                stop()
            }
            prepared.player.setOnErrorListener { _, what, extra ->
                Log.e(TAG, "MediaPlayer error: what=$what extra=$extra path=$path")
                onError("播放出错（$what/$extra）")
                stop()
                true
            }

            try {
                prepared.player.start()
                val duration = prepared.player.duration.coerceAtLeast(0)
                PlaybackStateStore.update(
                    PlaybackStatus.Playing(
                        path = path,
                        positionMs = 0,
                        durationMs = duration,
                    ),
                )
                startTick()
            } catch (e: Exception) {
                Log.e(TAG, "player.start failed", e)
                onError("播放启动失败：${e.localizedMessage ?: "未知错误"}")
                stop()
            }
        }
    }

    private data class PreparedPlayback(
        val player: MediaPlayer,
        val pfd: ParcelFileDescriptor? = null,
        val fis: FileInputStream? = null,
        val tempFile: File? = null,
    ) {
        fun release() {
            runCatching { player.reset() }
            runCatching { player.release() }
            runCatching { pfd?.close() }
            runCatching { fis?.close() }
            runCatching { tempFile?.delete() }
        }
    }

    private fun prepareWithFallbacks(path: String, contentUri: String?): PreparedPlayback {
        val uriString = when {
            !contentUri.isNullOrBlank() -> contentUri
            path.startsWith("content://") -> path
            else -> null
        }
        val errors = mutableListOf<String>()

        // 1. 优先用 ParcelFileDescriptor 打开 MediaStore content://（绕开 OEM MediaPlayer URI 兼容坑）
        if (uriString != null) {
            try {
                val uri = Uri.parse(uriString)
                val pfd = context.contentResolver.openFileDescriptor(uri, "r")
                    ?: throw IllegalStateException("openFileDescriptor 返回空")
                val player = newConfiguredPlayer()
                try {
                    player.setDataSource(pfd.fileDescriptor)
                    player.prepare()
                    return PreparedPlayback(player = player, pfd = pfd)
                } catch (e: Exception) {
                    runCatching { player.release() }
                    runCatching { pfd.close() }
                    throw e
                }
            } catch (e: Exception) {
                Log.w(TAG, "Tier 1 (ParcelFileDescriptor) failed: ${e.message}")
                errors.add("FD:${e.message}")
            }
        }

        // 2. 尝试直接通过本地文件路径 FileInputStream 打开
        if (!path.startsWith("content://")) {
            val file = File(path)
            if (file.exists() && file.isFile && file.canRead() && file.length() > 0L) {
                try {
                    val fis = FileInputStream(file)
                    val player = newConfiguredPlayer()
                    try {
                        player.setDataSource(fis.fd)
                        player.prepare()
                        return PreparedPlayback(player = player, fis = fis)
                    } catch (e: Exception) {
                        runCatching { player.release() }
                        runCatching { fis.close() }
                        throw e
                    }
                } catch (e: Exception) {
                    Log.w(TAG, "Tier 2 (FileInputStream) failed: ${e.message}")
                    errors.add("File:${e.message}")
                }
            }
        }

        // 3. 终极兜底：通过 ContentResolver.openInputStream 拷贝到私有缓存再播放
        if (uriString != null) {
            try {
                val uri = Uri.parse(uriString)
                val tmpDir = File(context.cacheDir, "play_tmp").apply { mkdirs() }
                val tmpFile = File(tmpDir, "play_${System.currentTimeMillis()}.m4a")
                val copied = context.contentResolver.openInputStream(uri)?.use { input ->
                    tmpFile.outputStream().use { out ->
                        input.copyTo(out, 64 * 1024)
                    }
                } ?: throw IllegalStateException("openInputStream 返回空")
                if (copied <= 0L) {
                    tmpFile.delete()
                    throw IllegalStateException("音频文件为空")
                }
                val player = newConfiguredPlayer()
                try {
                    player.setDataSource(tmpFile.absolutePath)
                    player.prepare()
                    return PreparedPlayback(player = player, tempFile = tmpFile)
                } catch (e: Exception) {
                    runCatching { player.release() }
                    runCatching { tmpFile.delete() }
                    throw e
                }
            } catch (e: Exception) {
                Log.w(TAG, "Tier 3 (cache fallback) failed: ${e.message}")
                errors.add("Cache:${e.message}")
            }
        }

        throw IllegalStateException(
            errors.lastOrNull()?.take(80) ?: "文件不存在或无读取权限",
        )
    }

    private fun newConfiguredPlayer(): MediaPlayer =
        MediaPlayer().apply {
            setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
        }

    private fun pause() {
        val player = mediaPlayer ?: return
        val path = currentPath ?: return
        try {
            player.pause()
            cancelTick()
            val duration = player.duration.coerceAtLeast(0)
            PlaybackStateStore.update(
                PlaybackStatus.Paused(
                    path = path,
                    positionMs = player.currentPosition.coerceAtLeast(0),
                    durationMs = duration,
                ),
            )
        } catch (_: IllegalStateException) {
            stop()
        }
    }

    private fun resume() {
        val player = mediaPlayer ?: return
        val path = currentPath ?: return
        try {
            player.start()
            val duration = player.duration.coerceAtLeast(0)
            PlaybackStateStore.update(
                PlaybackStatus.Playing(
                    path = path,
                    positionMs = player.currentPosition.coerceAtLeast(0),
                    durationMs = duration,
                ),
            )
            startTick()
        } catch (_: IllegalStateException) {
            stop()
        }
    }

    private fun startTick() {
        cancelTick()
        tickJob = scope.launch {
            while (isActive) {
                delay(POSITION_TICK_MS)
                val player = mediaPlayer ?: break
                val path = currentPath ?: break
                val position = runCatching { player.currentPosition }.getOrNull() ?: break
                val duration = runCatching { player.duration }.getOrNull() ?: 0
                if (PlaybackStateStore.status.value is PlaybackStatus.Playing) {
                    PlaybackStateStore.update(
                        PlaybackStatus.Playing(
                            path = path,
                            positionMs = position.coerceAtLeast(0),
                            durationMs = duration.coerceAtLeast(0),
                        ),
                    )
                }
            }
        }
    }

    private fun cancelTick() {
        tickJob?.cancel()
        tickJob = null
    }
}
