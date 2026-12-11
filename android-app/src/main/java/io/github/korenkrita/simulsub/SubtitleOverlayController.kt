package io.github.korenkrita.simulsub

import android.content.Context
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.WindowManager
import android.widget.TextView
import io.github.korenkrita.simulsub.domain.CoordinatorSnapshot

/** Minimal non-focusable overlay surface; presentation can evolve without changing subtitle logic. */
class SubtitleOverlayController(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var view: TextView? = null

    fun show() {
        if (view != null) return
        val text = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setPadding(dp(12), dp(10), dp(12), dp(10))
            background = GradientDrawable().apply {
                setColor(0x99000000.toInt())
                cornerRadius = dp(10).toFloat()
            }
            text = "SimulSub 已就绪，等待媒体音频…"
        }
        val params = WindowManager.LayoutParams(
            WindowManager.LayoutParams.MATCH_PARENT,
            WindowManager.LayoutParams.WRAP_CONTENT,
            WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            gravity = Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            y = dp(72)
            x = 0
        }
        windowManager.addView(text, params)
        view = text
    }

    fun render(snapshot: CoordinatorSnapshot) {
        val current = view ?: return
        val lines = buildList {
            snapshot.committedSegments.takeLast(5).forEach {
                add(it.sourceText)
                add(it.translatedText)
            }
            snapshot.liveSegments.forEach {
                add(it.sourceText)
                add(it.translatedText)
            }
        }
        current.post {
            current.text = lines.joinToString("\n").ifBlank { "SimulSub 已就绪，等待媒体音频…" }
        }
    }

    override fun close() {
        val current = view ?: return
        runCatching { windowManager.removeView(current) }
        view = null
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()
}
