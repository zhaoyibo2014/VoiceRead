package com.voiceread.app.service

import android.Manifest
import android.animation.ValueAnimator
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.content.res.Configuration
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.IBinder
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.app.NotificationCompat
import androidx.core.content.ContextCompat
import com.voiceread.app.MainActivity
import com.voiceread.app.R
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlin.math.abs

/**
 * 紧凑高颜值悬浮胶囊条：
 *  - 待机态：[🔴 开始录声] · [📂 导入音视频文件] · [⚙️ 录制设置] · [✕ 关闭]
 *  - 录制态：[⏹ 停止提取] · [● 00:08 / 15s 电平灯] · [✕ 取消]
 *  - 支持全屏丝滑拖动 + 松手吸附左右边缘；
 *  - ⚙️ 设置内仅保留纯净参数：采集方式（手机内录 / 麦克风）、时长（10s / 15s）、优先音轨（24kHz 原声 / 降噪干声）。
 */
class FloatingRecorderService : Service() {
    companion object {
        const val ACTION_SHOW = "com.voiceread.app.FLOAT_SHOW"
        const val ACTION_HIDE = "com.voiceread.app.FLOAT_HIDE"

        private const val CHANNEL_ID = "voiceread_floating"
        private const val NOTIF_ID = 2002

        private val _isOverlayRunning = MutableStateFlow(false)
        val isOverlayRunning: StateFlow<Boolean> = _isOverlayRunning.asStateFlow()
    }

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private lateinit var windowManager: WindowManager

    private var overlayLocales: android.os.LocaleList? = null
    private var pillContainer: LinearLayout? = null
    private var pillParams: WindowManager.LayoutParams? = null

    private var settingsPopup: LinearLayout? = null
    private var settingsParams: WindowManager.LayoutParams? = null

    private var idleRow: LinearLayout? = null
    private var recRow: LinearLayout? = null
    private var recTimerText: TextView? = null
    private var recSignalDot: View? = null

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_HIDE -> {
                dismissAllAndStop()
                return START_NOT_STICKY
            }
            else -> {
                if (!Settings.canDrawOverlays(this)) {
                    stopSelf()
                    return START_NOT_STICKY
                }
                startForegroundMinimal()
                if (pillContainer == null) {
                    createAndAttachPill()
                    observeRecorderState()
                }
                _isOverlayRunning.value = true
            }
        }
        return START_STICKY
    }

    override fun onConfigurationChanged(newConfig: Configuration) {
        super.onConfigurationChanged(newConfig)
        if (pillContainer == null || newConfig.locales == overlayLocales) return
        overlayLocales = newConfig.locales
        startForegroundMinimal()
        removeSettingsPopup()
        // The overlay is a service-owned view, so the system does not reinflate its buttons.
        fun refresh(view: View) {
            (view.tag as? Int)?.let { view.contentDescription = getString(it) }
            if (view is ViewGroup) for (i in 0 until view.childCount) refresh(view.getChildAt(i))
        }
        pillContainer?.let(::refresh)
    }

    override fun onDestroy() {
        _isOverlayRunning.value = false
        removeSettingsPopup()
        pillContainer?.let { runCatching { windowManager.removeView(it) } }
        pillContainer = null
        scope.cancel()
        super.onDestroy()
    }

    private fun startForegroundMinimal() {
        val nm = getSystemService(NotificationManager::class.java)
        nm.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, getString(R.string.overlay_channel), NotificationManager.IMPORTANCE_MIN)
        )
        val hidePi = PendingIntent.getService(
            this, 10, Intent(this, FloatingRecorderService::class.java).setAction(ACTION_HIDE),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val openPi = PendingIntent.getActivity(
            this, 11, Intent(this, MainActivity::class.java).apply { putExtra("open_tab", "studio") },
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val notif: Notification = NotificationCompat.Builder(this, CHANNEL_ID)
            .setContentTitle(getString(R.string.overlay_running))
            .setContentText(getString(R.string.overlay_hint))
            .setSmallIcon(R.drawable.ic_tile_mic)
            .setContentIntent(openPi)
            .addAction(0, getString(R.string.overlay_close), hidePi)
            .setOngoing(true)
            .setSilent(true)
            .build()

        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(NOTIF_ID, notif, ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } else {
            startForeground(NOTIF_ID, notif)
        }
    }

    private fun createAndAttachPill() {
        overlayLocales = resources.configuration.locales
        val dm = resources.displayMetrics
        val pillBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(26).toFloat()
            setColor(Color.parseColor("#EC161A20"))
            setStroke(dp(1), Color.parseColor("#38FFFFFF"))
        }

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            background = pillBg
            elevation = dp(10).toFloat()
            setPadding(dp(8), dp(6), dp(8), dp(6))
        }

        // 1) 待机态：[🔴 录声] · [📂 导入音视频文件] · [⚙️ 录制设置] · [✕ 关闭]
        val idle = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        val recBtn = buildRecordCircleButton { handleRecordToggle(start = true) }
        val folderBtn = buildIconPillButton(R.drawable.ic_float_folder, R.string.import_media) {
            removeSettingsPopup()
            openVoiceReadStudio(autoImport = true)
        }
        val settingsBtn = buildIconPillButton(R.drawable.ic_float_settings, R.string.recording_settings) {
            toggleSettingsPopup()
        }
        val closeBtn = buildIconPillButton(R.drawable.ic_float_close, R.string.overlay_close) {
            dismissAllAndStop()
        }

        idle.addView(recBtn)
        idle.addView(spacer(dp(6)))
        idle.addView(folderBtn)
        idle.addView(spacer(dp(2)))
        idle.addView(settingsBtn)
        idle.addView(spacer(dp(2)))
        idle.addView(closeBtn)

        // 2) 录制态：[⏹ 停止] · [● 00:08 / 15s] · [✕ 取消]
        val rec = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            visibility = View.GONE
        }

        val stopBtn = buildStopSquareButton { handleRecordToggle(start = false) }
        val sigDot = View(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#10B981"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(7), dp(7)).apply {
                marginStart = dp(8)
                marginEnd = dp(6)
            }
        }
        val timerTv = TextView(this).apply {
            text = String.format(resources.configuration.locales[0], "%02d:%02d", 0, 0)
            setTextColor(Color.WHITE)
            textSize = 13.5f
            setPadding(0, 0, dp(4), 0)
        }
        val cancelBtn = buildIconPillButton(R.drawable.ic_float_close, R.string.recording_cancel) {
            startService(Intent(this, VoiceRecorderService::class.java).setAction(VoiceRecorderService.ACTION_CANCEL))
        }

        rec.addView(stopBtn)
        rec.addView(sigDot)
        rec.addView(timerTv)
        rec.addView(cancelBtn)

        root.addView(idle)
        root.addView(rec)

        idleRow = idle
        recRow = rec
        recTimerText = timerTv
        recSignalDot = sigDot

        val lp = WindowManager.LayoutParams(
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = (dm.widthPixels - dp(200)).coerceAtLeast(dp(12))
            y = (dm.heightPixels * 0.66f).toInt()
        }

        attachSmoothDrag(root, lp)
        pillContainer = root
        pillParams = lp
        windowManager.addView(root, lp)
    }

    private fun buildRecordCircleButton(onClick: () -> Unit): View {
        val outer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#1FFFFFFF"))
                setStroke(dp(2), Color.parseColor("#CCFFFFFF"))
            }
            tag = R.string.recording_start
            contentDescription = getString(R.string.recording_start)
            setOnClickListener { onClick() }
        }
        val innerDot = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(20), dp(20), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#F43F5E"))
            }
        }
        outer.addView(innerDot)
        return outer
    }

    private fun buildStopSquareButton(onClick: () -> Unit): View {
        val outer = FrameLayout(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#38F43F5E"))
                setStroke(dp(2), Color.parseColor("#FFF43F5E"))
            }
            tag = R.string.finish
            contentDescription = getString(R.string.finish)
            setOnClickListener { onClick() }
        }
        val innerSq = View(this).apply {
            layoutParams = FrameLayout.LayoutParams(dp(13), dp(13), Gravity.CENTER)
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(3).toFloat()
                setColor(Color.parseColor("#F43F5E"))
            }
        }
        outer.addView(innerSq)
        return outer
    }

    private fun buildIconPillButton(drawableRes: Int, @androidx.annotation.StringRes desc: Int, onClick: () -> Unit): View {
        return ImageView(this).apply {
            layoutParams = LinearLayout.LayoutParams(dp(36), dp(36))
            setPadding(dp(8), dp(8), dp(8), dp(8))
            setImageResource(drawableRes)
            scaleType = ImageView.ScaleType.CENTER_INSIDE
            tag = desc
            contentDescription = getString(desc)
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.TRANSPARENT)
            }
            setOnClickListener { onClick() }
        }
    }

    private fun spacer(widthPx: Int): View = View(this).apply {
        layoutParams = LinearLayout.LayoutParams(widthPx, dp(1))
    }

    private fun handleRecordToggle(start: Boolean) {
        removeSettingsPopup()
        if (!start) {
            startService(Intent(this, VoiceRecorderService::class.java).setAction(VoiceRecorderService.ACTION_STOP_FINISH))
            return
        }

        val preferInternal = VoiceRecorderService.isPreferInternalCapture(this)
        if (preferInternal) {
            // 手机纯内录模式：唤起一次性系统确认，点允许后自动退回当前视频页静默内录 10~15s
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("open_tab", "studio")
                putExtra("auto_trigger_internal", true)
                putExtra("return_to_previous_app", true)
            }
            startActivity(intent)
            return
        }

        val hasMic = ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!hasMic) {
            val intent = Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                putExtra("open_tab", "studio")
                putExtra("auto_trigger_mic", true)
            }
            startActivity(intent)
            return
        }
        val recIntent = Intent(this, VoiceRecorderService::class.java).apply {
            action = VoiceRecorderService.ACTION_START_MIC
            putExtra(VoiceRecorderService.EXTRA_OPEN_APP_ON_FINISH, true)
        }
        ContextCompat.startForegroundService(this, recIntent)
    }

    private fun openVoiceReadStudio(autoImport: Boolean) {
        val intent = Intent(this, MainActivity::class.java).apply {
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_REORDER_TO_FRONT)
            putExtra("open_tab", "studio")
            if (autoImport) putExtra("auto_trigger_import_audio", true)
        }
        startActivity(intent)
    }

    private fun toggleSettingsPopup() {
        if (settingsPopup != null) {
            removeSettingsPopup()
            return
        }
        val anchorParams = pillParams ?: return
        val dm = resources.displayMetrics

        val cardBg = GradientDrawable().apply {
            shape = GradientDrawable.RECTANGLE
            cornerRadius = dp(18).toFloat()
            setColor(Color.parseColor("#F2161A20"))
            setStroke(dp(1), Color.parseColor("#38FFFFFF"))
        }

        val card = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            background = cardBg
            elevation = dp(12).toFloat()
            setPadding(dp(14), dp(12), dp(14), dp(14))
        }

        fun makeTitle(text: String) = TextView(this).apply {
            this.text = text
            setTextColor(Color.parseColor("#94A3B8"))
            textSize = 11f
            setPadding(0, 0, 0, dp(6))
        }

        fun makeChip(label: String, active: Boolean, onTap: () -> Unit) = TextView(this).apply {
            text = label
            textSize = 12f
            setTextColor(if (active) Color.WHITE else Color.parseColor("#CBD5E1"))
            gravity = Gravity.CENTER
            setPadding(dp(10), dp(7), dp(10), dp(7))
            background = GradientDrawable().apply {
                shape = GradientDrawable.RECTANGLE
                cornerRadius = dp(12).toFloat()
                setColor(Color.parseColor(if (active) "#0A6655" else "#262C36"))
            }
            layoutParams = LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)
            setOnClickListener { onTap() }
        }

        fun rebuildPopupContents() {
            card.removeAllViews()
            val curInternal = VoiceRecorderService.isPreferInternalCapture(this)
            val curMax = VoiceRecorderService.getMaxSeconds(this)
            val curFullband = VoiceRecorderService.isDefaultFullband(this)

            card.addView(makeTitle(getString(R.string.audio_source)))
            val srcRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            srcRow.addView(makeChip(getString(R.string.internal_audio), curInternal) {
                VoiceRecorderService.setPreferInternalCapture(this, true)
                rebuildPopupContents()
            })
            srcRow.addView(spacer(dp(8)))
            srcRow.addView(makeChip(getString(R.string.microphone), !curInternal) {
                VoiceRecorderService.setPreferInternalCapture(this, false)
                rebuildPopupContents()
            })
            card.addView(srcRow)

            card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(1), dp(10)) })
            card.addView(makeTitle(getString(R.string.clip_length)))
            val durRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            durRow.addView(makeChip(getString(R.string.seconds_10), curMax == 10) {
                VoiceRecorderService.setMaxSeconds(this, 10)
                rebuildPopupContents()
            })
            durRow.addView(spacer(dp(8)))
            durRow.addView(makeChip(getString(R.string.seconds_15), curMax == 15) {
                VoiceRecorderService.setMaxSeconds(this, 15)
                rebuildPopupContents()
            })
            card.addView(durRow)

            card.addView(View(this).apply { layoutParams = LinearLayout.LayoutParams(dp(1), dp(10)) })
            card.addView(makeTitle(getString(R.string.preferred_track)))
            val trackRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
            trackRow.addView(makeChip(getString(R.string.original_track), curFullband) {
                VoiceRecorderService.setDefaultFullband(this, true)
                rebuildPopupContents()
            })
            trackRow.addView(spacer(dp(8)))
            trackRow.addView(makeChip(getString(R.string.denoised_track), !curFullband) {
                VoiceRecorderService.setDefaultFullband(this, false)
                rebuildPopupContents()
            })
            card.addView(trackRow)
        }
        rebuildPopupContents()

        val popupW = dp(236)
        val popupHApprox = dp(200)
        val showAbove = anchorParams.y > popupHApprox + dp(60)
        val popupX = anchorParams.x.coerceIn(dp(12), (dm.widthPixels - popupW - dp(12)).coerceAtLeast(dp(12)))
        val popupY = if (showAbove) {
            (anchorParams.y - popupHApprox - dp(8)).coerceAtLeast(dp(44))
        } else {
            anchorParams.y + dp(56)
        }

        val lp = WindowManager.LayoutParams(
            popupW,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_WATCH_OUTSIDE_TOUCH or
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
            PixelFormat.TRANSLUCENT
        ).apply {
            gravity = Gravity.TOP or Gravity.START
            x = popupX
            y = popupY
        }

        card.setOnTouchListener { _, ev ->
            if (ev.action == MotionEvent.ACTION_OUTSIDE) {
                removeSettingsPopup()
                true
            } else false
        }

        settingsPopup = card
        settingsParams = lp
        windowManager.addView(card, lp)
    }

    private fun removeSettingsPopup() {
        settingsPopup?.let { runCatching { windowManager.removeView(it) } }
        settingsPopup = null
        settingsParams = null
    }

    private fun observeRecorderState() {
        scope.launch {
            VoiceRecorderService.state.collect { st ->
                val isRec = st.isRecording
                idleRow?.visibility = if (isRec) View.GONE else View.VISIBLE
                recRow?.visibility = if (isRec) View.VISIBLE else View.GONE
                if (isRec) {
                    removeSettingsPopup()
                    val secInt = st.elapsedSec.toInt()
                    val maxInt = st.maxSec.toInt()
                    recTimerText?.text = String.format(resources.configuration.locales[0], "%02d:%02d / %ds", secInt / 60, secInt % 60, maxInt)
                    val dotBg = recSignalDot?.background as? GradientDrawable
                    dotBg?.setColor(
                        Color.parseColor(if (st.isSignalDetected) "#10B981" else "#64748B")
                    )
                }
            }
        }
    }

    private fun attachSmoothDrag(root: View, lp: WindowManager.LayoutParams) {
        val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
        var startX = 0
        var startY = 0
        var downRawX = 0f
        var downRawY = 0f
        var dragging = false

        val listener = View.OnTouchListener { _, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    startX = lp.x
                    startY = lp.y
                    downRawX = event.rawX
                    downRawY = event.rawY
                    dragging = false
                    false
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = event.rawX - downRawX
                    val dy = event.rawY - downRawY
                    if (!dragging && (abs(dx) > touchSlop || abs(dy) > touchSlop)) {
                        dragging = true
                        removeSettingsPopup()
                    }
                    if (dragging) {
                        val dm = resources.displayMetrics
                        val maxX = (dm.widthPixels - root.width).coerceAtLeast(0)
                        val maxY = (dm.heightPixels - root.height - dp(48)).coerceAtLeast(dp(40))
                        lp.x = (startX + dx.toInt()).coerceIn(0, maxX)
                        lp.y = (startY + dy.toInt()).coerceIn(dp(40), maxY)
                        runCatching { windowManager.updateViewLayout(root, lp) }
                        true
                    } else false
                }
                MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                    if (dragging) {
                        snapToHorizontalEdge(root, lp)
                        dragging = false
                        true
                    } else false
                }
                else -> false
            }
        }

        fun bindRecursive(view: View) {
            view.setOnTouchListener(listener)
            if (view is android.view.ViewGroup) {
                for (i in 0 until view.childCount) {
                    bindRecursive(view.getChildAt(i))
                }
            }
        }
        bindRecursive(root)
    }

    private fun snapToHorizontalEdge(root: View, lp: WindowManager.LayoutParams) {
        val dm = resources.displayMetrics
        val margin = dp(12)
        val mid = dm.widthPixels / 2
        val targetX = if (lp.x + root.width / 2 < mid) {
            margin
        } else {
            (dm.widthPixels - root.width - margin).coerceAtLeast(margin)
        }
        ValueAnimator.ofInt(lp.x, targetX).apply {
            duration = 220L
            interpolator = DecelerateInterpolator()
            addUpdateListener { anim ->
                lp.x = anim.animatedValue as Int
                runCatching { windowManager.updateViewLayout(root, lp) }
            }
            start()
        }
    }

    private fun dismissAllAndStop() {
        removeSettingsPopup()
        stopForeground(STOP_FOREGROUND_REMOVE)
        stopSelf()
    }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + 0.5f).toInt()
}
