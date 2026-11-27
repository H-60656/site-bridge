package com.asmr.player.player

import android.content.Context
import android.content.Intent
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.provider.Settings
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView
import com.asmr.player.MainActivity
import kotlin.math.abs
import kotlin.math.roundToInt

class LyricsOverlay(
    private val context: Context,
    private val onMove: (Int, Int) -> Unit,
    private val onPrevious: () -> Unit,
    private val onToggle: () -> Unit,
    private val onNext: () -> Unit,
    private val onClose: () -> Unit,
) {

    private val windowManager = context.getSystemService(WindowManager::class.java)
    private var attached = false
    private var dismissed = false
    private var locked = false
    private var clickThrough = false

    private val lyricView = StrokeTextView(context).apply {
        setTextColor(Color.parseColor("#FFF3EC"))
        textSize = 16f
        gravity = Gravity.CENTER
        maxLines = 3
        setPadding(36, 18, 36, 10)
        strokeWidthPx = 3f * context.resources.displayMetrics.density
        maxWidth = (context.resources.displayMetrics.widthPixels * 0.9f).toInt()
    }

    private val controls = LinearLayout(context).apply {
        orientation = LinearLayout.HORIZONTAL
        gravity = Gravity.CENTER
        setPadding(16, 0, 16, 12)
        addView(controlButton("上一首", "⏮", onPrevious))
        addView(controlButton("播放或暂停", "⏯", onToggle))
        addView(controlButton("下一首", "⏭", onNext))
        addView(controlButton("关闭悬浮歌词", "✕") { requestClose() })
    }

    private val root = LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(lyricView)
        addView(controls)
        background = GradientDrawable().apply {
            cornerRadius = 28f
            setColor(Color.parseColor("#CC120E10"))
        }
    }

    private fun controlButton(name: String, label: String, action: () -> Unit): TextView =
        TextView(context).apply {
            text = label
            contentDescription = name
            setTextColor(Color.parseColor("#FFF3EC"))
            textSize = 17f
            gravity = Gravity.CENTER
            setPadding(28, 8, 28, 8)
            isClickable = true
            setOnClickListener { action() }
        }

    private val params = WindowManager.LayoutParams(
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.WRAP_CONTENT,
        // minSdk = 26 (O)，TYPE_SYSTEM_ALERT 分支是死代码，直接用应用悬浮窗类型。
        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS,
        android.graphics.PixelFormat.TRANSLUCENT,
    ).apply {
        gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
        y = (160 * context.resources.displayMetrics.density).roundToInt()
    }

    private var downX = 0f
    private var downY = 0f
    private var startX = 0
    private var startY = 0
    private var downAt = 0L
    private var moved = false

    init {
        lyricView.setOnTouchListener { view, event ->
            val handled = handleTouch(event)
            if (handled && event.actionMasked == MotionEvent.ACTION_UP) view.performClick()
            handled
        }
    }

    private fun requestClose() {
        dismissed = true
        hide()
        onClose()
    }

    /** 用户在设置里重新打开悬浮歌词时调用，允许再次显示。 */
    fun resetDismiss() {
        dismissed = false
    }

    private fun handleTouch(event: MotionEvent): Boolean {
        if (clickThrough) return false
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                downX = event.rawX
                downY = event.rawY
                startX = params.x
                startY = params.y
                downAt = System.currentTimeMillis()
                moved = false
                return true
            }
            MotionEvent.ACTION_MOVE -> {
                if (!locked) {
                    val dx = event.rawX - downX
                    val dy = event.rawY - downY
                    if (abs(dx) > 12f || abs(dy) > 12f) moved = true
                    if (moved) {
                        params.x = startX + dx.toInt()
                        params.y = startY - dy.toInt()
                        runCatching { windowManager.updateViewLayout(root, params) }
                    }
                }
                return true
            }
            MotionEvent.ACTION_UP -> {
                val held = System.currentTimeMillis() - downAt
                if (!moved && held >= 600L) {
                    requestClose()
                } else if (!moved && held < 300L) {
                    openApp()
                } else if (moved) {
                    clampToScreen()
                    onMove(params.x, params.y)
                }
                return true
            }
        }
        return false
    }

    private fun openApp() {
        runCatching {
            context.startActivity(
                Intent(context, MainActivity::class.java).apply {
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                },
            )
        }
    }

    fun applyStyle(
        sizeSp: Float,
        alpha: Float,
        offsetX: Int,
        offsetY: Int,
        locked: Boolean,
        clickThrough: Boolean,
        textColor: Int = 0xFFF3EC,
    ) {
        this.locked = locked
        this.clickThrough = clickThrough
        // 这里不再重置 dismissed：applyStyle 由 settings 流每次变化触发，
        // 一旦重置，用户长按关闭后只要拖动任意滑条悬浮窗就会自己弹回来。
        lyricView.textSize = sizeSp
        val fillColor = textColor or 0xFF000000.toInt()
        lyricView.setTextColor(fillColor)
        lyricView.strokeColor = if (Color.luminance(fillColor) < 0.35f) Color.WHITE else Color.BLACK
        controls.visibility = if (clickThrough || locked) View.GONE else View.VISIBLE
        root.background = if (locked) null else GradientDrawable().apply {
            cornerRadius = 28f
            setColor(Color.argb((alpha.coerceIn(0f, 1f) * 255).toInt(), 0x12, 0x0E, 0x10))
        }
        lyricView.setPadding(
            if (locked) 6 else 36,
            if (locked) 4 else 18,
            if (locked) 6 else 36,
            if (locked) 4 else 10,
        )
        params.x = (offsetX * context.resources.displayMetrics.density).roundToInt()
        params.y = (offsetY * context.resources.displayMetrics.density).roundToInt()
        params.flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
            if (clickThrough || locked) WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE else 0
        if (attached) {
            runCatching { windowManager.updateViewLayout(root, params) }
            root.post { clampToScreen() }
        }
    }

    fun show(text: String) {
        lyricView.maxWidth = (context.resources.displayMetrics.widthPixels * 0.9f).toInt()
        if (!Settings.canDrawOverlays(context) || dismissed) {
            // 权限被撤销 / 已关闭时，若悬浮窗还挂着要先摘掉，
            // 否则重新授权后再 addView 会抛 "View already attached"。
            hide()
            return
        }
        if (!attached) {
            runCatching { windowManager.addView(root, params) }.onSuccess { attached = true }
        }
        if (attached && lyricView.text?.toString() != text) {
            lyricView.animate().cancel()
            lyricView.alpha = 0.35f
            lyricView.text = text
            lyricView.animate().alpha(1f).setDuration(160L).start()
        }
        if (attached) root.post { clampToScreen() }
    }

    private fun clampToScreen() {
        val width = root.width
        val height = root.height
        if (width <= 0 || height <= 0) return
        val screenWidth = context.resources.displayMetrics.widthPixels
        val screenHeight = context.resources.displayMetrics.heightPixels
        val maxX = ((screenWidth - width) / 2).coerceAtLeast(0)
        val maxY = (screenHeight - height).coerceAtLeast(0)
        val x = params.x.coerceIn(-maxX, maxX)
        val y = params.y.coerceIn(0, maxY)
        if (x == params.x && y == params.y) return
        params.x = x
        params.y = y
        if (attached) runCatching { windowManager.updateViewLayout(root, params) }
    }

    fun hide() {
        if (!attached) return
        // 只有确认摘除成功（或 view 确实已不在窗口中）才清 attached；
        // removeView 抛异常时若 view 仍挂载，保持标记，避免随后 show() 重复 addView。
        runCatching { windowManager.removeView(root) }
            .onSuccess { attached = false }
            .onFailure {
                if (root.parent == null || root.windowToken == null) attached = false
            }
    }
}
