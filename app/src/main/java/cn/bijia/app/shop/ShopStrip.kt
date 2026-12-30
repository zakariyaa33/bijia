package cn.bijia.app.shop

import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.TextView

/** Small movable controls. Never receives keyboard focus or intercepts touches outside its bounds. */
internal class ShopStrip(private val owner: ShopService, private val emit: (String) -> Unit) {
    private val wm = requireNotNull(owner.getSystemService(WindowManager::class.java))
    private fun dp(value: Int) = (value * owner.resources.displayMetrics.density).toInt()
    private val params = WindowManager.LayoutParams(
        minOf(dp(380), wm.currentWindowMetrics.bounds.width() - dp(16)),
        WindowManager.LayoutParams.WRAP_CONTENT,
        WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
        PixelFormat.TRANSLUCENT
    ).apply {
        gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
        y = dp(8)
    }
    private val panel = LinearLayout(owner).apply {
        orientation = LinearLayout.VERTICAL
        background = GradientDrawable().apply {
            cornerRadius = dp(18).toFloat()
            setColor(Color.rgb(30, 33, 62))
        }
        setPadding(dp(8), dp(5), dp(8), dp(4))
        elevation = dp(5).toFloat()
    }
    private val status = TextView(owner).apply {
        textSize = 13f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER_VERTICAL
        ellipsize = TextUtils.TruncateAt.END
        maxLines = 2
        setPadding(dp(9), dp(6), dp(6), dp(1))
        setOnClickListener {
            params.gravity = if (params.gravity == (Gravity.TOP or Gravity.CENTER_HORIZONTAL))
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL else Gravity.TOP or Gravity.CENTER_HORIZONTAL
            wm.updateViewLayout(panel, params)
        }
    }
    private val row = LinearLayout(owner)
    private val buttons = List(5) { index ->
        TextView(owner).apply {
            gravity = Gravity.CENTER
            textSize = 14f
            setAutoSizeTextTypeUniformWithConfiguration(10, 14, 1, TypedValue.COMPLEX_UNIT_SP)
            maxLines = 1
            setTextColor(if (index == 4) Color.rgb(255, 185, 172) else Color.rgb(185, 199, 255))
            setOnClickListener { if (isEnabled) emit(tag as String) }
            row.addView(this, LinearLayout.LayoutParams(0, dp(44), 1f))
        }
    }

    fun show() {
        panel.addView(status)
        panel.addView(row)
        wm.addView(panel, params)
    }

    fun update(platform: String, title: String, manual: Boolean, paused: Boolean,
               busy: Boolean, hidden: Boolean) {
        panel.visibility = if (hidden) View.GONE else View.VISIBLE
        status.text = "↕  $platform · ${if (paused) "已暂停，继续后才会读取页面" else title}"
        val controls = listOf(
            if (paused) "继续" to "resume" else "暂停" to "pause",
            if (manual) "读取" to "read" else "接管" to "manual",
            "回助手" to "back",
            if (manual) "完成" to "next" else "跳过" to "next",
            "结束" to "stop"
        )
        buttons.forEachIndexed { i, view ->
            val (label, control) = controls[i]
            view.text = label
            view.tag = control
            view.isEnabled = !(paused && (i == 1 || i == 3) || manual && busy && i == 1)
            view.alpha = if (view.isEnabled) 1f else 0.36f
        }
    }

    fun dismiss() {
        runCatching { wm.removeViewImmediate(panel) }
    }
}
