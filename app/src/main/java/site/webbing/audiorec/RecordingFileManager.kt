package site.webbing.audiorec

import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.util.Log
import java.io.File
import java.io.InputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

private const val RECORDING_DIRECTORY = "recordings"
private const val PUBLIC_MUSIC_SUBDIR = "imaRec"
private const val TAG = "RecordingFileManager"

/**
 * 录音文件元数据。
 *
 * [folderId] 为该文件归属的知识库文件夹 ID：
 * - 新录音创建时会把当前选中的文件夹 ID 写入文件名，[folderId] 从文件名解析得到
 * - 文件名中没有文件夹 ID 时，[folderId] 为空字符串，表示上传到知识库根目录（未分类）
 *
 * [contentUri] 非空表示该文件通过 Android 10+ MediaStore 保存在手机公共目录 `Music/imaRec/`（手机只存 1 份，便于 Syncthing 同步）。
 * [noteLabel] 为文件名中嵌入的地点或用户手动添加的备注文字（如「王总谈合作」），为空表示无备注。
 */
data class RecordingFile(
    val name: String,
    val path: String,
    val lastModifiedMillis: Long,
    val sizeBytes: Long,
    val folderId: String = "",
    val contentUri: String? = null,
    val noteLabel: String = "",
)

class RecordingFileManager(private val context: Context) {
    private val fileNameFormat = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US)

    /**
     * 在应用私有录音目录创建正在录制的临时 `.m4a` 文件。
     * 录音结束后若开启了「保存到公共目录 Music/imaRec」，会调用 [publishToPublicMusic]
     * 将其原子移入公共目录并删除私有临时文件，确保手机只保留 1 份文件。
     */
    fun createRecordingFile(folderId: String = "", locationLabel: String = ""): File {
        val directory = recordingsDirectory()
        if (!directory.exists()) {
            directory.mkdirs()
        }
        val base = "REC_${fileNameFormat.format(Date())}"
        val cleanLabel = sanitizeLocationLabel(locationLabel)
        val withLabel = if (cleanLabel.isEmpty()) base else "${base}_$cleanLabel"
        val name = if (folderId.isBlank()) "$withLabel.m4a" else "${withLabel}_f$folderId.m4a"
        return File(directory, name)
    }

    /**
     * 把文件名中嵌入的文件夹 ID 重写为 [newFolderId] 并 rename 磁盘文件。
     * 必须在 MediaRecorder.stop() 关闭文件之后、发布到公共目录之前调用。
     */
    fun retagFolderId(file: File, newFolderId: String): File {
        if (!file.exists()) return file
        val oldName = file.name
        if (!oldName.endsWith(".m4a", ignoreCase = true)) return file
        val stem = oldName.removeSuffix(".m4a")
        val idx = stem.lastIndexOf("_f")
        val base = if (idx >= 0) stem.substring(0, idx) else stem
        val newName = if (newFolderId.isBlank()) "$base.m4a" else "${base}_f$newFolderId.m4a"
        if (newName == oldName) return file
        val target = File(file.parentFile, newName)
        return if (file.renameTo(target)) target else file
    }

    /**
     * Android 10+ (API 29+)：将已结束录制的临时 `.m4a` 移入公共目录 `Music/imaRec/`（通过 MediaStore，
     * 无需高危存储权限），确认写入成功后立即删除私有临时文件，手机只存 1 份，方便 Syncthing-Fork 直接同步。
     *
     * 若系统版本低于 Android 10 或写入异常，则保留原私有文件并返回，确保绝不丢失录音。
     */
    fun publishToPublicMusic(tempFile: File): File {
        if (!tempFile.exists() || tempFile.length() <= 0L) return tempFile
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return tempFile

        val resolver = context.contentResolver
        val relativePath = "${Environment.DIRECTORY_MUSIC}/$PUBLIC_MUSIC_SUBDIR"
        val values = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, tempFile.name)
            put(MediaStore.MediaColumns.MIME_TYPE, "audio/mp4")
            put(MediaStore.MediaColumns.RELATIVE_PATH, relativePath)
            put(MediaStore.MediaColumns.IS_PENDING, 1)
        }

        val uri = try {
            resolver.insert(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, values)
        } catch (e: Exception) {
            Log.e(TAG, "publishToPublicMusic insert failed", e)
            null
        } ?: return tempFile

        return try {
            var copiedBytes = 0L
            resolver.openOutputStream(uri)?.use { out ->
                tempFile.inputStream().use { input ->
                    copiedBytes = input.copyTo(out, 64 * 1024)
                }
            } ?: throw IllegalStateException("openOutputStream returned null")

            if (copiedBytes <= 0L) {
                throw IllegalStateException("copiedBytes=0")
            }

            val doneValues = ContentValues().apply {
                put(MediaStore.MediaColumns.IS_PENDING, 0)
            }
            resolver.update(uri, doneValues, null, null)

            val publicPath = queryMediaStorePath(uri)
            // 公共目录写入成功，删除私有临时文件，保持手机仅存 1 份
            val deleted = tempFile.delete()
            Log.d(TAG, "publishToPublicMusic ok: uri=$uri path=$publicPath bytes=$copiedBytes deletedTemp=$deleted")
            if (!publicPath.isNullOrBlank()) {
                File(publicPath)
            } else {
                tempFile
            }
        } catch (e: Exception) {
            Log.e(TAG, "publishToPublicMusic copy failed, rolling back uri=$uri", e)
            runCatching { resolver.delete(uri, null, null) }
            tempFile
        }
    }

    /**
     * 列出当前已落盘的录音文件（合并公共目录 `Music/imaRec/` 与私有目录遗留录音，按修改时间倒序）。
     */
    fun listRecordings(folderId: String? = null): List<RecordingFile> {
        val activeRecordingPath = when (val status = RecordingStateStore.status.value) {
            is RecordingStatus.Recording -> status.file.absolutePath
            is RecordingStatus.Paused -> status.file.absolutePath
            is RecordingStatus.Monitoring -> null
            RecordingStatus.Idle -> null
        }

        val merged = ArrayList<RecordingFile>()
        val seenNames = HashSet<String>()

        // 1. Android 10+ 公共目录 Music/imaRec/ 中的录音（本应用创建）
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            for (rec in listPublicMusicRecordings()) {
                if (rec.path == activeRecordingPath) continue
                if (seenNames.add(rec.name)) {
                    merged.add(rec)
                }
            }
        }

        // 2. 应用私有目录中的遗留录音（排除正在写入的文件以及已出现在公共目录的同名项）
        val directory = recordingsDirectory()
        if (directory.exists()) {
            directory
                .listFiles { file -> file.isFile && file.extension.equals("m4a", ignoreCase = true) }
                .orEmpty()
                .filter { it.absolutePath != activeRecordingPath }
                .forEach { file ->
                    if (seenNames.add(file.name)) {
                        merged.add(file.toRecordingFile())
                    }
                }
        }

        return merged
            .sortedByDescending { it.lastModifiedMillis }
            .filter { rec ->
                when (folderId) {
                    null -> true
                    "" -> rec.folderId.isBlank()
                    else -> rec.folderId == folderId
                }
            }
    }

    /** 删除单条录音（自动适配 MediaStore 公共文件与私有文件）。 */
    fun deleteRecording(recording: RecordingFile): Boolean {
        val uriStr = recording.contentUri
        if (!uriStr.isNullOrBlank()) {
            val deleted = runCatching {
                context.contentResolver.delete(Uri.parse(uriStr), null, null) > 0
            }.getOrDefault(false)
            if (deleted) return true
        }
        val file = File(recording.path)
        return file.exists() && file.delete()
    }

    /** 删除指定文件夹下的全部已落盘录音文件。 */
    fun deleteRecordings(folderId: String): List<RecordingFile> {
        val targets = listRecordings(folderId)
        val deleted = mutableListOf<RecordingFile>()
        for (rec in targets) {
            if (deleteRecording(rec)) {
                deleted.add(rec)
            }
        }
        return deleted
    }

    /**
     * 为指定录音添加或修改备注（重写文件名中的 `<label>` 段，保留时间戳与 `_f<folderId>`）。
     * 传空串可清除备注。返回重命名后的 [RecordingFile]；失败返回 null。
     */
    fun updateNoteLabel(recording: RecordingFile, newNote: String): RecordingFile? {
        val newName = buildRenamedFileName(recording.name, newNote)
        if (newName == recording.name) return recording

        val uriStr = recording.contentUri
        if (!uriStr.isNullOrBlank() && Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val uri = Uri.parse(uriStr)
            return try {
                val values = ContentValues().apply {
                    put(MediaStore.MediaColumns.DISPLAY_NAME, newName)
                }
                val rows = context.contentResolver.update(uri, values, null, null)
                if (rows <= 0) return null
                val updatedPath = queryMediaStorePath(uri).takeUnless { it.isNullOrBlank() }
                    ?: recording.path
                recording.copy(
                    name = newName,
                    path = updatedPath,
                    noteLabel = parseNoteLabelFromName(newName),
                )
            } catch (e: Exception) {
                Log.e(TAG, "updateNoteLabel via MediaStore failed", e)
                null
            }
        }

        val oldFile = File(recording.path)
        if (!oldFile.exists()) return null
        val target = File(oldFile.parentFile, newName)
        if (target.exists()) return null
        return if (oldFile.renameTo(target)) {
            recording.copy(
                name = newName,
                path = target.absolutePath,
                noteLabel = parseNoteLabelFromName(newName),
            )
        } else {
            null
        }
    }

    /** 打开录音输入流（同时支持 MediaStore 公共文件与私有文件）。 */
    fun openInputStream(recording: RecordingFile): InputStream? {
        val uriStr = recording.contentUri
        if (!uriStr.isNullOrBlank()) {
            val stream = runCatching {
                context.contentResolver.openInputStream(Uri.parse(uriStr))
            }.getOrNull()
            if (stream != null) return stream
        }
        val file = File(recording.path)
        return if (file.exists() && file.canRead()) file.inputStream() else null
    }

    /**
     * 获取可供上传/转写读取的本地 [File]：
     * - 若路径可直接读取则直接返回；
     * - 否则从 [RecordingFile.contentUri] 复制到应用缓存目录供上传器读取（保持原文件名）。
     */
    fun resolveReadableFileForUpload(recording: RecordingFile): File? {
        val direct = File(recording.path)
        if (direct.exists() && direct.isFile && direct.canRead() && direct.length() > 0L) {
            return direct
        }
        val uriStr = recording.contentUri ?: return null
        return try {
            val tmpDir = File(context.cacheDir, "upload_tmp").apply { mkdirs() }
            val tmpFile = File(tmpDir, recording.name)
            context.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                tmpFile.outputStream().use { out ->
                    input.copyTo(out, 64 * 1024)
                }
            } ?: return null
            tmpFile.takeIf { it.exists() && it.length() > 0L }
        } catch (e: Exception) {
            Log.e(TAG, "resolveReadableFileForUpload failed", e)
            null
        }
    }

    private fun listPublicMusicRecordings(): List<RecordingFile> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.Q) return emptyList()
        val result = ArrayList<RecordingFile>()
        val projection = arrayOf(
            MediaStore.MediaColumns._ID,
            MediaStore.MediaColumns.DISPLAY_NAME,
            MediaStore.MediaColumns.DATA,
            MediaStore.MediaColumns.DATE_MODIFIED,
            MediaStore.MediaColumns.SIZE,
        )
        val selection = "${MediaStore.MediaColumns.RELATIVE_PATH} LIKE ? AND ${MediaStore.MediaColumns.IS_PENDING} = 0"
        val args = arrayOf("${Environment.DIRECTORY_MUSIC}/$PUBLIC_MUSIC_SUBDIR%")
        val sortOrder = "${MediaStore.MediaColumns.DATE_MODIFIED} DESC"

        try {
            context.contentResolver.query(
                MediaStore.Audio.Media.EXTERNAL_CONTENT_URI,
                projection,
                selection,
                args,
                sortOrder,
            )?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns._ID)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DISPLAY_NAME)
                val dataCol = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                val modCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.DATE_MODIFIED)
                val sizeCol = cursor.getColumnIndexOrThrow(MediaStore.MediaColumns.SIZE)

                while (cursor.moveToNext()) {
                    val name = cursor.getString(nameCol).orEmpty()
                    if (!name.endsWith(".m4a", ignoreCase = true)) continue
                    val size = cursor.getLong(sizeCol)
                    if (size <= 0L) continue
                    val id = cursor.getLong(idCol)
                    val uri = ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, id)
                    val dataPath = if (dataCol >= 0) cursor.getString(dataCol).orEmpty() else ""
                    val modMs = cursor.getLong(modCol) * 1000L
                    result.add(
                        RecordingFile(
                            name = name,
                            path = dataPath.ifBlank { uri.toString() },
                            lastModifiedMillis = modMs,
                            sizeBytes = size,
                            folderId = parseFolderIdFromName(name),
                            contentUri = uri.toString(),
                            noteLabel = parseNoteLabelFromName(name),
                        ),
                    )
                }
            }
        } catch (e: Exception) {
            Log.e(TAG, "listPublicMusicRecordings failed", e)
        }
        return result
    }

    private fun queryMediaStorePath(uri: Uri): String? {
        return try {
            context.contentResolver.query(
                uri,
                arrayOf(MediaStore.MediaColumns.DATA),
                null,
                null,
                null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) {
                    val col = cursor.getColumnIndex(MediaStore.MediaColumns.DATA)
                    if (col >= 0) cursor.getString(col) else null
                } else {
                    null
                }
            }
        } catch (_: Exception) {
            null
        }
    }

    private fun File.toRecordingFile(): RecordingFile =
        RecordingFile(
            name = name,
            path = absolutePath,
            lastModifiedMillis = lastModified(),
            sizeBytes = length(),
            folderId = parseFolderIdFromName(name),
            contentUri = null,
            noteLabel = parseNoteLabelFromName(name),
        )

    private fun recordingsDirectory(): File {
        val musicDirectory = context.getExternalFilesDir(Environment.DIRECTORY_MUSIC) ?: context.filesDir
        return File(musicDirectory, RECORDING_DIRECTORY)
    }

    companion object {
        private val REC_STEM_REGEX = Regex("^REC_(\\d{8}_\\d{6})(?:_(.+))?$")

        /** 从文件名中解析归属的文件夹 ID。 */
        fun parseFolderIdFromName(name: String): String {
            if (!name.endsWith(".m4a", ignoreCase = true)) return ""
            val stem = name.removeSuffix(".m4a")
            val idx = stem.lastIndexOf("_f")
            if (idx < 0) return ""
            return stem.substring(idx + 2)
        }

        /** 从文件名 `REC_yyyyMMdd_HHmmss_<备注>[_f<folderId>].m4a` 中提取用户备注/地点。 */
        fun parseNoteLabelFromName(name: String): String {
            if (!name.endsWith(".m4a", ignoreCase = true)) return ""
            val stem = name.removeSuffix(".m4a")
            val idx = stem.lastIndexOf("_f")
            val base = if (idx >= 0) stem.substring(0, idx) else stem
            val match = REC_STEM_REGEX.matchEntire(base) ?: return ""
            return match.groupValues.getOrNull(2).orEmpty().trim()
        }

        /** 按原文件名构造更新备注后的新文件名，保留时间戳和 `_f<folderId>`。 */
        fun buildRenamedFileName(oldName: String, newNote: String): String {
            if (!oldName.endsWith(".m4a", ignoreCase = true)) return oldName
            val folderId = parseFolderIdFromName(oldName)
            val stem = oldName.removeSuffix(".m4a")
            val idx = stem.lastIndexOf("_f")
            val base = if (idx >= 0) stem.substring(0, idx) else stem
            val match = REC_STEM_REGEX.matchEntire(base)
            val prefix = if (match != null) "REC_${match.groupValues[1]}" else base
            val cleanNote = sanitizeLocationLabel(newNote)
            val withNote = if (cleanNote.isEmpty()) prefix else "${prefix}_$cleanNote"
            return if (folderId.isBlank()) "$withNote.m4a" else "${withNote}_f$folderId.m4a"
        }

        /**
         * 清洗地点或用户备注，确保可安全嵌入文件名且不破坏 folderId 解析。
         */
        fun sanitizeLocationLabel(label: String): String {
            if (label.isBlank()) return ""
            val sanitized = buildString {
                label.forEach { ch ->
                    when {
                        ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '-' -> append(ch)
                        ch.code in 0x4E00..0x9FFF ||
                            ch.code in 0x3400..0x4DBF ||
                            ch.code in 0x3000..0x303F ||
                            ch.code in 0xFF00..0xFFEF -> append(ch)
                        else -> append('_')
                    }
                }
            }
            val noFolderSep = sanitized.replace("_f", "__")
            return noFolderSep.trim('_')
        }
    }
}
