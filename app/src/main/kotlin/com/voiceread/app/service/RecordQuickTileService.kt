package com.voiceread.app.service

import android.app.PendingIntent
import android.content.Intent
import android.os.Build
import android.provider.Settings
import android.service.quicksettings.Tile
import android.service.quicksettings.TileService
import androidx.core.content.ContextCompat
import com.voiceread.app.MainActivity
import com.voiceread.book.tr

/**
 * 系统控制中心快捷开关磁贴：零屏捕权限，下拉一键开启/关闭声阅悬浮球。
 */
class RecordQuickTileService : TileService() {
    override fun onStartListening() {
        super.onStartListening()
        val active = FloatingRecorderService.isOverlayRunning.value || VoiceRecorderService.state.value.isRecording
        qsTile?.apply {
            state = if (active) Tile.STATE_ACTIVE else Tile.STATE_INACTIVE
            subtitle = if (active) tr("点击关闭悬浮球", "Tap to close recorder") else tr("开启悬浮球录声", "Open floating recorder")
            updateTile()
        }
    }

    override fun onClick() {
        super.onClick()
        if (FloatingRecorderService.isOverlayRunning.value) {
            startService(Intent(this, FloatingRecorderService::class.java).setAction(FloatingRecorderService.ACTION_HIDE))
            qsTile?.apply {
                state = Tile.STATE_INACTIVE
                subtitle = tr("开启悬浮球录声", "Open floating recorder")
                updateTile()
            }
            return
        }

        if (Settings.canDrawOverlays(this)) {
            ContextCompat.startForegroundService(
                this,
                Intent(this, FloatingRecorderService::class.java).setAction(FloatingRecorderService.ACTION_SHOW)
            )
            qsTile?.apply {
                state = Tile.STATE_ACTIVE
                subtitle = tr("点击关闭悬浮球", "Tap to close recorder")
                updateTile()
            }
        } else {
            val open = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                putExtra("open_tab", "studio")
                putExtra("auto_trigger_floating", true)
            }
            if (Build.VERSION.SDK_INT >= 34) {
                val pi = PendingIntent.getActivity(
                    this, 99, open, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
                )
                startActivityAndCollapse(pi)
            } else {
                @Suppress("DEPRECATION")
                startActivityAndCollapse(open)
            }
        }
    }
}
