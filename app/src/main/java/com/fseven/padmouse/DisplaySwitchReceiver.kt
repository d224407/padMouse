package com.fseven.padmouse

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.TextView
import android.widget.Toast

/**
 * App 进程不在（被系统杀掉）时，由 UserService（shell 进程）用显式广播
 * `am broadcast --include-stopped-packages` 唤醒本 receiver，弹一条切屏提示。
 *
 * 只显示提示：不启动映射、不打开 Activity、不切屏。
 * Toast 会被系统提前杀掉（Toast already killed），所以用 TYPE_APPLICATION_OVERLAY。
 */
class DisplaySwitchReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        if (intent.action != ACTION_DISPLAY_SWITCH) return
        // 未取到文案直接返回，不弹默认提示。
        val text = intent.getStringExtra(EXTRA_TEXT)?.trim().orEmpty()
        if (text.isEmpty()) return
        Log.i(TAG, "收到切屏广播: $text")
        showOverlay(context.applicationContext, text)
    }

    private fun showOverlay(app: Context, text: String) {
        try {
            val wm = app.getSystemService(Context.WINDOW_SERVICE) as WindowManager
            val density = app.resources.displayMetrics.density
            val tv = TextView(app).apply {
                this.text = text
                setTextColor(0xFFFFFFFF.toInt())
                textSize = 16f
                gravity = Gravity.CENTER
                val padH = (18 * density).toInt()
                val padV = (9 * density).toInt()
                setPadding(padH, padV, padH, padV)
                background = GradientDrawable().apply {
                    cornerRadius = 22 * density
                    setColor(0xCC000000.toInt())
                }
            }
            val params = WindowManager.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                // 底部居中，距屏幕底边 100dp（Gravity.BOTTOM 时正 y 向上偏移）。
                gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
                y = (100 * density).toInt()
            }
            // 连续切屏时先移除上一条，避免叠加。
            removeCurrent()
            wm.addView(tv, params)
            currentWm = wm
            currentView = tv
            Log.i(TAG, "overlay 已显示")
            Handler(Looper.getMainLooper()).postDelayed({
                removeCurrent()
                Log.i(TAG, "overlay 已移除")
            }, DISPLAY_MS)
        } catch (t: Throwable) {
            Log.w(TAG, "overlay 失败: $t")
            runCatching { Toast.makeText(app, text, Toast.LENGTH_SHORT).show() }
        }
    }

    private fun removeCurrent() {
        val wm = currentWm
        val view = currentView
        currentWm = null
        currentView = null
        if (wm != null && view != null) {
            runCatching { wm.removeView(view) }
        }
    }

    companion object {
        private const val TAG = "PadMouseDisplaySwitch"

        /** 提示停留时长。 */
        private const val DISPLAY_MS = 2500L

        const val ACTION_DISPLAY_SWITCH = "com.fseven.padmouse.action.DISPLAY_SWITCH"
        const val EXTRA_TEXT = "text"

        @Volatile
        private var currentWm: WindowManager? = null

        @Volatile
        private var currentView: TextView? = null
    }
}
