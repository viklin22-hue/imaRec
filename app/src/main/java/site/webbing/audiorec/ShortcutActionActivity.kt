package site.webbing.audiorec

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Bundle
import android.widget.Toast
import androidx.core.content.ContextCompat
import site.webbing.audiorec.segment.SegmentSettings

/**
 * 透明快捷指令中转 Activity：响应荣耀 AI 键、桌面长按快捷方式等系统直达入口，
 * 执行录音控制动作后立即 finish()，不打断用户当前界面。
 */
class ShortcutActionActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        handleShortcutAction(intent?.action)
        finish()
        @Suppress("DEPRECATION")
        overridePendingTransition(0, 0)
    }

    private fun handleShortcutAction(action: String?) {
        when (action) {
            ACTION_TOGGLE_RECORD -> handleToggleRecord()
            ACTION_TOGGLE_PAUSE -> handleTogglePause()
            ACTION_INSPIRATION -> handleInspiration()
            else -> openMainApp()
        }
    }

    private fun handleToggleRecord() {
        val status = RecordingStateStore.status.value
        if (status is RecordingStatus.Idle) {
            if (!checkQuietPeriodAndMicPermission()) return
            RecordingService.start(this)
            Toast.makeText(this, "已开始录音", Toast.LENGTH_SHORT).show()
        } else {
            RecordingService.stop(this)
            Toast.makeText(this, "已结束录音", Toast.LENGTH_SHORT).show()
        }
    }

    private fun handleTogglePause() {
        val status = RecordingStateStore.status.value
        if (status is RecordingStatus.Idle) {
            Toast.makeText(this, "当前未在录音", Toast.LENGTH_SHORT).show()
            return
        }
        RecordingService.togglePause(this)
    }

    private fun handleInspiration() {
        val cfg = ImaSettings.get(this).config.value
        if (cfg.inspirationFolderId.isBlank()) {
            Toast.makeText(this, "请先在设置中配置灵感目标文件夹", Toast.LENGTH_SHORT).show()
            openMainApp()
            return
        }
        val status = RecordingStateStore.status.value
        if (status is RecordingStatus.Idle) {
            if (!checkQuietPeriodAndMicPermission()) return
            RecordingService.triggerShortcutInspiration(this)
            Toast.makeText(this, "已开始灵感录音", Toast.LENGTH_SHORT).show()
        } else {
            RecordingService.triggerShortcutInspiration(this)
        }
    }

    private fun checkQuietPeriodAndMicPermission(): Boolean {
        val segCfg = SegmentSettings.get(this).config.value
        if (segCfg.isInQuietPeriod()) {
            Toast.makeText(
                this,
                "当前处于禁用录音时段（${segCfg.quietPeriodLabel()}），暂不可开始录音",
                Toast.LENGTH_SHORT,
            ).show()
            return false
        }
        val hasMic = ContextCompat.checkSelfPermission(
            this,
            Manifest.permission.RECORD_AUDIO,
        ) == PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            Toast.makeText(this, "请先在主界面授予麦克风权限", Toast.LENGTH_SHORT).show()
            openMainApp()
            return false
        }
        return true
    }

    private fun openMainApp() {
        val mainIntent = Intent(this, MainActivity::class.java).apply {
            flags = Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP
        }
        startActivity(mainIntent)
    }

    companion object {
        const val ACTION_TOGGLE_RECORD = "site.webbing.audiorec.shortcut.TOGGLE_RECORD"
        const val ACTION_TOGGLE_PAUSE = "site.webbing.audiorec.shortcut.TOGGLE_PAUSE"
        const val ACTION_INSPIRATION = "site.webbing.audiorec.shortcut.INSPIRATION"
    }
}
