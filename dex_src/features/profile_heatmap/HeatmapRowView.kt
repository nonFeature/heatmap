package non.feature.ghheatmap.heatmap

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.content.res.ColorStateList
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import java.text.DateFormatSymbols
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.ceil
import kotlin.math.min
import kotlin.math.roundToInt

private const val ROWS = 7

/**
 * Profile row with the contribution graph. Three layouts share one renderer:
 * compact (old full-year strip), large (mobile GitHub: fixed cells + horizontal scroll),
 * full (wide screens: cells fill the row, no scrolling). `auto` picks full when the year
 * fits at a readable size, large otherwise.
 */
class HeatmapRowView(context: Context) : FrameLayout(context) {

    private enum class Layout { COMPACT, LARGE, FULL }

    private val density = context.resources.displayMetrics.density
    private val fontScale = context.resources.displayMetrics.scaledDensity

    private val padX = dp(18f)
    private val padTop = dp(11.6f)
    private val padBottom = dp(12f)
    private val headerGap = dp(6f)

    private val compactGap = dp(1f)
    private val compactMinCell = dp(2f)
    private val compactMaxCell = dp(9f)
    private val largeCell = dp(13.5f)
    private val largeGap = dp(1.6f)
    private val largeMonth = dp(17f)
    private val fullMinCell = dp(8f)

    private val titleSize = 14f * fontScale
    private val captionSize = 13f * fontScale
    private val labelSize = 10f * fontScale
    private val headerHeight = maxOf(dp(18f), titleSize * 1.32f)

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = labelSize
        textAlign = Paint.Align.LEFT
    }
    private val weekdayNames = DateFormatSymbols(Locale.getDefault()).shortWeekdays
    private val weekdayWidth = computeWeekdayWidth()

    private val strip: HeatmapStripView
    private val scroll: ScrollContainer

    private var host: Any? = null
    private var login: String? = null
    private var caption: String = ""
    private var levels: String? = null
    private var cols = 0
    private var start = ""
    private var paletteSpec = ""
    private var palette: IntArray = DEFAULT_DARK

    private var viewMode = "auto"
    private var layout = Layout.LARGE
    private var layoutCell = largeCell
    private var layoutGap = largeGap
    private var layoutMonth = largeMonth
    private var layoutLabels = true
    private var layoutGutter = weekdayWidth

    private var cardBgColor = 0
    private var titleColor = 0
    private var captionColor = 0
    private var labelColor = 0
    private var lastSelectorColor = 0
    private var lastPaletteRebuildMs = 0L
    private var pendingColorRefresh = false
    private var titleFace: Typeface? = null

    /** Height is animated between 0 and the full row, so rows below slide instead of jumping. */
    private var curHeight = 0f
    private var targetHeight = 0
    private var animator: ValueAnimator? = null
    private var snapNext = true
    private var hadData = false
    private var pendingScrollEnd = false

    init {
        setWillNotDraw(false)
        isClickable = true
        strip = HeatmapStripView(context, labelSize)
        scroll = ScrollContainer(context).apply {
            addView(strip)
        }
        addView(scroll)
        foreground = HeatmapHook.nativeSelector()
        strip.setMetrics(largeCell, largeGap, largeMonth, true)
    }

    private fun computeWeekdayWidth(): Float {
        var maxW = 0f
        for (row in intArrayOf(1, 3, 5)) {
            if (row + 1 < weekdayNames.size) {
                val w = labelPaint.measureText(weekdayNames[row + 1])
                if (w > maxW) maxW = w
            }
        }
        return maxOf(dp(18f), maxW + dp(6f))
    }

    fun bind(
        host: Any?,
        login: String?,
        levels: String?,
        cols: Int,
        caption: String,
        paletteSpec: String,
        start: String = "",
        view: String = "auto",
    ) {
        val hostChanged = host != null && this.host !== host
        if (host != null) this.host = host

        val modeChanged = this.viewMode != view
        val firstData = this.levels.isNullOrEmpty() && !levels.isNullOrEmpty()
        val shapeChanged = this.cols != 0 && (this.cols != cols || this.start != start)
        val dataChanged = this.levels != levels || this.cols != cols || this.start != start || this.paletteSpec != paletteSpec
        if (firstData || shapeChanged || modeChanged) pendingScrollEnd = true

        this.login = login
        this.levels = levels
        this.cols = cols
        this.caption = caption
        this.paletteSpec = paletteSpec
        this.start = start
        this.viewMode = view

        titleFace = HeatmapHook.boldTypeface()
        pendingColorRefresh = false
        val paletteUpdated = updateThemeColors(forceSelector = hostChanged)

        val hasData = !levels.isNullOrEmpty()
        val hadPrevData = hadData
        // Only animate height changes when switching view modes on an already-visible card;
        // initial insertion is animated by RecyclerView via ProfileActivity.updateListAnimated(false).
        snapNext = !(hadPrevData && hasData && modeChanged)
        hadData = hasData
        scroll.visibility = if (hasData && cols > 0) VISIBLE else GONE

        if (dataChanged || paletteUpdated) {
            strip.bind(levels ?: "", cols, palette, start, if (labelColor != 0) labelColor else Color.GRAY)
        }

        requestLayout()
        invalidate()
    }

    /** Re-reads colours from the host's ResourcesProvider (including ProfileColorTheme transitions). */
    fun refreshThemeColors() {
        if (!isAttachedToWindow) {
            pendingColorRefresh = true
            return
        }
        pendingColorRefresh = false
        val changed = updateThemeColors(forceSelector = false)
        if (!changed) return

        lastPaletteRebuildMs = SystemClock.uptimeMillis()
        strip.setPaletteAndLabelColor(palette, if (labelColor != 0) labelColor else Color.GRAY)
        invalidate()
    }

    fun releaseResources() {
        cancelAnimator()
        scroll.cancelPendingScroll()
        host = null
    }

    private fun updateThemeColors(forceSelector: Boolean): Boolean {
        val prevBg = cardBgColor
        val prevTitle = titleColor
        val prevCaption = captionColor
        val prevPalette = palette

        cardBgColor = HeatmapHook.themeColor("key_windowBackgroundWhite", host)
        titleColor = HeatmapHook.primaryTextColor(host)
        captionColor = HeatmapHook.secondaryTextColor(host)
        labelColor = captionColor
        scroll.setMonthFadeColor(cardBgColor)

        val selectorColor = HeatmapHook.themeColor("key_listSelector", host)
        if (foreground == null || forceSelector) {
            foreground = HeatmapHook.nativeSelector(host)
            lastSelectorColor = selectorColor
        } else if (selectorColor != 0 && selectorColor != lastSelectorColor) {
            val fg = foreground
            if (fg is RippleDrawable) {
                fg.setColor(ColorStateList.valueOf(selectorColor))
            } else {
                foreground = HeatmapHook.nativeSelector(host)
            }
            lastSelectorColor = selectorColor
        }

        val resolved = resolveThemePalette(host, paletteSpec)
        palette = resolved

        return prevBg != cardBgColor ||
            prevTitle != titleColor ||
            prevCaption != captionColor ||
            !prevPalette.contentEquals(resolved)
    }

    override fun setEnabled(enabled: Boolean) {
        // RecyclerListView applies ListAdapter.isEnabled (false on self profile); keep enabled so
        // native press/ripple and taps work uniformly on all profiles while row selector stays disabled.
        super.setEnabled(true)
    }

    override fun shouldDelayChildPressedState(): Boolean = true

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // RecyclerListViewItemClickListener probes clickable rows on ACTION_DOWN with a synthetic (0, 0) event.
        // Passing that probe to super schedules CheckForTap that never cancels when ScrollContainer takes the
        // real gesture, causing pressed highlight during horizontal scroll.
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.eventTime == 0L && event.downTime == 0L) {
            return true
        }
        return super.onTouchEvent(event)
    }

    override fun performClick(): Boolean {
        super.performClick()
        val handle = login
        if (!handle.isNullOrEmpty()) {
            val target = HeatmapHook.activityContextOf(host) ?: context
            HeatmapHook.openGithub(target, handle)
        }
        return true
    }

    override fun performLongClick(): Boolean {
        super.performLongClick()
        // Индивидуальность: редакт предлагается ТОЛЬКО по зажатию, не по тапу.
        HeatmapHook.requestEdit()
        return true
    }

    private fun rowHeight(): Float = padTop + headerHeight + headerGap + layoutMonth +
        ROWS * layoutCell + (ROWS - 1) * layoutGap + padBottom

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        val data = levels
        if (data.isNullOrEmpty() || cols <= 0) {
            applyTarget(0)
            setMeasuredDimension(width, curHeight.toInt())
            return
        }

        resolveLayout(width)
        val gridHeight = layoutMonth + ROWS * layoutCell + (ROWS - 1) * layoutGap
        val viewport = (width - padX * 2 - layoutGutter).coerceAtLeast(1f)
        scroll.measure(
            MeasureSpec.makeMeasureSpec(viewport.toInt(), MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(ceil(gridHeight.toDouble()).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
        )

        applyTarget(rowHeight().toInt())
        setMeasuredDimension(width, curHeight.toInt())
    }

    /** Chooses compact/large/full by the setting and, for `auto`, by the available width. */
    private fun resolveLayout(width: Int) {
        val mode = when (viewMode) {
            "compact" -> Layout.COMPACT
            "large" -> Layout.LARGE
            "full" -> Layout.FULL
            else -> {
                val available = width - padX * 2 - weekdayWidth
                val perColumn = available / cols.coerceAtLeast(1)
                if (perColumn >= fullMinCell + largeGap) Layout.FULL else Layout.LARGE
            }
        }
        val gap: Float
        val cell: Float
        val month: Float
        val labels: Boolean
        when (mode) {
            Layout.COMPACT -> {
                gap = compactGap
                val available = width - padX * 2
                cell = ((available - (cols - 1) * gap) / cols).coerceIn(compactMinCell, compactMaxCell)
                month = 0f
                labels = false
            }
            Layout.LARGE -> {
                gap = largeGap
                cell = largeCell
                month = largeMonth
                labels = true
            }
            Layout.FULL -> {
                gap = largeGap
                val available = width - padX * 2 - weekdayWidth
                cell = ((available - (cols - 1) * gap) / cols).coerceIn(fullMinCell, largeCell)
                month = largeMonth
                labels = true
            }
        }
        val labelMode = Companion.labelsMode
        val effLabels = when (labelMode) {
            "none" -> false
            "months" -> false
            else -> labels
        }
        val effMonth = when (labelMode) {
            "none" -> 0f
            "months" -> if (month <= 0f) largeMonth else month
            else -> month
        }
        val gutter = if (effLabels) weekdayWidth else 0f
        if (mode != layout || cell != layoutCell || gap != layoutGap || effMonth != layoutMonth || effLabels != layoutLabels) {
            layout = mode
            layoutCell = cell
            layoutGap = gap
            layoutMonth = effMonth
            layoutLabels = effLabels
            layoutGutter = gutter
            strip.setMetrics(cell, gap, effMonth, effMonth > 0f)
            // Start at the latest weeks (right edge) for both scrollable layouts (LARGE and FULL).
            pendingScrollEnd = true
        }
    }

    fun onAppearanceChanged() {
        // Индивидуализация: сбрасываем кеш лейаута, чтобы resolveLayout() пересчитал
        // подписи и месяцы под новые значения squareCells/labelsMode.
        layoutLabels = !layoutLabels
        layoutMonth = -1f
        requestLayout()
        invalidate()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        if (scroll.visibility != VISIBLE) return
        val contentLeft = (padX + layoutGutter).toInt()
        val contentTop = (padTop + headerHeight + headerGap).toInt()
        val viewport = (width - contentLeft - padX.toInt()).coerceAtLeast(1)
        scroll.layout(contentLeft, contentTop, contentLeft + viewport, contentTop + scroll.measuredHeight)

        val maxScroll = (strip.measuredWidth - viewport).coerceAtLeast(0)
        if (pendingScrollEnd) {
            pendingScrollEnd = false
            if (scroll.scrollX != maxScroll) {
                scroll.scrollTo(maxScroll, 0)
            }
            if (maxScroll > 0) {
                scroll.scheduleScrollEndCheck(maxScroll)
            }
        } else if (maxScroll == 0 && scroll.scrollX != 0) {
            scroll.scrollTo(0, 0)
        }
        scroll.syncEdgeEffects(scroll.scrollX, viewport)
    }

    /** Native-like growth: the row animates its own height, so the cells below slide with it. */
    private fun applyTarget(target: Int) {
        if (target == targetHeight && !snapNext) return
        val snap = snapNext || (curHeight == 0f && target == 0)
        if (snap) {
            snapNext = false
            targetHeight = target
            cancelAnimator()
            curHeight = target.toFloat()
            return
        }
        if (isInLayout) {
            // Starting/cancelling an animator inside a layout pass triggers requestLayout warnings.
            post { applyTarget(target) }
            return
        }
        targetHeight = target
        val from = curHeight
        if (from == target.toFloat()) return
        cancelAnimator()
        val value = ValueAnimator.ofFloat(from, target.toFloat())
        value.duration = 180L
        value.interpolator = DecelerateInterpolator()
        value.addUpdateListener { anim ->
            curHeight = anim.animatedValue as Float
            requestLayout()
        }
        value.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                curHeight = target.toFloat()
                if (animator === value) animator = null
                requestLayout()
            }
        })
        animator = value
        value.start()
    }

    private fun cancelAnimator() {
        val previous = animator ?: return
        animator = null
        previous.removeAllListeners()
        previous.cancel()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val data = levels ?: return
        if (cols <= 0 || data.isEmpty()) return

        val left = padX
        val baseline = padTop + headerHeight * 0.75f

        var reservedRight = 0f
        if (caption.isNotEmpty()) {
            captionPaint.typeface = Typeface.DEFAULT
            captionPaint.textSize = captionSize
            captionPaint.color = if (captionColor != 0) captionColor else Color.GRAY
            captionPaint.textAlign = Paint.Align.RIGHT
            val capW = captionPaint.measureText(caption)
            if (capW <= width - padX * 2) {
                canvas.drawText(caption, width - padX, baseline, captionPaint)
                reservedRight = capW + dp(10f)
            }
        }

        val handle = login
        if (!handle.isNullOrEmpty()) {
            titlePaint.typeface = titleFace ?: Typeface.DEFAULT_BOLD
            titlePaint.textSize = titleSize
            titlePaint.color = if (titleColor != 0) titleColor else Color.GRAY
            titlePaint.textAlign = Paint.Align.LEFT
            val maxTitleW = (width - padX * 2 - reservedRight).coerceAtLeast(0f)
            val label = TextUtils.ellipsize("@$handle", titlePaint, maxTitleW, TextUtils.TruncateAt.END)
            if (label.isNotEmpty()) {
                canvas.drawText(label, 0, label.length, left, baseline, titlePaint)
            }
        }

        drawWeekdayLabels(canvas)
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pendingColorRefresh) {
            refreshThemeColors()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelAnimator()
        scroll.cancelPendingScroll()
    }

    /** Mon/Wed/Fri on the left, pinned and flush-aligned with the handle: only the year itself scrolls. Hidden in compact mode. */
    private fun drawWeekdayLabels(canvas: Canvas) {
        if (!layoutLabels) return
        val bodyTop = padTop + headerHeight + headerGap + layoutMonth
        labelPaint.textSize = labelSize
        labelPaint.color = if (labelColor != 0) labelColor else Color.GRAY
        labelPaint.textAlign = Paint.Align.LEFT
        for (row in intArrayOf(1, 3, 5)) {
            val name = if (row + 1 < weekdayNames.size) weekdayNames[row + 1] else ""
            if (name.isEmpty()) continue
            val y = bodyTop + row * (layoutCell + layoutGap) + layoutCell * 0.5f + labelSize * 0.33f
            canvas.drawText(name, padX, y, labelPaint)
        }
    }

    private fun dp(value: Float): Float = value * density

    /**
     * Scrollable container driving ColumnView Venetian blinds ("жалюзи") only on the edge-crossing
     * columns plus a tiny fade on the month header strip, without touching inner RenderNodes.
     */
    private inner class ScrollContainer(context: Context) : HorizontalScrollView(context) {

        private val monthFadeWidth = dp(12f)
        private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
        private val pressCancelSlop = min(touchSlop, dp(4f))
        private val tapTimeout = ViewConfiguration.getTapTimeout().toLong()
        private val monthLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private val monthRightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
        private var monthFadeColor = 0
        private var shaderWidth = 0
        private var leftMonthAlpha = 0f
        private var rightMonthAlpha = 0f

        private var downX = 0f
        private var downY = 0f
        private var downScrollX = 0
        private var moved = false
        private var trackingTap = false
        private var pressedByTap = false
        private var longPressConsumed = false
        private var lastScrollUptimeMs = 0L
        private var pendingScrollToken = 0

        private val pendingPressRunnable = Runnable {
            if (trackingTap && !moved && isAttachedToWindow) {
                pressedByTap = true
                this@HeatmapRowView.drawableHotspotChanged(downX + left, downY + top)
                this@HeatmapRowView.isPressed = true
            }
        }

        // Редакт карточек — только по зажатию: зажатие без прокрутки открывает настройки,
        // тап остаётся штатным действием (открытие профиля GitHub).
        private val pendingLongPressRunnable = Runnable {
            if (trackingTap && !moved && isAttachedToWindow) {
                longPressConsumed = true
                trackingTap = false
                removeCallbacks(pendingPressRunnable)
                cancelPendingPress()
                this@HeatmapRowView.isPressed = false
                this@HeatmapRowView.performLongClick()
            }
        }

        private fun cancelPendingLongPress() {
            removeCallbacks(pendingLongPressRunnable)
        }

        init {
            isHorizontalScrollBarEnabled = false
            overScrollMode = OVER_SCROLL_NEVER
        }

        fun setMonthFadeColor(color: Int) {
            if (color == monthFadeColor) return
            monthFadeColor = color
            updateShaders(width)
            invalidate()
        }

        private fun updateShaders(w: Int) {
            if (monthFadeColor == 0 || Color.alpha(monthFadeColor) < 250 || w <= 0) return
            shaderWidth = w
            val sw = min(monthFadeWidth, w * 0.35f)
            monthLeftPaint.shader = LinearGradient(0f, 0f, sw, 0f, monthFadeColor, Color.TRANSPARENT, Shader.TileMode.CLAMP)
            monthRightPaint.shader = LinearGradient(w.toFloat(), 0f, w - sw, 0f, monthFadeColor, Color.TRANSPARENT, Shader.TileMode.CLAMP)
        }

        override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
            super.onSizeChanged(w, h, oldw, oldh)
            if (w != shaderWidth) {
                updateShaders(w)
            }
            syncEdgeEffects(scrollX, w)
        }

        fun scheduleScrollEndCheck(targetX: Int) {
            val token = ++pendingScrollToken
            post {
                if (token != pendingScrollToken || !isAttachedToWindow) return@post
                val liveMax = (strip.width - width).coerceAtLeast(0)
                val resolved = if (liveMax > 0) liveMax else targetX.coerceAtLeast(0)
                if (resolved > 0 && scrollX != resolved) {
                    scrollTo(resolved, 0)
                }
                syncEdgeEffects(scrollX, width)
            }
        }

        fun cancelPendingScroll() {
            pendingScrollToken++
            cancelPendingPress()
        }

        private fun cancelPendingPress() {
            removeCallbacks(pendingPressRunnable)
            if (pressedByTap) {
                pressedByTap = false
                this@HeatmapRowView.isPressed = false
            }
        }

        fun syncEdgeEffects(l: Int, viewport: Int) {
            strip.updateEdgeBlinds(l, viewport)
            val maxScroll = (strip.measuredWidth - viewport).coerceAtLeast(0)
            val prevL = leftMonthAlpha
            val prevR = rightMonthAlpha
            if (maxScroll <= 0 || viewport <= 0) {
                leftMonthAlpha = 0f
                rightMonthAlpha = 0f
            } else {
                leftMonthAlpha = (l / monthFadeWidth).coerceIn(0f, 1f)
                rightMonthAlpha = ((maxScroll - l) / monthFadeWidth).coerceIn(0f, 1f)
            }
            if (leftMonthAlpha != prevL || rightMonthAlpha != prevR) {
                invalidate()
            }
        }

        override fun onScrollChanged(l: Int, t: Int, oldl: Int, oldt: Int) {
            super.onScrollChanged(l, t, oldl, oldt)
            if (l != oldl) {
                lastScrollUptimeMs = SystemClock.uptimeMillis()
                if (trackingTap && l != downScrollX) {
                    moved = true
                    cancelPendingPress()
                }
            }
            syncEdgeEffects(l, width)
        }

        override fun dispatchDraw(canvas: Canvas) {
            super.dispatchDraw(canvas)
            val monthH = strip.monthBarHeight()
            if (monthH <= 0f || monthFadeColor == 0 || Color.alpha(monthFadeColor) < 250 || width <= 0) return
            if (leftMonthAlpha <= 0f && rightMonthAlpha <= 0f) return
            if (shaderWidth != width) updateShaders(width)

            val sw = min(monthFadeWidth, width * 0.35f)
            canvas.save()
            canvas.translate(scrollX.toFloat(), 0f)
            if (leftMonthAlpha > 0.01f) {
                monthLeftPaint.alpha = (leftMonthAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawRect(0f, 0f, sw, monthH, monthLeftPaint)
            }
            if (rightMonthAlpha > 0.01f) {
                monthRightPaint.alpha = (rightMonthAlpha * 255f).roundToInt().coerceIn(0, 255)
                canvas.drawRect(width - sw, 0f, width.toFloat(), monthH, monthRightPaint)
            }
            canvas.restore()
        }

        override fun onTouchEvent(ev: MotionEvent): Boolean {
            when (ev.actionMasked) {
                MotionEvent.ACTION_DOWN -> {
                    cancelPendingScroll()
                    downX = ev.x
                    downY = ev.y
                    downScrollX = scrollX
                    moved = false
                    pressedByTap = false
                    longPressConsumed = false
                    val wasScrollingRecently = SystemClock.uptimeMillis() - lastScrollUptimeMs < 80L
                    val handled = super.onTouchEvent(ev)
                    trackingTap = handled && !wasScrollingRecently
                    if (trackingTap) {
                        postDelayed(pendingPressRunnable, tapTimeout)
                        postDelayed(pendingLongPressRunnable, ViewConfiguration.getLongPressTimeout().toLong())
                    }
                    return handled
                }
                MotionEvent.ACTION_MOVE -> {
                    val dx = abs(ev.x - downX)
                    val dy = abs(ev.y - downY)
                    if (dx > pressCancelSlop || dy > pressCancelSlop) {
                        removeCallbacks(pendingPressRunnable)
                        cancelPendingLongPress()
                    }
                    if (!moved && (dx > touchSlop || dy > touchSlop)) {
                        moved = true
                        cancelPendingPress()
                    }
                    return super.onTouchEvent(ev)
                }
                MotionEvent.ACTION_UP -> {
                    removeCallbacks(pendingPressRunnable)
                    cancelPendingLongPress()
                    if (longPressConsumed) {
                        // Long-press уже отработал (открыл редакт) — не трактуем подъём пальца как тап.
                        longPressConsumed = false
                        trackingTap = false
                        moved = false
                        cancelPendingPress()
                        return super.onTouchEvent(ev)
                    }
                    val handled = super.onTouchEvent(ev)
                    val isTap = trackingTap && !moved && abs(scrollX - downScrollX) <= 2 &&
                        ev.x in 0f..width.toFloat() && ev.y in 0f..height.toFloat()
                    trackingTap = false
                    moved = false
                    if (isTap) {
                        this@HeatmapRowView.drawableHotspotChanged(ev.x + left, ev.y + top)
                        this@HeatmapRowView.isPressed = false
                        pressedByTap = false
                        this@HeatmapRowView.performClick()
                    } else {
                        cancelPendingPress()
                    }
                    return handled
                }
                MotionEvent.ACTION_CANCEL -> {
                    cancelPendingPress()
                    cancelPendingLongPress()
                    longPressConsumed = false
                    trackingTap = false
                    moved = false
                    return super.onTouchEvent(ev)
                }
            }
            return super.onTouchEvent(ev)
        }
    }

    companion object {
        private val ACCENT_STEPS = floatArrayOf(0.0f, 0.32f, 0.56f, 0.78f, 1.0f)

        // Индивидуализация внешнего вида: квадратные клетки и режим подписей.
        // Меняются только из HeatmapHook.setAppearance(); @Volatile, т.к. пишутся из моста.
        @Volatile
        @JvmStatic
        var squareCells = false

        @Volatile
        @JvmStatic
        var labelsMode: String = "full"

        private val DEFAULT_DARK = intArrayOf(
            Color.parseColor("#2d333b"),
            Color.parseColor("#0e4429"),
            Color.parseColor("#006d32"),
            Color.parseColor("#26a641"),
            Color.parseColor("#39d353"),
        )

        fun resolveThemePalette(host: Any?, fallbackSpec: String?): IntArray {
            val bgRaw = HeatmapHook.themeColor("key_windowBackgroundWhite", host)
            val fgRaw = HeatmapHook.themeColor("key_windowBackgroundWhiteBlackText", host)
            val accentRaw = HeatmapHook.themeColor("key_featuredStickers_addButton", host)
            if (bgRaw != 0 && fgRaw != 0 && accentRaw != 0) {
                val bg = Color.rgb(Color.red(bgRaw), Color.green(bgRaw), Color.blue(bgRaw))
                val fg = compositeOver(fgRaw, bg)
                val accent = compositeOver(accentRaw, bg)
                return IntArray(ACCENT_STEPS.size) { idx ->
                    val step = ACCENT_STEPS[idx]
                    if (step <= 0f) mixRgb(bg, fg, 0.10f) else mixRgb(bg, accent, step)
                }
            }
            return parsePalette(fallbackSpec)
        }

        private fun compositeOver(fg: Int, bg: Int): Int {
            val alpha = Color.alpha(fg)
            if (alpha >= 255) return Color.rgb(Color.red(fg), Color.green(fg), Color.blue(fg))
            if (alpha <= 0) return bg
            return mixRgb(bg, fg, alpha / 255f)
        }

        private fun mixRgb(start: Int, end: Int, amount: Float): Int {
            val r = (Color.red(start) + (Color.red(end) - Color.red(start)) * amount).roundToInt().coerceIn(0, 255)
            val g = (Color.green(start) + (Color.green(end) - Color.green(start)) * amount).roundToInt().coerceIn(0, 255)
            val b = (Color.blue(start) + (Color.blue(end) - Color.blue(start)) * amount).roundToInt().coerceIn(0, 255)
            return Color.rgb(r, g, b)
        }

        fun parsePalette(spec: String?): IntArray {
            if (spec.isNullOrEmpty()) return DEFAULT_DARK
            val parts = spec.split(",")
            if (parts.size < 5) {
                HeatmapDebug.logOnce("palette-short", "palette too short: '$spec'")
                return DEFAULT_DARK
            }
            val result = IntArray(parts.size)
            for (i in parts.indices) {
                result[i] = try {
                    Color.parseColor(parts[i].trim())
                } catch (t: Throwable) {
                    HeatmapDebug.logOnce("palette-bad", "palette parse '${parts[i]}': ${t.javaClass.simpleName}")
                    Color.GRAY
                }
            }
            return result
        }
    }
}

/**
 * Per-column RenderNode-backed Views paired with a cached MonthStripView.
 * Inner columns draw flat once and stay cached; only the 1–2 columns actively crossing the
 * left/right viewport edges invalidate and fold open/shut like SelectAnimatedEmojiDialog's blinds.
 */
private class HeatmapStripView(
    context: Context,
    labelSize: Float,
) : ViewGroup(context) {

    private class MonthLabel(
        val text: String,
        val x: Float,
    )

    private val density = context.resources.displayMetrics.density
    private val cellPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val rect = RectF()
    private val monthsView = MonthStripView(context, labelSize, density)
    private val columnPool = ArrayList<ColumnView>(54)

    private var levels: String = ""
    private var cols = 0
    private var palette: IntArray = IntArray(0)
    private var cell = 0f
    private var gap = 0f
    private var monthHeight = 0f
    private var showMonths = true
    private var radius = 0f

    init {
        clipChildren = false
        clipToPadding = false
        addView(monthsView)
    }

    fun monthBarHeight(): Float = if (showMonths) monthHeight else 0f

    fun setMetrics(cell: Float, gap: Float, monthHeight: Float, showMonths: Boolean) {
        val square = HeatmapRowView.squareCells
        val radius = if (square) 0f else (cell * 0.1f).coerceAtLeast(dp(1f))
        if (this.cell == cell && this.gap == gap && this.monthHeight == monthHeight && this.showMonths == showMonths && this.radius == radius) return
        this.cell = cell
        this.gap = gap
        this.monthHeight = monthHeight
        this.showMonths = showMonths
        this.radius = radius
        monthsView.visibility = if (showMonths) VISIBLE else GONE
        monthsView.rebuild(cols, cell, gap, showMonths)
        invalidateColumns()
        requestLayout()
    }

    fun setPaletteAndLabelColor(palette: IntArray, labelColor: Int) {
        this.palette = palette
        monthsView.setLabelColor(labelColor)
        invalidateColumns()
    }

    fun bind(levels: String, cols: Int, palette: IntArray, startIso: String, labelColor: Int) {
        this.levels = levels
        this.cols = cols
        this.palette = palette
        ensureColumns(cols)
        monthsView.bind(startIso, cols, cell, gap, showMonths, labelColor)
        invalidateColumns()
        requestLayout()
    }

    private fun ensureColumns(needed: Int) {
        while (columnPool.size < needed) {
            val colView = ColumnView(context, columnPool.size)
            columnPool.add(colView)
            addView(colView)
        }
        for (i in columnPool.indices) {
            val v = columnPool[i]
            val targetVis = if (i < needed) VISIBLE else GONE
            if (v.visibility != targetVis) {
                v.visibility = targetVis
            }
            if (i >= needed) {
                v.setEdgeState(0, 1f)
            }
        }
    }

    private fun invalidateColumns() {
        for (i in 0 until min(cols, columnPool.size)) {
            columnPool[i].invalidate()
        }
    }

    private fun contentWidth(): Int = ceil((cols * cell + (cols - 1) * gap).toDouble()).toInt().coerceAtLeast(1)

    private fun cellsHeight(): Int = ceil((ROWS * cell + (ROWS - 1) * gap).toDouble()).toInt().coerceAtLeast(1)

    private fun contentHeight(): Int {
        val month = if (showMonths) ceil(monthHeight.toDouble()).toInt() else 0
        return (month + cellsHeight()).coerceAtLeast(1)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val totalW = contentWidth()
        val totalH = contentHeight()
        if (showMonths) {
            monthsView.measure(
                MeasureSpec.makeMeasureSpec(totalW, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ceil(monthHeight.toDouble()).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
        }
        val colW = ceil(cell.toDouble()).toInt().coerceAtLeast(1)
        val colH = cellsHeight()
        val wSpec = MeasureSpec.makeMeasureSpec(colW, MeasureSpec.EXACTLY)
        val hSpec = MeasureSpec.makeMeasureSpec(colH, MeasureSpec.EXACTLY)
        for (i in 0 until min(cols, columnPool.size)) {
            columnPool[i].measure(wSpec, hSpec)
        }
        setMeasuredDimension(totalW, totalH)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        val gridTop = if (showMonths) ceil(monthHeight.toDouble()).toInt() else 0
        if (showMonths) {
            monthsView.layout(0, 0, measuredWidth, gridTop)
        }
        val step = cell + gap
        val colW = ceil(cell.toDouble()).toInt().coerceAtLeast(1)
        val colH = cellsHeight()
        for (i in 0 until min(cols, columnPool.size)) {
            val colView = columnPool[i]
            val colLeft = (i * step).roundToInt()
            colView.layout(colLeft, gridTop, colLeft + colW, gridTop + colH)
        }
    }

    /** Updates blind fold state ONLY on columns crossing the viewport edges; inner ones stay cached. */
    fun updateEdgeBlinds(scrollX: Int, viewport: Int) {
        val count = min(cols, columnPool.size)
        if (count <= 0 || cell <= 0f) return
        val totalW = measuredWidth
        if (viewport <= 0 || totalW <= viewport) {
            for (i in 0 until count) {
                columnPool[i].setEdgeState(0, 1f)
            }
            return
        }

        val viewLeft = scrollX.toFloat().coerceAtLeast(0f)
        val viewRight = viewLeft + viewport
        val step = cell + gap
        for (i in 0 until count) {
            val colX = i * step
            val colR = colX + cell
            if (colR <= viewLeft || colX >= viewRight) {
                columnPool[i].setEdgeState(0, 0f)
                continue
            }
            val tLeft = ((colR - viewLeft) / cell).coerceIn(0f, 1f)
            val tRight = ((viewRight - colX) / cell).coerceIn(0f, 1f)
            if (tLeft < 1f && tLeft <= tRight) {
                columnPool[i].setEdgeState(-1, tLeft)
            } else if (tRight < 1f) {
                columnPool[i].setEdgeState(1, tRight)
            } else {
                columnPool[i].setEdgeState(0, 1f)
            }
        }
    }

    private fun dp(value: Float): Float = value * density

    private inner class ColumnView(context: Context, private val colIndex: Int) : View(context) {
        private var edgeSide = 0
        private var edgeT = 1f

        fun setEdgeState(side: Int, t: Float) {
            val clamped = t.coerceIn(0f, 1f)
            if (side == edgeSide && abs(clamped - edgeT) < 0.002f) return
            val wasOff = edgeT <= 0.01f
            val nowOff = clamped <= 0.01f
            edgeSide = side
            edgeT = clamped
            if (!(wasOff && nowOff)) {
                invalidate()
            }
        }

        override fun onDraw(canvas: Canvas) {
            if (edgeT <= 0.01f) return
            val totalCols = cols
            val data = levels
            val pal = palette
            if (totalCols <= 0 || colIndex >= totalCols || data.isEmpty() || pal.isEmpty() || cell <= 0f) return
            val step = cell + gap
            val r = radius

            if (edgeSide == 0 || edgeT >= 0.999f) {
                for (row in 0 until ROWS) {
                    val index = row * totalCols + colIndex
                    if (index >= data.length) continue
                    val code = data[index]
                    if (code < '0' || code > '4') continue
                    val level = code - '0'
                    if (level >= pal.size) continue
                    val y = row * step
                    cellPaint.color = pal[level]
                    rect.set(0f, y, cell, y + cell)
                    canvas.drawRoundRect(rect, r, r, cellPaint)
                }
                return
            }

            // Native SelectAnimatedEmojiDialog-style blinds ("жалюзи") on the single edge column.
            val rawT = edgeT
            val scaleX = (rawT * (0.85f + 0.15f * rawT)).coerceIn(0f, 1f)
            val eased = rawT * rawT * (3f - 2f * rawT)
            val scaleY = 0.68f + 0.32f * eased
            val alphaFrac = (rawT * 1.25f).coerceIn(0f, 1f)
            val isLeft = edgeSide < 0
            val pivotX = if (isLeft) cell else 0f
            val localLeft = if (isLeft) -cell else 0f
            val localRight = if (isLeft) 0f else cell
            val skewDir = if (isLeft) -1f else 1f
            val midY = height * 0.5f
            val rowPull = 0.88f + 0.12f * eased

            for (row in 0 until ROWS) {
                val index = row * totalCols + colIndex
                if (index >= data.length) continue
                val code = data[index]
                if (code < '0' || code > '4') continue
                val level = code - '0'
                if (level >= pal.size) continue
                val color = pal[level]
                val baseCy = row * step + cell * 0.5f
                val cy = midY + (baseCy - midY) * rowPull
                val centerFactor = if (ROWS > 1) 1f - 2f * row / (ROWS - 1f) else 0f
                val skewY = skewDir * centerFactor * 0.22f * (1f - eased)

                cellPaint.color = color
                cellPaint.alpha = (Color.alpha(color) * alphaFrac).roundToInt().coerceIn(0, 255)

                canvas.save()
                canvas.translate(pivotX, cy)
                canvas.scale(scaleX, scaleY)
                if (skewY != 0f) {
                    canvas.skew(0f, skewY)
                }
                rect.set(localLeft, -cell * 0.5f, localRight, cell * 0.5f)
                canvas.drawRoundRect(rect, r, r, cellPaint)
                canvas.restore()
            }
        }
    }

    private class MonthStripView(
        context: Context,
        labelSize: Float,
        private val density: Float,
    ) : View(context) {

        private val monthPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            textSize = labelSize
            textAlign = Paint.Align.LEFT
        }
        private val monthFormat = SimpleDateFormat("MMM", Locale.getDefault())
        private val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.US)

        private var start: Date? = null
        private var labelColor: Int = Color.GRAY
        private var labels: List<MonthLabel> = emptyList()

        fun bind(startIso: String, cols: Int, cell: Float, gap: Float, show: Boolean, color: Int) {
            labelColor = color
            start = try {
                if (startIso.isNotEmpty()) dateFormat.parse(startIso) else null
            } catch (_: Exception) {
                null
            }
            rebuild(cols, cell, gap, show)
        }

        fun setLabelColor(color: Int) {
            if (labelColor == color) return
            labelColor = color
            invalidate()
        }

        fun rebuild(cols: Int, cell: Float, gap: Float, show: Boolean) {
            val date = start
            if (!show || cols <= 0 || cell <= 0f || date == null) {
                labels = emptyList()
                invalidate()
                return
            }
            val totalW = cols * cell + (cols - 1) * gap
            val step = cell + gap
            val calendar = Calendar.getInstance()
            calendar.time = date
            calendar.set(Calendar.HOUR_OF_DAY, 12)
            calendar.set(Calendar.MINUTE, 0)
            calendar.set(Calendar.SECOND, 0)
            calendar.set(Calendar.MILLISECOND, 0)

            val out = ArrayList<MonthLabel>(14)
            var lastMonth = -1
            var lastLabelRight = -Float.MAX_VALUE
            val minGap = 4f * density
            for (col in 0 until cols) {
                val month = calendar.get(Calendar.MONTH)
                if (month != lastMonth) {
                    val label = monthFormat.format(calendar.time)
                    val x = col * step
                    val w = monthPaint.measureText(label)
                    if (x >= lastLabelRight + minGap && x + w <= totalW) {
                        out.add(MonthLabel(label, x))
                        lastLabelRight = x + w
                    }
                    lastMonth = month
                }
                calendar.add(Calendar.DAY_OF_YEAR, 7)
            }
            labels = out
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (labels.isEmpty() || height <= 0) return
            val y = height - 3f * density
            monthPaint.color = labelColor
            for (i in labels.indices) {
                val item = labels[i]
                canvas.drawText(item.text, item.x, y, monthPaint)
            }
        }
    }
}
