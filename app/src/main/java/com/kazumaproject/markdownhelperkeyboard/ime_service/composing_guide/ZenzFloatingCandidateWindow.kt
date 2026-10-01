package com.kazumaproject.markdownhelperkeyboard.ime_service.composing_guide

import android.content.Context
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.graphics.Rect
import android.view.Gravity
import android.view.MotionEvent
import android.view.View
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.ScrollView
import android.widget.TextView
import androidx.preference.PreferenceManager
import com.kazumaproject.core.ui.font.KeyboardFontApplicator
import com.kazumaproject.core.ui.font.KeyboardFontSnapshot
import com.kazumaproject.markdownhelperkeyboard.R
import timber.log.Timber
import kotlin.math.roundToInt

/** Separate, draggable AI-candidate window owned by the active IME window token. */
internal class ZenzFloatingCandidateWindow(
    private val context: Context,
    private val onCandidateClick: () -> Unit,
    private val colors: () -> CandidatePanelColors,
) {
    private val preferences = PreferenceManager.getDefaultSharedPreferences(context)
    private val windowManager = context.getSystemService(WindowManager::class.java)
    private val coordinates = FloatingWindowCoordinates(windowManager)
    private val layoutListener = ViewTreeObserver.OnGlobalLayoutListener { refresh() }
    private val attachListener = object : View.OnAttachStateChangeListener {
        override fun onViewAttachedToWindow(view: View) {
            observeAnchor(view)
            refresh()
        }

        override fun onViewDetachedFromWindow(view: View) {
            stopObservingAnchor(view)
            finishGesture(commit = false)
            dismiss()
        }
    }

    private var anchor: View? = null
    private var active = false
    private var observingAnchor = false
    private var text: String? = null
    private var loading = false
    private var textSizeSp = DEFAULT_TEXT_SIZE_SP
    private var keyboardFontSnapshot = KeyboardFontApplicator.processSnapshot
    private var panel: CandidatePanel? = null
    private var windowParams: WindowManager.LayoutParams? = null
    private var bounds: GuideBounds? = null
    private var area = Rect()
    private var landscape = false
    private var editing = false
    private var gesture: ComposingGuideGesture? = null

    private val density get() = context.resources.displayMetrics.density
    private fun dp(value: Int) = (value * density).roundToInt()
    private fun minimumHeight() = dp(if (editing) EDIT_MIN_HEIGHT_DP else MIN_HEIGHT_DP)

    fun start(anchor: View) {
        stop()
        this.anchor = anchor
        active = true
        anchor.addOnAttachStateChangeListener(attachListener)
        observeAnchor(anchor)
        refresh()
    }

    fun update(text: String?, loading: Boolean, textSizeSp: Float) {
        this.text = text?.takeIf(String::isNotEmpty)
        this.loading = loading
        this.textSizeSp = textSizeSp.takeIf { it.isFinite() }?.coerceIn(8f, 48f) ?: DEFAULT_TEXT_SIZE_SP
        refresh()
    }

    fun refresh() {
        val host = anchor
        val candidate = text
        if (!active || candidate == null || host?.isAttachedToWindow != true) {
            gesture = null
            dismiss()
            return
        }

        val nextLandscape = context.resources.configuration.orientation == Configuration.ORIENTATION_LANDSCAPE
        val nextArea = coordinates.safeArea(host)
        if (nextLandscape != landscape || nextArea != area) {
            gesture = null
            if (nextLandscape != landscape) setEditing(false)
            bounds = null
        }
        landscape = nextLandscape
        area = nextArea
        if (area.width() < dp(MIN_WIDTH_DP) || area.height() < minimumHeight()) {
            dismiss()
            return
        }

        val view = panel ?: CandidatePanel(
            context = context,
            title = context.getString(R.string.zenz_floating_candidate_window_title),
            onEdit = ::toggleEditing,
            onHandleEvent = ::handleGesture,
            onCandidateClick = onCandidateClick,
        ).also { created ->
            panel = created
            coordinates.observeLegacyOrigin(created, { windowParams }, ::refresh)
        }
        view.setColors(colors())
        view.setKeyboardFont(keyboardFontSnapshot)
        view.setEditing(editing)
        view.setEditAvailable(editing || area.height() >= dp(EDIT_MIN_HEIGHT_DP))
        view.setCandidate(candidate, textSizeSp, loading)

        if (bounds == null) bounds = initialBounds(host)
        val current = bounds ?: return
        updateWindow(clamp(current), host)
    }

    fun stop() {
        gesture = null
        setEditing(false)
        active = false
        text = null
        anchor?.let { host ->
            host.removeOnAttachStateChangeListener(attachListener)
            stopObservingAnchor(host)
        }
        anchor = null
        dismiss()
    }

    fun destroy() {
        stop()
        panel = null
    }

    fun setKeyboardFont(snapshot: KeyboardFontSnapshot) {
        keyboardFontSnapshot = snapshot
        panel?.setKeyboardFont(snapshot)
    }

    private fun observeAnchor(host: View) {
        if (!host.isAttachedToWindow || observingAnchor) return
        host.viewTreeObserver.takeIf { it.isAlive }?.addOnGlobalLayoutListener(layoutListener)
        observingAnchor = true
    }

    private fun stopObservingAnchor(host: View) {
        if (!observingAnchor) return
        host.viewTreeObserver.takeIf { it.isAlive }?.removeOnGlobalLayoutListener(layoutListener)
        observingAnchor = false
    }

    private fun initialBounds(host: View): GuideBounds {
        val prefix = preferencePrefix(landscape)
        val width = preferences.getFloat(prefix + "width", DEFAULT_WIDTH_DP.toFloat())
        val height = preferences.getFloat(prefix + "height", DEFAULT_HEIGHT_DP.toFloat())
        val placement = ComposingGuidePlacement(
            xFraction = preferences.getFloat(prefix + "x", .5f),
            yFraction = preferences.getFloat(prefix + "y", 1f),
            widthDp = width,
            heightDp = height,
        )
        val saved = preferences.contains(prefix + "x") || preferences.contains(prefix + "y") ||
            preferences.contains(prefix + "width") || preferences.contains(prefix + "height")
        if (saved) {
            return placement.resolve(area.left, area.top, area.width(), area.height(), density,
                minimumHeightDp = if (editing) EDIT_MIN_HEIGHT_DP.toFloat() else MIN_HEIGHT_DP.toFloat())
        }

        val targetWidth = dp(DEFAULT_WIDTH_DP).coerceAtMost(area.width())
        val targetHeight = dp(DEFAULT_HEIGHT_DP).coerceAtLeast(minimumHeight()).coerceAtMost(area.height())
        val keyboardLocation = IntArray(2).also(host::getLocationOnScreen)
        val desiredTop = keyboardLocation[1] - targetHeight - dp(DEFAULT_GAP_DP)
        return GuideBounds(
            x = area.left + (area.width() - targetWidth).coerceAtLeast(0) / 2,
            y = desiredTop.coerceIn(area.top, area.bottom - targetHeight),
            width = targetWidth,
            height = targetHeight,
        )
    }

    private fun clamp(value: GuideBounds): GuideBounds {
        val width = value.width.coerceIn(dp(MIN_WIDTH_DP).coerceAtMost(area.width()), area.width())
        val minHeight = minimumHeight().coerceAtMost(area.height())
        val height = value.height.coerceIn(minHeight, area.height())
        return GuideBounds(
            x = value.x.coerceIn(area.left, area.right - width),
            y = value.y.coerceIn(area.top, area.bottom - height),
            width = width,
            height = height,
        )
    }

    private fun toggleEditing() {
        setEditing(!editing)
        refresh()
    }

    private fun setEditing(value: Boolean) {
        editing = value
        panel?.setEditing(value)
    }

    private fun handleGesture(event: MotionEvent) {
        val view = panel ?: return
        val host = anchor ?: return
        val offsetX = event.rawX - event.x
        val offsetY = event.rawY - event.y
        val points = (0 until event.pointerCount).associate { index ->
            event.getPointerId(index) to GuidePoint(event.getX(index) + offsetX, event.getY(index) + offsetY)
        }
        val index = event.actionIndex
        val id = event.getPointerId(index)
        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_POINTER_DOWN -> {
                gesture?.move(points)?.let { bounds = it }
                val handle = view.handleAt(event.getX(index), event.getY(index)) ?: return
                if ((handle == GuideHandle.MOVE) == editing) return
                val current = bounds ?: return
                val reducer = gesture ?: ComposingGuideGesture(
                    current,
                    GuideBounds(area.left, area.top, area.width(), area.height()),
                    dp(MIN_WIDTH_DP), minimumHeight(),
                ).also { gesture = it }
                reducer.add(id, handle, points.getValue(id))
            }
            MotionEvent.ACTION_MOVE -> gesture?.move(points)?.let { bounds = it }
            MotionEvent.ACTION_POINTER_UP, MotionEvent.ACTION_UP -> {
                gesture?.move(points)?.let { bounds = it }
                gesture?.remove(id)
                if (gesture?.pointerCount == 0) finishGesture(commit = true)
            }
            MotionEvent.ACTION_CANCEL -> finishGesture(commit = false)
        }
        bounds?.let { updateWindow(clamp(it), host) }
    }

    private fun finishGesture(commit: Boolean) {
        val current = gesture ?: return
        bounds = if (commit) current.bounds else current.cancel()
        gesture = null
        if (commit) saveBounds(bounds ?: return)
    }

    private fun saveBounds(value: GuideBounds) {
        val prefix = preferencePrefix(landscape)
        val xFraction = (value.x - area.left).toFloat() / (area.width() - value.width).coerceAtLeast(1)
        val yFraction = (value.y - area.top).toFloat() / (area.height() - value.height).coerceAtLeast(1)
        preferences.edit()
            .putFloat(prefix + "x", xFraction.coerceIn(0f, 1f))
            .putFloat(prefix + "y", yFraction.coerceIn(0f, 1f))
            .putFloat(prefix + "width", value.width / density)
            .putFloat(prefix + "height", value.height / density)
            .apply()
    }

    private fun updateWindow(target: GuideBounds, host: View) {
        val view = panel ?: return
        if (!host.isAttachedToWindow || host.windowToken == null) return
        val params = windowParams ?: WindowManager.LayoutParams(
            target.width,
            target.height,
            WindowManager.LayoutParams.TYPE_APPLICATION_SUB_PANEL,
            WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED or
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
            PixelFormat.TRANSLUCENT,
        ).apply {
            token = host.windowToken
            gravity = Gravity.TOP or Gravity.LEFT
            setTitle(context.getString(R.string.zenz_floating_candidate_window_title))
            coordinates.configure(this)
        }
        coordinates.position(params, target.x, target.y)
        params.width = target.width
        params.height = target.height
        try {
            if (view.parent == null) windowManager.addView(view, params)
            else windowManager.updateViewLayout(view, params)
            windowParams = params
            view.notifyWindowPositionChanged()
        } catch (exception: WindowManager.BadTokenException) {
            windowParams = null
            Timber.w(exception, "AI candidate window lost its IME token")
        } catch (exception: IllegalArgumentException) {
            windowParams = null
            Timber.w(exception, "AI candidate window host was detached")
        }
    }

    private fun dismiss() {
        val view = panel?.takeIf { it.parent != null } ?: run { windowParams = null; return }
        try {
            windowManager.removeViewImmediate(view)
        } catch (exception: IllegalArgumentException) {
            Timber.w(exception, "AI candidate window was already detached")
        } finally {
            windowParams = null
        }
    }

    private class CandidatePanel(
        context: Context,
        title: CharSequence,
        onEdit: () -> Unit,
        onHandleEvent: (MotionEvent) -> Unit,
        private val onCandidateClick: () -> Unit,
    ) : FloatingPanelFrame(context, onEdit, onHandleEvent, title) {
        private val candidateText = TextView(context).apply {
            includeFontPadding = false
            gravity = Gravity.CENTER_VERTICAL
            setTextColor(inkColor)
            setOnClickListener { onCandidateClick() }
        }
        private val scroll = ScrollView(context).apply {
            isFillViewport = true
            overScrollMode = View.OVER_SCROLL_IF_CONTENT_SCROLLS
            addView(candidateText, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        }
        init {
            contentContainer.addView(scroll, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        }

        fun setCandidate(value: String, sizeSp: Float, loading: Boolean) {
            if (candidateText.text.toString() != value) {
                candidateText.text = value
                scroll.scrollTo(0, 0)
            }
            candidateText.textSize = sizeSp
            candidateText.alpha = if (loading) .72f else 1f
        }

        override fun setKeyboardFont(snapshot: KeyboardFontSnapshot) {
            super.setKeyboardFont(snapshot)
            KeyboardFontApplicator.apply(candidateText, snapshot)
        }

        override fun setColors(value: CandidatePanelColors) {
            super.setColors(value)
            candidateText.setTextColor(inkColor)
        }
    }

    private fun preferencePrefix(landscape: Boolean) =
        "zenz_floating_${if (landscape) "landscape" else "portrait"}_"

    companion object {
        private const val DEFAULT_WIDTH_DP = 280
        private const val DEFAULT_HEIGHT_DP = 152
        private const val DEFAULT_GAP_DP = 8
        private const val DEFAULT_TEXT_SIZE_SP = 22f
        private const val MIN_WIDTH_DP = ComposingGuidePlacement.MIN_WIDTH_DP
        private const val MIN_HEIGHT_DP = 112
        private const val EDIT_MIN_HEIGHT_DP = 160
    }
}
