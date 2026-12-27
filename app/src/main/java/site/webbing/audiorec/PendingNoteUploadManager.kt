package site.webbing.audiorec

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID
import java.util.concurrent.atomic.AtomicInteger

/**
 * 跟踪 MainActivity 是否位于前台，用于判断录音结束后应直接弹窗还是静默/走通知栏交互。
 */
object AppForegroundTracker {
    @Volatile
    var isForeground: Boolean = false
        private set

    fun onResumed() {
        isForeground = true
    }

    fun onPaused() {
        isForeground = false
    }
}

/**
 * 单条等待用户补充备注的录音任务。
 *
 * - [willAutoUpload] = true：自动上传已开启且非隐私模式，倒计时结束后自动按当前名称上传；
 *   弹窗打开或输入期间 [countdownPaused] = true，避免打字一半被提前上传。
 * - [willAutoUpload] = false：隐私模式或关闭自动上传且用户手动停止录音，仅弹出备注框
 *   帮助修改本地文件名（无倒计时、不触发上传）。
 */
data class PendingNoteTask(
    val id: String,
    val recording: RecordingFile,
    val overrideFolderId: String?,
    val folderName: String,
    val willAutoUpload: Boolean,
    val remainingSeconds: Int,
    val totalSeconds: Int,
    val countdownPaused: Boolean = false,
    val notificationId: Int = 0,
)

/**
 * 管理「上传前备注等待」倒计时、本地模式备注弹窗以及通知栏直接回复的统一协调器。
 */
class PendingNoteUploadManager private constructor(private val context: Context) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val fileManager = RecordingFileManager(context)
    private val notificationHelper = NotificationHelper(context)
    private val uploadStateStore = ImaUploadStateStore.get(context)

    private val _tasks = MutableStateFlow<List<PendingNoteTask>>(emptyList())
    val tasks: StateFlow<List<PendingNoteTask>> = _tasks.asStateFlow()

    private val _activeDialogTaskId = MutableStateFlow<String?>(null)
    val activeDialogTaskId: StateFlow<String?> = _activeDialogTaskId.asStateFlow()

    /** 当备注重命名或任务完成引起本地列表变化时发出信号，通知 ViewModel 刷新列表。 */
    private val _recordingsChanged = MutableSharedFlow<Unit>(extraBufferCapacity = 8)
    val recordingsChanged: SharedFlow<Unit> = _recordingsChanged.asSharedFlow()

    private val tickerJobs = mutableMapOf<String, Job>()
    private val notificationIdSeq = AtomicInteger(NOTE_NOTIFICATION_ID_START)

    /**
     * 自动上传模式下的延迟入队：先发高优先级通知（支持通知栏直接回复/立即上传），
     * 若 APP 在前台且当前未打开其他备注弹窗，则自动弹出备注框并暂停倒计时。
     */
    fun enqueuePendingUpload(
        recording: RecordingFile,
        overrideFolderId: String?,
        folderName: String,
        delaySeconds: Int,
    ) {
        val safeDelay = delaySeconds.coerceAtLeast(1)
        val taskId = UUID.randomUUID().toString()
        val notifId = nextNotificationId()
        val shouldAutoOpenDialog = AppForegroundTracker.isForeground && _activeDialogTaskId.value == null
        val task = PendingNoteTask(
            id = taskId,
            recording = recording,
            overrideFolderId = overrideFolderId,
            folderName = folderName,
            willAutoUpload = true,
            remainingSeconds = safeDelay,
            totalSeconds = safeDelay,
            countdownPaused = shouldAutoOpenDialog,
            notificationId = notifId,
        )
        _tasks.value = _tasks.value + task
        if (shouldAutoOpenDialog) {
            _activeDialogTaskId.value = taskId
        }
        notificationHelper.showPendingNoteNotification(task)
        startCountdown(taskId)
        _recordingsChanged.tryEmit(Unit)
    }

    /**
     * 隐私模式 / 关闭自动上传时，用户手动停止录音后的本地备注提示（无倒计时、不上传）。
     * 仅在 APP 处于前台时弹出，避免后台停录导致隔很久打开 APP 时弹出过时对话框。
     */
    fun enqueueLocalNotePrompt(
        recording: RecordingFile,
        folderName: String,
    ) {
        _recordingsChanged.tryEmit(Unit)
        if (!AppForegroundTracker.isForeground) return
        val taskId = UUID.randomUUID().toString()
        val task = PendingNoteTask(
            id = taskId,
            recording = recording,
            overrideFolderId = null,
            folderName = folderName,
            willAutoUpload = false,
            remainingSeconds = 0,
            totalSeconds = 0,
            countdownPaused = true,
            notificationId = 0,
        )
        _tasks.value = _tasks.value + task
        if (_activeDialogTaskId.value == null) {
            _activeDialogTaskId.value = taskId
        }
    }

    /** 打开指定任务的备注弹窗并自动暂停倒计时。 */
    fun openDialog(taskId: String) {
        val target = _tasks.value.firstOrNull { it.id == taskId } ?: return
        updateTask(taskId) { it.copy(countdownPaused = true) }
        _activeDialogTaskId.value = target.id
    }

    /** 弹窗打开时确保倒计时处于暂停态，防止打字过程中超时误传。 */
    fun pauseCountdown(taskId: String) {
        updateTask(taskId) { it.copy(countdownPaused = true) }
    }

    /**
     * 收起备注弹窗（点「稍后写」或空白处取消）：
     * - 自动上传任务：恢复倒计时，卡片继续显示剩余秒数；
     * - 本地模式任务：直接关闭并移除提示（保留默认本地文件名）。
     */
    fun dismissDialog(taskId: String) {
        val task = _tasks.value.firstOrNull { it.id == taskId }
        if (_activeDialogTaskId.value == taskId) {
            _activeDialogTaskId.value = null
        }
        if (task == null) return
        if (task.willAutoUpload) {
            updateTask(taskId) { it.copy(countdownPaused = false) }
        } else {
            removeTask(taskId)
        }
    }

    /**
     * 提交备注：先按三端统一规则重命名本地文件，再决定是否立即上传。
     * 可由前台弹窗或通知栏直接回复（RemoteInput）调用。
     */
    fun submitNote(taskId: String, rawNote: String, onFinished: (() -> Unit)? = null) {
        val task = removeTask(taskId)
        if (task == null) {
            onFinished?.invoke()
            return
        }
        scope.launch {
            try {
                val trimmed = rawNote.trim()
                val finalRecording = if (trimmed.isNotEmpty() || task.recording.noteLabel.isNotBlank()) {
                    val renamed = withContext(Dispatchers.IO) {
                        fileManager.updateNoteLabel(
                            recording = task.recording,
                            newNote = trimmed,
                            fallbackFolderName = task.folderName,
                        )
                    }
                    if (renamed != null) {
                        uploadStateStore.renameTrackedFile(task.recording.name, renamed.name)
                        renamed
                    } else {
                        task.recording
                    }
                } else {
                    task.recording
                }
                _recordingsChanged.tryEmit(Unit)

                if (task.willAutoUpload) {
                    val uploadFile = withContext(Dispatchers.IO) {
                        fileManager.resolveReadableFileForUpload(finalRecording)
                    }
                    if (uploadFile != null && uploadFile.exists()) {
                        // 用户主动点击「保存并上传」/ 通知栏回复备注，立即放行上传
                        ImaUploader.get(context).enqueueUpload(
                            file = uploadFile,
                            overrideFolderId = task.overrideFolderId,
                            manual = true,
                        )
                    }
                }
            } catch (e: Exception) {
                Log.e(TAG, "submitNote failed for task=$taskId", e)
            } finally {
                onFinished?.invoke()
            }
        }
    }

    /**
     * 跳过等待立即上传（用户点击「不写备注，立即上传」或通知栏「立即上传」，或倒计时超时自动触发）。
     *
     * @param byTimeout true 表示超时自动触发（遵守当前自动上传与隐私模式开关）；
     *                  false 表示用户主动点击立即上传。
     */
    fun uploadNow(taskId: String, byTimeout: Boolean = false, onFinished: (() -> Unit)? = null) {
        val task = removeTask(taskId)
        if (task == null) {
            onFinished?.invoke()
            return
        }
        if (!task.willAutoUpload) {
            onFinished?.invoke()
            return
        }
        scope.launch {
            try {
                val uploadFile = withContext(Dispatchers.IO) {
                    fileManager.resolveReadableFileForUpload(task.recording)
                }
                if (uploadFile != null && uploadFile.exists()) {
                    ImaUploader.get(context).enqueueUpload(
                        file = uploadFile,
                        overrideFolderId = task.overrideFolderId,
                        manual = !byTimeout,
                    )
                }
            } catch (e: Exception) {
                Log.e(TAG, "uploadNow failed for task=$taskId", e)
            } finally {
                onFinished?.invoke()
            }
        }
    }

    /** 当用户在列表中手动删除、重命名或手动重传该文件时，取消其挂起的待备注倒计时，避免冲突或重复上传。 */
    fun cancelTaskForFile(fileName: String) {
        val matched = _tasks.value.filter { it.recording.name == fileName }
        matched.forEach { removeTask(it.id) }
    }

    private fun startCountdown(taskId: String) {
        tickerJobs[taskId]?.cancel()
        tickerJobs[taskId] = scope.launch {
            while (isActive) {
                delay(1_000L)
                val current = _tasks.value.firstOrNull { it.id == taskId } ?: break
                if (current.countdownPaused) continue
                val nextSeconds = current.remainingSeconds - 1
                if (nextSeconds <= 0) {
                    uploadNow(taskId, byTimeout = true)
                    break
                } else {
                    updateTask(taskId) { it.copy(remainingSeconds = nextSeconds) }
                }
            }
        }
    }

    private fun updateTask(taskId: String, transform: (PendingNoteTask) -> PendingNoteTask) {
        _tasks.value = _tasks.value.map { task ->
            if (task.id == taskId) transform(task) else task
        }
    }

    private fun removeTask(taskId: String): PendingNoteTask? {
        val existing = _tasks.value.firstOrNull { it.id == taskId } ?: return null
        tickerJobs.remove(taskId)?.cancel()
        _tasks.value = _tasks.value.filterNot { it.id == taskId }
        if (_activeDialogTaskId.value == taskId) {
            _activeDialogTaskId.value = null
        }
        if (existing.notificationId > 0) {
            notificationHelper.cancelPendingNoteNotification(existing.notificationId)
        }
        return existing
    }

    private fun nextNotificationId(): Int {
        val next = notificationIdSeq.getAndIncrement()
        return if (next > NOTE_NOTIFICATION_ID_MAX) {
            notificationIdSeq.set(NOTE_NOTIFICATION_ID_START + 1)
            NOTE_NOTIFICATION_ID_START
        } else {
            next
        }
    }

    companion object {
        private const val TAG = "PendingNoteUploadMgr"
        private const val NOTE_NOTIFICATION_ID_START = 3001
        private const val NOTE_NOTIFICATION_ID_MAX = 3999

        @Volatile
        private var instance: PendingNoteUploadManager? = null

        fun get(context: Context): PendingNoteUploadManager =
            instance ?: synchronized(this) {
                instance ?: PendingNoteUploadManager(context.applicationContext).also { instance = it }
            }
    }
}
