package io.github.korenkrita.simulsub

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Color
import android.graphics.PixelFormat
import android.graphics.drawable.GradientDrawable
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.WindowManager
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import io.github.korenkrita.simulsub.domain.CoordinatorSnapshot

/**
 * Scrollable live/history overlay. The background is normally transparent so subtitles blend
 * into the media; touching the panel briefly reveals its bounds without stealing playback focus.
 */
class SubtitleOverlayController(context: Context) : AutoCloseable {
    private val appContext = context.applicationContext
    private val windowManager = appContext.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private val handler = Handler(Looper.getMainLooper())
    private val appearancePrefs = appContext.getSharedPreferences(SubtitleAppearancePrefs.FILE_NAME, Context.MODE_PRIVATE)
    private val appearanceListener = SharedPreferences.OnSharedPreferenceChangeListener { _, _ -> applyAppearance() }
    private var root: LinearLayout? = null
    private var scroll: ScrollView? = null
    private var content: TextView? = null
    private var resizeHandle: TextView? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var resizeDownX = 0f
    private var resizeDownY = 0f
    private var resizeStartWidth = 0
    private var resizeStartHeight = 0
    private var pinnedToBottom = true
    private var revealGeneration = 0

    private val panelBackground = GradientDrawable().apply {
        setColor(0x00000000)
        cornerRadius = dp(10).toFloat()
    }

    fun show() {
        if (root != null) return
        val text = TextView(appContext).apply {
            setTextColor(Color.WHITE)
            textSize = 16f
            setLineSpacing(dp(3).toFloat(), 1f)
            setPadding(dp(12), dp(10), dp(12), dp(10))
            this.text = "SimulSub 已就绪，等待媒体音频…"
        }
        val scroller = object : ScrollView(appContext) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
                val maxHeight = (appContext.resources.displayMetrics.heightPixels * 0.42f).toInt()
                val availableHeight = if (MeasureSpec.getMode(heightMeasureSpec) == MeasureSpec.UNSPECIFIED) {
                    maxHeight
                } else {
                    minOf(MeasureSpec.getSize(heightMeasureSpec), maxHeight)
                }
                val limited = MeasureSpec.makeMeasureSpec(availableHeight, MeasureSpec.AT_MOST)
                super.onMeasure(widthMeasureSpec, limited)
            }
        }.apply {
            isFillViewport = false
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(text, android.widget.FrameLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT,
                android.view.ViewGroup.LayoutParams.WRAP_CONTENT
            ))
            setOnScrollChangeListener { view, _, scrollY, _, _ ->
                val child = (view as ScrollView).getChildAt(0)
                pinnedToBottom = child == null ||
                    scrollY + view.height >= child.height - dp(24)
            }
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) revealBackground()
                false
            }
        }
        val handle = TextView(appContext).apply {
            this.text = "↘"
            textSize = 20f
            setTextColor(Color.WHITE)
            setPadding(dp(12), dp(2), dp(12), dp(4))
            visibility = View.GONE
            gravity = Gravity.CENTER
            setOnTouchListener { _, event ->
                revealBackground()
                when (event.actionMasked) {
                    MotionEvent.ACTION_DOWN -> {
                        resizeDownX = event.rawX
                        resizeDownY = event.rawY
                        resizeStartWidth = root?.width ?: (appContext.resources.displayMetrics.widthPixels - dp(24))
                        resizeStartHeight = root?.height ?: dp(160)
                        true
                    }
                    MotionEvent.ACTION_MOVE -> {
                        val params = windowParams
                        val panel = root
                        if (params != null && panel != null) {
                            params.width = (resizeStartWidth + (event.rawX - resizeDownX).toInt())
                                .coerceIn(dp(160), appContext.resources.displayMetrics.widthPixels)
                            params.height = (resizeStartHeight + (event.rawY - resizeDownY).toInt())
                                .coerceIn(dp(100), (appContext.resources.displayMetrics.heightPixels * 0.65f).toInt())
                            runCatching { windowManager.updateViewLayout(panel, params) }
                        }
                        true
                    }
                    MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> true
                    else -> true
                }
            }
        }
        val panel = LinearLayout(appContext).apply {
            orientation = LinearLayout.VERTICAL
            background = panelBackground
            addView(scroller, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ))
            addView(handle, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.WRAP_CONTENT,
                LinearLayout.LayoutParams.WRAP_CONTENT
            ).apply { gravity = Gravity.END })
            setOnTouchListener { _, event ->
                if (event.actionMasked == MotionEvent.ACTION_DOWN) revealBackground()
                false
            }
        }
        val params = WindowManager.LayoutParams(
            appContext.resources.displayMetrics.widthPixels - dp(24),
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
        Log.i(TAG, "Attempting overlay addView package=${appContext.packageName} width=${params.width} height=${params.height} type=${params.type} flags=${params.flags} density=${appContext.resources.displayMetrics.density}")
        try {
            windowManager.addView(panel, params)
        } catch (error: Throwable) {
            Log.e(TAG, "Overlay addView failed type=${params.type} attachedRoot=${panel.isAttachedToWindow}", error)
            throw error
        }
        Log.i(TAG, "Overlay addView succeeded attached=${panel.isAttachedToWindow}")
        root = panel
        scroll = scroller
        content = text
        resizeHandle = handle
        windowParams = params
        appearancePrefs.registerOnSharedPreferenceChangeListener(appearanceListener)
        applyAppearance()
    }

    fun render(snapshot: CoordinatorSnapshot) {
        val current = content ?: return
        val scroller = scroll ?: return
        val shouldFollow = pinnedToBottom
        val lines = buildList {
            snapshot.committedSegments.takeLast(MAX_HISTORY_SEGMENTS).forEach {
                add(it.sourceText)
                add(it.translatedText)
                add("")
            }
            snapshot.liveSegments.forEach {
                add(it.sourceText)
                add(it.translatedText)
            }
        }
        current.post {
            current.text = lines.joinToString("\n").trimEnd()
                .ifBlank { "SimulSub 已就绪，等待媒体音频…" }
            if (shouldFollow) scroller.post { scroller.fullScroll(View.FOCUS_DOWN) }
        }
    }

    private fun applyAppearance() {
        val text = content ?: return
        val sizeSp = appearancePrefs.getString(SubtitleAppearancePrefs.FONT_SIZE, "16")
            ?.toFloatOrNull()?.coerceIn(10f, 32f) ?: 16f
        val color = appearancePrefs.getString(SubtitleAppearancePrefs.FONT_COLOR, "#FFFFFF") ?: "#FFFFFF"
        text.textSize = sizeSp
        text.setTextColor(runCatching { Color.parseColor(color) }.getOrDefault(Color.WHITE))
    }

    private fun revealBackground() {
        val background = panelBackground
        revealGeneration += 1
        val generation = revealGeneration
        background.setColor(0x99000000.toInt())
        resizeHandle?.visibility = View.VISIBLE
        root?.invalidate()
        handler.postDelayed({
            if (generation == revealGeneration) {
                background.setColor(0x00000000)
                resizeHandle?.visibility = View.GONE
                root?.invalidate()
            }
        }, REVEAL_DURATION_MS)
    }

    override fun close() {
        revealGeneration += 1
        handler.removeCallbacksAndMessages(null)
        appearancePrefs.unregisterOnSharedPreferenceChangeListener(appearanceListener)
        val current = root ?: return
        runCatching { windowManager.removeView(current) }
        root = null
        scroll = null
        content = null
        resizeHandle = null
        windowParams = null
    }

    private fun dp(value: Int): Int =
        (value * appContext.resources.displayMetrics.density).toInt()

    companion object {
        private const val TAG = "SimulSubOverlay"
        private const val MAX_HISTORY_SEGMENTS = 200
        private const val REVEAL_DURATION_MS = 1_800L
    }
}


internal object SubtitleAppearancePrefs {
    const val FILE_NAME = "subtitle_appearance"
    const val FONT_SIZE = "font_size_sp"
    const val FONT_COLOR = "font_color"
}
