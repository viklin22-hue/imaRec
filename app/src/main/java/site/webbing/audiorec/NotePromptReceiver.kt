package site.webbing.audiorec

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import androidx.core.app.RemoteInput

/**
 * 接收「上传前等待备注」通知栏上的快捷操作：
 * - [ACTION_REPLY_NOTE]：用户在通知栏直接输入备注并发送（RemoteInput Inline Reply）
 * - [ACTION_UPLOAD_NOW]：用户点击通知栏「立即上传」跳过倒计时
 */
class NotePromptReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent?) {
        val action = intent?.action ?: return
        val taskId = intent.getStringExtra(EXTRA_TASK_ID).orEmpty()
        if (taskId.isBlank()) return

        val pendingResult = goAsync()
        val manager = PendingNoteUploadManager.get(context.applicationContext)
        when (action) {
            ACTION_REPLY_NOTE -> {
                val replyText = RemoteInput.getResultsFromIntent(intent)
                    ?.getCharSequence(KEY_REPLY_NOTE)
                    ?.toString()
                    .orEmpty()
                manager.submitNote(taskId, replyText) {
                    pendingResult.finish()
                }
            }
            ACTION_UPLOAD_NOW -> {
                manager.uploadNow(taskId, byTimeout = false) {
                    pendingResult.finish()
                }
            }
            else -> pendingResult.finish()
        }
    }

    companion object {
        const val ACTION_REPLY_NOTE = "site.webbing.audiorec.action.REPLY_PENDING_NOTE"
        const val ACTION_UPLOAD_NOW = "site.webbing.audiorec.action.UPLOAD_PENDING_NOW"
        const val EXTRA_TASK_ID = "pending_note_task_id"
        const val KEY_REPLY_NOTE = "key_reply_note"
    }
}
