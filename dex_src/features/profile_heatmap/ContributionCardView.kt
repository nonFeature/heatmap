package non.feature.heatmap.profile

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.PointF
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.text.TextPaint
import android.text.TextUtils
import android.view.Gravity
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
 * Общая база карточек активности в профиле (GitHub и WakaTime): шапка с иконкой сервиса,
 * заголовком и подписью справа, скроллящийся грид с месяцами и днями недели, палитра из темы,
 * анимация высоты строки. Подклассы задают данные, тексты шапки, футер и цель тапа.
 *
 * Three layouts share one renderer: compact (old full-year strip), large (mobile GitHub:
 * fixed cells + horizontal scroll), full (wide screens: cells fill the row, no scrolling).
 * `auto` picks full when the year fits at a readable size, large otherwise.
 */
abstract class ContributionCardView(context: Context) : FrameLayout(context) {

    private enum class Layout { COMPACT, LARGE, FULL }

    private val density = context.resources.displayMetrics.density
    private val fontScale = context.resources.displayMetrics.scaledDensity

    protected val padX = dp(18f)
    protected val padTop = dp(11.6f)
    protected val padBottom = dp(12f)
    protected val headerGap = dp(6f)

    private val compactGap = dp(1f)
    private val compactMinCell = dp(2f)
    private val compactMaxCell = dp(9f)
    private val largeCell = dp(13.5f)
    private val largeGap = dp(1.6f)
    private val largeMonth = dp(17f)
    private val fullMinCell = dp(8f)

    private val titleSize = 14f * fontScale
    protected val captionSize = 13f * fontScale
    private val labelSize = 10f * fontScale
    protected val headerHeight = maxOf(dp(18f), titleSize * 1.32f)

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val secondaryTitlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG)
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val iconRect = RectF()
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val bottomDividerPaint = Paint()
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = labelSize
        textAlign = Paint.Align.LEFT
    }
    private val weekdayNames = DateFormatSymbols(Locale.getDefault()).shortWeekdays
    private val weekdayWidth = computeWeekdayWidth()

    protected val strip: ContributionGridView
    protected val scroll: ContributionScrollView
    /** Framework-only child for ItemOptions: Python can proxy it unlike this DEX-defined card. */
    internal val editAnchor: FrameLayout

    protected var host: Any? = null
    protected var login: String? = null
    protected var levels: String? = null
    protected var cols = 0
    protected var start = ""
    protected var paletteSpec = ""
    protected var palette: IntArray = DEFAULT_DARK
    protected var cardViewMode = "auto"
    protected var titleFace: Typeface? = null
    protected var cardNeedsDivider = false
    protected var pendingScrollEnd = false
    protected var pendingColorRefresh = false

    private var layout = Layout.LARGE
    private var layoutCell = largeCell
    private var layoutGap = largeGap
    private var layoutMonth = largeMonth
    private var layoutLabels = true
    private var layoutLabelAlpha = 1f
    private var layoutGutter = weekdayWidth

    protected var cardBgColor = 0
    protected var titleColor = 0
    protected var secondaryColor = 0
    private var showLineDivider = false
    private var bottomDividerColor = 0
    private var paletteAnimator: ValueAnimator? = null
    private var paletteTarget: IntArray? = null
    private var layoutAnimator: ValueAnimator? = null
    private var pendingLayoutAnimation: LayoutMetrics? = null
    private var snapLayoutOnNextMeasure = true
    private var layoutAnimationActive = false
    private var layoutScrollAnchoring = false
    private var pendingScrollAnchor = false
    private val scrollAnchor = HeatmapScrollAnchor()
    private var layoutAnimationStartHeight = 0f
    private var layoutAnimationEndHeight = 0f
    private var resizeTransitionRequested = false

    private var scrollHost: Any? = null
    private var scrollKind = ""

    private data class LayoutMetrics(
        val mode: Layout,
        val cell: Float,
        val gap: Float,
        val month: Float,
        val labels: Boolean,
        val gutter: Float,
    )

    private var curHeight = 0f
    private var targetHeight = 0
    private var animator: ValueAnimator? = null
    private var snapNext = true
    private var hadContent = false

    init {
        setWillNotDraw(false)
        strip = ContributionGridView(context, labelSize)
        scroll = ContributionScrollView(context, strip)
        editAnchor = FrameLayout(context).apply {
            isClickable = false
            isFocusable = false
            importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        }
        addView(scroll)
        addView(editAnchor)
        strip.setMetrics(largeCell, largeGap, largeMonth, true)
    }

    // --- Контракт подклассов ---

    /** Иконка сервиса в шапке (res/svg, растеризуется Python-стороной). */
    protected abstract val serviceIconName: String

    /** Идентификатор карточки для редактирования по зажатию ("github"/"wakatime"). */
    protected abstract val cardKind: String

    /** Карточка что-то показывает; пустая схлопнута в нулевую высоту. */
    protected abstract fun hasContent(): Boolean

    /** Грид виден (у WakaTime выключается режимом "stats"). */
    protected abstract fun gridVisible(): Boolean

    /** Заголовок шапки; null/пустой — не рисуется. */
    protected abstract fun titleText(): String?

    /** Отображаемое имя рядом с логином; пустое — только основной заголовок. */
    protected open fun secondaryTitleText(): String = ""

    /** Имена из публичного профиля не должны создавать многострочную шапку. */
    protected fun singleLineName(raw: String): String {
        val result = StringBuilder(raw.length)
        var pendingSpace = false
        for (char in raw) {
            if (char.isWhitespace()) {
                pendingSpace = result.isNotEmpty()
            } else {
                if (pendingSpace) result.append(' ')
                result.append(char)
                pendingSpace = false
            }
        }
        return result.toString()
    }

    /** Подпись справа в шапке; пустая — не рисуется. */
    protected abstract fun rightHeaderText(): String

    /** Полная высота карточки при текущей раскладке. */
    protected abstract fun measureContentHeight(width: Int): Int

    /** Футер под гридом; по умолчанию отсутствует. */
    protected open fun drawFooter(canvas: Canvas) {}

    /** Доп. краски подкласса после перечтения цветов темы. */
    protected open fun onThemePaintsUpdated() {}

    protected fun dp(value: Float): Float = value * density

    /** Высота грида в текущей раскладке: полоса месяцев + 7 рядов клеток. */
    protected fun gridHeight(): Float = layoutMonth + ROWS * layoutCell + (ROWS - 1) * layoutGap

    protected fun secondaryOrGray(): Int = if (secondaryColor != 0) secondaryColor else Color.GRAY

    /** Fallback основного текста для сервисов с отличающейся исторической совместимостью. */
    protected open fun titleFallbackColor(): Int = Color.GRAY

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

    /**
     * Снап высоты, кроме смены режима на уже видимой карточке — та анимируется.
     * Появление/исчезновение данных анимирует сам RecyclerView через updateListAnimated.
     * Возвращает true, если это был режимный свитч на видимой карточке.
     */
    protected fun prepareForBind(newHost: Any?, kind: String) {
        val hostChanged = scrollHost !== newHost || scrollKind != kind
        val initialContent = !hadContent
        if (!hostChanged && !initialContent) return
        scrollHost = newHost
        scrollKind = kind
        snapLayoutOnNextMeasure = hostChanged || initialContent
        snapNext = snapLayoutOnNextMeasure
        cancelLayoutAnimation()
        scroll.cancelPendingScroll()
        scrollAnchor.clear()
        pendingScrollAnchor = false
        pendingScrollEnd = hostChanged || initialContent
    }

    protected fun updateHeightAnimationState(modeChanged: Boolean): Boolean {
        val content = hasContent()
        if (!snapLayoutOnNextMeasure && hadContent && content && modeChanged) resetScrollForViewModeChange()
        val animatedSwitch = !snapLayoutOnNextMeasure && hadContent && content && modeChanged
        snapNext = !animatedSwitch
        resizeTransitionRequested = resizeTransitionRequested || animatedSwitch
        hadContent = content
        return animatedSwitch
    }

    /** Смена режима из подкласса (WakaTime display mode): ресайз анимируется, если карточка видима. */
    protected fun animateNextResize() {
        snapNext = !hadContent
        resizeTransitionRequested = hadContent
    }

    protected fun resetScrollForViewModeChange() {
        // The legacy entry point is also used by WakaTime's display-mode setter.
        if (snapLayoutOnNextMeasure || !gridVisible()) return
        val target = resolvedLayoutMetrics(width)
        val current = LayoutMetrics(layout, layoutCell, layoutGap, layoutMonth, layoutLabels, layoutGutter)
        if (!layoutScrollAnchoring && target == current) return
        captureScrollAnchorForLayoutChange()
    }

    private fun captureScrollAnchorForLayoutChange() {
        // Capture laid-out geometry once, never an already-clamped transition frame.
        if (!pendingScrollAnchor && !layoutScrollAnchoring) {
            scrollAnchor.capture(scroll.scrollX, scroll.width, strip.width)
        }
        pendingScrollEnd = false
        pendingScrollAnchor = true
        scroll.cancelPendingScroll()
        scroll.stopForLayoutAnimation()
    }

    private fun measureContentHeightFor(metrics: LayoutMetrics): Int {
        val oldMetrics = LayoutMetrics(layout, layoutCell, layoutGap, layoutMonth, layoutLabels, layoutGutter)
        val oldAlpha = layoutLabelAlpha
        applyLayoutMetrics(metrics)
        val result = measureContentHeight(width)
        applyLayoutMetrics(oldMetrics, oldAlpha, oldAlpha > 0f)
        return result
    }

    /** Re-reads colours from the host's ResourcesProvider (including ProfileColorTheme transitions). */
    fun refreshThemeColors() {
        if (!isAttachedToWindow) {
            pendingColorRefresh = true
            return
        }
        pendingColorRefresh = false
        val changed = updateThemeColors()
        if (!changed) return
        if (gridVisible()) {
            strip.setPaletteAndLabelColor(palette, secondaryOrGray())
        }
        invalidate()
    }

    protected fun updateThemeColors(): Boolean {
        val prevBg = cardBgColor
        val prevTitle = titleColor
        val prevSecondary = secondaryColor
        val prevShowLine = showLineDivider
        val prevBottomDivider = bottomDividerColor
        val prevPalette = palette

        cardBgColor = ProfileCardsHook.themeColor("key_windowBackgroundWhite", host)
        titleColor = ProfileCardsHook.primaryTextColor(host)
        secondaryColor = ProfileCardsHook.secondaryTextColor(host)
        showLineDivider = ProfileCardsHook.isLineDividerStyle()
        bottomDividerColor = if (showLineDivider) ProfileCardsHook.dividerLineColor(host) else 0
        scroll.setMonthFadeColor(cardBgColor)

        val resolved = resolveThemePalette(host, paletteSpec)
        val animatePalette = hadContent && isAttachedToWindow && palette.isNotEmpty() && !palette.contentEquals(resolved)
        if (hadContent && isAttachedToWindow && paletteTarget?.contentEquals(resolved) == true) {
            // Repeated refresh for the same target must not restart the transition.
        } else if (animatePalette) {
            animatePaletteTo(resolved)
        } else {
            cancelPaletteAnimation()
            palette = resolved
        }
        onThemePaintsUpdated()

        return prevBg != cardBgColor ||
            prevTitle != titleColor ||
            prevSecondary != secondaryColor ||
            prevShowLine != showLineDivider ||
            prevBottomDivider != bottomDividerColor ||
            !prevPalette.contentEquals(resolved)
    }

    /** Плавно перекрашивает клетки между старой и новой палитрой. */
    private fun animatePaletteTo(target: IntArray) {
        cancelPaletteAnimation()
        val from = palette.copyOf()
        paletteTarget = target.copyOf()
        val value = ValueAnimator.ofFloat(0f, 1f)
        value.duration = 220L
        value.interpolator = DecelerateInterpolator()
        value.addUpdateListener { anim ->
            palette = blendPalettes(from, target, anim.animatedValue as Float)
            strip.setPaletteAndLabelColor(palette, secondaryOrGray())
            invalidate()
        }
        value.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (paletteAnimator !== value) return
                palette = target.copyOf()
                strip.setPaletteAndLabelColor(palette, secondaryOrGray())
                paletteAnimator = null
                paletteTarget = null
                invalidate()
            }
        })
        paletteAnimator = value
        value.start()
    }

    private fun cancelPaletteAnimation() {
        val previous = paletteAnimator
        paletteAnimator = null
        paletteTarget = null
        previous?.removeAllListeners()
        previous?.cancel()
    }

    open fun releaseResources() {
        cancelAnimator()
        cancelPaletteAnimation()
        cancelLayoutAnimation()
        scrollAnchor.clear()
        pendingScrollAnchor = false
        scroll.cancelPendingScroll()
        scrollHost = null
        scrollKind = ""
        host = null
    }

    fun setViewMode(view: String) {
        val normalized = normalizeViewMode(view)
        if (this.cardViewMode == normalized) return
        this.cardViewMode = normalized
        if (hadContent) resetScrollForViewModeChange()
        snapNext = !hadContent
        requestLayout()
        invalidate()
    }

    fun setNeedsDivider(needs: Boolean) {
        if (this.cardNeedsDivider == needs) return
        this.cardNeedsDivider = needs
        invalidate()
    }

    override fun dispatchSetPressed(pressed: Boolean) {}

    private fun inScrollableGrid(x: Float, y: Float): Boolean =
        scroll.visibility == VISIBLE && x >= scroll.left && x < scroll.right &&
            y >= scroll.top && y < scroll.bottom && scroll.canScroll()

    // RecyclerListView starts its selector on DOWN, before it knows whether this is a swipe.
    internal fun deferGridRipple(x: Float, y: Float): Boolean {
        if (!inScrollableGrid(x, y)) return false
        scroll.pendingPress = PointF(x, y)
        return true
    }

    private val releaseGridPress = Runnable { editAnchor.isPressed = false }

    internal fun showGridRipple(longPress: Boolean = false) {
        val point = scroll.pendingPress ?: return
        if (!longPress && !scroll.tapCompleted) return
        scroll.pendingPress = null
        scroll.tapCompleted = false
        if (!isAttachedToWindow) return
        // The non-clickable anchor covers the row and is clipped by the profile section.
        val selector = ProfileCardsHook.gridSelector(host) ?: return
        editAnchor.background = selector
        selector.setHotspot(point.x, point.y)
        editAnchor.isPressed = true
        editAnchor.postDelayed(releaseGridPress, ViewConfiguration.getPressedStateDuration().toLong())
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // RecyclerListViewItemClickListener probes clickable rows on ACTION_DOWN with eventTime==0 && downTime==0
        // and local (x, y). Only claim the touch when stopping an active fling so tapping a moving strip stops it.
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.eventTime == 0L && event.downTime == 0L) {
            scroll.pendingPress = null
            if (editAnchor.isPressed) {
                editAnchor.removeCallbacks(releaseGridPress)
                editAnchor.isPressed = false
            }
            return inScrollableGrid(event.x, event.y) && scroll.isActivelyFlinging()
        }
        return false
    }

    /** Chooses compact/large/full by the setting and, for `auto`, by the available width. */
    private fun resolvedLayoutMetrics(width: Int): LayoutMetrics {
        val mode = when (cardViewMode) {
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
        return LayoutMetrics(mode, cell, gap, month, labels, if (labels) weekdayWidth else 0f)
    }

    private fun resolveLayout(width: Int) {
        val target = resolvedLayoutMetrics(width)
        val current = LayoutMetrics(layout, layoutCell, layoutGap, layoutMonth, layoutLabels, layoutGutter)
        if (layoutAnimator != null) return
        if (target == current) {
            snapLayoutOnNextMeasure = false
            if (resizeTransitionRequested && layoutAnimator == null && pendingLayoutAnimation == null && hadContent && isAttachedToWindow) {
                pendingLayoutAnimation = current
                post {
                    if (isAttachedToWindow && pendingLayoutAnimation == current) animateLayoutTo(current)
                }
            }
            return
        }
        if (pendingLayoutAnimation == target) return
        if (snapLayoutOnNextMeasure || !hadContent || !isAttachedToWindow) {
            applyLayoutMetrics(target)
            snapLayoutOnNextMeasure = false
        } else {
            captureScrollAnchorForLayoutChange()
            pendingLayoutAnimation = target
            if (isInLayout) {
                post {
                    if (isAttachedToWindow && pendingLayoutAnimation == target) animateLayoutTo(target)
                }
            } else {
                animateLayoutTo(target)
            }
        }
    }

    private fun applyLayoutMetrics(metrics: LayoutMetrics, labelAlpha: Float = if (metrics.labels) 1f else 0f, showTransitionLabels: Boolean = false) {
        layout = metrics.mode
        layoutCell = metrics.cell
        layoutGap = metrics.gap
        layoutMonth = metrics.month
        layoutLabels = metrics.labels
        layoutGutter = metrics.gutter
        layoutLabelAlpha = labelAlpha
        strip.setLabelAlpha(layoutLabelAlpha)
        strip.setMetrics(metrics.cell, metrics.gap, metrics.month, metrics.month > 0f || showTransitionLabels)
    }

    private fun animateLayoutTo(target: LayoutMetrics) {
        if (layoutAnimator != null) return
        pendingLayoutAnimation = null
        val from = LayoutMetrics(layout, layoutCell, layoutGap, layoutMonth, layoutLabels, layoutGutter)
        val anchorScroll = gridVisible() && from != target
        if (anchorScroll) captureScrollAnchorForLayoutChange()
        layoutScrollAnchoring = anchorScroll
        // A WakaTime footer-only resize must not restore or reset grid scrolling.
        if (!anchorScroll) pendingScrollAnchor = false
        layoutAnimationStartHeight = curHeight
        layoutAnimationEndHeight = measureContentHeightFor(target).toFloat()
        layoutAnimationActive = true
        val value = ValueAnimator.ofFloat(0f, 1f)
        value.duration = 260L
        value.interpolator = DecelerateInterpolator()
        value.addUpdateListener { anim ->
            val amount = anim.animatedValue as Float
            val fromAlpha = if (from.labels) 1f else 0f
            val targetAlpha = if (target.labels) 1f else 0f
            val labels = from.labels || target.labels
            val alpha = lerpMetric(fromAlpha, targetAlpha, amount)
            applyLayoutMetrics(
                LayoutMetrics(
                    if (amount < 0.5f) from.mode else target.mode,
                    lerpMetric(from.cell, target.cell, amount),
                    lerpMetric(from.gap, target.gap, amount),
                    lerpMetric(from.month, target.month, amount),
                    labels,
                    lerpMetric(from.gutter, target.gutter, amount),
                ),
                labelAlpha = alpha,
                showTransitionLabels = labels && alpha > 0f,
            )
            strip.setLabelAlpha(layoutLabelAlpha)
            curHeight = layoutAnimationStartHeight + (layoutAnimationEndHeight - layoutAnimationStartHeight) * amount
            targetHeight = layoutAnimationEndHeight.roundToInt()
            requestLayout()
            invalidate()
        }
        value.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                if (layoutAnimator !== value) return
                applyLayoutMetrics(target)
                if (anchorScroll) pendingScrollAnchor = true
                layoutScrollAnchoring = false
                layoutAnimationActive = false
                resizeTransitionRequested = false
                snapLayoutOnNextMeasure = false
                curHeight = layoutAnimationEndHeight
                targetHeight = layoutAnimationEndHeight.roundToInt()
                layoutAnimator = null
                requestLayout()
                invalidate()
            }
        })
        layoutAnimator = value
        value.start()
    }

    private fun lerpMetric(from: Float, to: Float, amount: Float): Float = from + (to - from) * amount

    private fun cancelLayoutAnimation() {
        // An interrupted frame may already have the final targetHeight, but not curHeight.
        if (layoutAnimator != null || pendingLayoutAnimation != null) snapNext = true
        layoutAnimator?.removeAllListeners()
        layoutAnimator?.cancel()
        layoutAnimator = null
        pendingLayoutAnimation = null
        layoutAnimationActive = false
        layoutScrollAnchoring = false
        resizeTransitionRequested = false
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (!hasContent()) {
            applyTarget(0)
            editAnchor.measure(
                MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(curHeight.toInt(), MeasureSpec.EXACTLY),
            )
            setMeasuredDimension(width, curHeight.toInt())
            return
        }
        if (gridVisible()) {
            resolveLayout(width)
            val viewport = (width - padX * 2 - layoutGutter).coerceAtLeast(1f)
            scroll.measure(
                MeasureSpec.makeMeasureSpec(viewport.toInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ceil(gridHeight().toDouble()).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
        }
        applyTarget(measureContentHeight(width))
        editAnchor.measure(
            MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(curHeight.toInt(), MeasureSpec.EXACTLY),
        )
        setMeasuredDimension(width, curHeight.toInt())
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        editAnchor.layout(0, 0, width, height)
        if (scroll.visibility != VISIBLE) return
        val contentLeft = (padX + layoutGutter).toInt()
        val contentTop = (padTop + headerHeight + headerGap).toInt()
        val viewport = (width - contentLeft - padX.toInt()).coerceAtLeast(1)
        scroll.layout(contentLeft, contentTop, contentLeft + viewport, contentTop + scroll.measuredHeight)

        val maxScroll = (strip.measuredWidth - viewport).coerceAtLeast(0)
        if (layoutScrollAnchoring || pendingScrollAnchor) {
            scroll.scrollTo(scrollAnchor.offset(viewport, strip.width), 0)
            // A posted animation has not started yet; keep the pre-change anchor
            // through that first layout and through the final measured geometry.
            if (!layoutAnimationActive && pendingLayoutAnimation == null) pendingScrollAnchor = false
        } else if (pendingScrollEnd) {
            pendingScrollEnd = false
            scroll.scrollTo(maxScroll, 0)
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
        if (layoutAnimationActive || pendingLayoutAnimation != null) return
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pendingColorRefresh) {
            refreshThemeColors()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        cancelAnimator()
        cancelPaletteAnimation()
        cancelLayoutAnimation()
        pendingColorRefresh = true
        scroll.cancelPendingScroll()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        if (!hasContent()) return
        drawHeader(canvas)
        if (gridVisible()) drawWeekdayLabels(canvas)
        if (cardNeedsDivider && showLineDivider && bottomDividerColor != 0 && height > 0) {
            bottomDividerPaint.color = bottomDividerColor
            canvas.drawRect(padX, height - 1f, width - padX, height.toFloat(), bottomDividerPaint)
        }
        drawFooter(canvas)
    }

    /** Шапка: иконка + заголовок слева, подпись справа. */
    private fun drawHeader(canvas: Canvas) {
        val baseline = padTop + headerHeight * 0.75f

        var reservedRight = 0f
        val rightText = rightHeaderText()
        if (rightText.isNotEmpty()) {
            captionPaint.typeface = Typeface.DEFAULT
            captionPaint.textSize = captionSize
            captionPaint.color = secondaryOrGray()
            captionPaint.textAlign = Paint.Align.RIGHT
            val capW = captionPaint.measureText(rightText)
            if (capW <= width - padX * 2) {
                canvas.drawText(rightText, width - padX, baseline, captionPaint)
                reservedRight = capW + dp(10f)
            }
        }

        val title = titleText()
        if (!title.isNullOrEmpty()) {
            titlePaint.typeface = titleFace ?: Typeface.DEFAULT_BOLD
            titlePaint.textSize = titleSize
            titlePaint.color = if (titleColor != 0) titleColor else titleFallbackColor()
            titlePaint.textAlign = Paint.Align.LEFT
            val iconW = drawServiceIcon(canvas, baseline, titlePaint)
            val maxTitleW = (width - padX * 2 - reservedRight - iconW).coerceAtLeast(0f)
            val label = TextUtils.ellipsize(title, titlePaint, maxTitleW, TextUtils.TruncateAt.END)
            if (label.isNotEmpty()) {
                canvas.drawText(label, 0, label.length, padX + iconW, baseline, titlePaint)
                val secondary = singleLineName(secondaryTitleText())
                if (secondary.isNotEmpty() && !secondary.equals(title.trim(), ignoreCase = true)) {
                    secondaryTitlePaint.typeface = Typeface.DEFAULT
                    secondaryTitlePaint.textSize = titleSize
                    secondaryTitlePaint.color = secondaryOrGray()
                    secondaryTitlePaint.alpha = (Color.alpha(secondaryTitlePaint.color) * 0.6f).roundToInt()
                    secondaryTitlePaint.textAlign = Paint.Align.LEFT
                    val titleW = titlePaint.measureText(label, 0, label.length)
                    val gap = dp(6f)
                    val remaining = (maxTitleW - titleW - gap).coerceAtLeast(0f)
                    val name = TextUtils.ellipsize(secondary, secondaryTitlePaint, remaining, TextUtils.TruncateAt.END)
                    if (name.isNotEmpty()) {
                        canvas.drawText(name, 0, name.length, padX + iconW + titleW + gap, baseline, secondaryTitlePaint)
                    }
                }
            }
        }
    }

    /** Иконка сервиса слева от заголовка, тонируется в цвет текста. Возвращает занятую ширину. */
    private fun drawServiceIcon(canvas: Canvas, baseline: Float, paint: TextPaint): Float {
        val bmp = ProfileCardsHook.serviceIcon(serviceIconName) ?: return 0f
        val size = paint.textSize * 1.05f
        val mid = baseline + (paint.ascent() + paint.descent()) / 2f
        iconRect.set(padX, mid - size / 2f, padX + size, mid + size / 2f)
        iconPaint.colorFilter = PorterDuffColorFilter(paint.color, PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bmp, null, iconRect, iconPaint)
        return size + dp(6f)
    }

    /** Mon/Wed/Fri on the left, pinned and flush-aligned with the handle: only the year itself scrolls. Hidden in compact mode. */
    private fun drawWeekdayLabels(canvas: Canvas) {
        if (layoutLabelAlpha <= 0f) return
        val bodyTop = padTop + headerHeight + headerGap + layoutMonth
        labelPaint.textSize = labelSize
        labelPaint.color = secondaryOrGray()
        labelPaint.alpha = (Color.alpha(labelPaint.color) * layoutLabelAlpha).roundToInt().coerceIn(0, 255)
        labelPaint.textAlign = Paint.Align.LEFT
        for (row in intArrayOf(1, 3, 5)) {
            val name = if (row + 1 < weekdayNames.size) weekdayNames[row + 1] else ""
            if (name.isEmpty()) continue
            val y = bodyTop + row * (layoutCell + layoutGap) + layoutCell * 0.5f + labelSize * 0.33f
            canvas.drawText(name, padX, y, labelPaint)
        }
    }

    internal abstract fun onCardClick()

    internal fun onCardLongClick(): Boolean {
        scroll.cancelTouch()
        ProfileCardsHook.requestEdit(this, host, cardKind)
        return true
    }

    companion object {
        private val ACCENT_STEPS = floatArrayOf(0.0f, 0.32f, 0.56f, 0.78f, 1.0f)

        internal val DEFAULT_DARK = intArrayOf(
            Color.parseColor("#2d333b"),
            Color.parseColor("#0e4429"),
            Color.parseColor("#006d32"),
            Color.parseColor("#26a641"),
            Color.parseColor("#39d353"),
        )

        // Точная палитра WakaTime с её дашборда: 0 — пусто, 1..5 — активность.
        private val WAKA_LIGHT = intArrayOf(
            Color.parseColor("#EBEDF0"),
            Color.parseColor("#B4C7D9"),
            Color.parseColor("#8BAAC5"),
            Color.parseColor("#527DA4"),
            Color.parseColor("#36526C"),
            Color.parseColor("#000000"),
        )

        private val WAKA_DARK = intArrayOf(
            Color.parseColor("#161B22"),
            Color.parseColor("#36526C"),
            Color.parseColor("#527DA4"),
            Color.parseColor("#8BAAC5"),
            Color.parseColor("#B4C7D9"),
            Color.parseColor("#EBEDF0"),
        )

        fun normalizeViewMode(raw: String?): String {
            val mode = raw?.trim()?.lowercase() ?: "auto"
            return if (mode == "compact" || mode == "large" || mode == "full") mode else "auto"
        }

        fun resolveThemePalette(host: Any?, fallbackSpec: String?): IntArray {
            return try {
                resolveThemePaletteInternal(host, fallbackSpec)
            } catch (t: Throwable) {
                PluginLog.logOnce("palette-resolve", "palette '${fallbackSpec ?: ""}': ${t.javaClass.simpleName}")
                if (fallbackSpec?.trim()?.lowercase() == "theme") {
                    DEFAULT_DARK.copyOf()
                } else {
                    try {
                        resolveThemePaletteInternal(host, "theme")
                    } catch (fallback: Throwable) {
                        PluginLog.logOnce("palette-theme-fallback", "theme palette: ${fallback.javaClass.simpleName}")
                        DEFAULT_DARK.copyOf()
                    }
                }
            }
        }

        private fun resolveThemePaletteInternal(host: Any?, fallbackSpec: String?): IntArray {
            val rawSpec = fallbackSpec?.trim().orEmpty()
            val spec = rawSpec.lowercase()
            val forceMonochrome = ProfileCardsHook.isDebugProfileColors(host)
            // Старый формат — готовые пять цветов.
            if (spec.startsWith("#") && !forceMonochrome) return parsePalette(rawSpec)
            val bgRaw = ProfileCardsHook.themeColor("key_windowBackgroundWhite", host)
            val fgRaw = ProfileCardsHook.themeColor("key_windowBackgroundWhiteBlackText", host)
            val themeAccentRaw = ProfileCardsHook.themeColor("key_featuredStickers_addButton", host)
            if (bgRaw == 0 || fgRaw == 0) {
                if (spec != "theme") return resolveThemePaletteInternal(host, "theme")
                return DEFAULT_DARK.copyOf()
            }
            // В дебажном Profile color design весь профиль залит peer-цветом;
            // цветные клетки сливаются, поэтому принудительно держим монохром.
            if (forceMonochrome) {
                val bg = Color.rgb(Color.red(bgRaw), Color.green(bgRaw), Color.blue(bgRaw))
                val fg = compositeOver(fgRaw, bg)
                return IntArray(6) { idx -> mixRgb(bg, fg, if (idx == 0) 0.08f else idx / 5f) }
            }
            if (spec == "service:wk") {
                val bg = Color.rgb(Color.red(bgRaw), Color.green(bgRaw), Color.blue(bgRaw))
                val luminance = (0.299f * Color.red(bg) + 0.587f * Color.green(bg) + 0.114f * Color.blue(bg)) / 255f
                return (if (luminance < 0.5f) WAKA_DARK else WAKA_LIGHT).copyOf()
            }
            if (spec == "mono") {
                val bg = Color.rgb(Color.red(bgRaw), Color.green(bgRaw), Color.blue(bgRaw))
                val fg = compositeOver(fgRaw, bg)
                return IntArray(6) { idx -> mixRgb(bg, fg, if (idx == 0) 0.08f else idx / 5f) }
            }
            if (spec == "music") {
                val colors = ProfileCardsHook.musicCoverPalette(host)
                if (colors != null) {
                    val bg = Color.rgb(Color.red(bgRaw), Color.green(bgRaw), Color.blue(bgRaw))
                    val fg = compositeOver(fgRaw, bg)
                    return musicRamp(bg, fg, colors)
                }
            }
            val accentRaw = when {
                spec.startsWith("service:") -> serviceAccent(spec.removePrefix("service:"))
                spec == "profile" -> ProfileCardsHook.profileAccent(host).takeIf { it != 0 } ?: themeAccentRaw
                else -> themeAccentRaw
            }
            if (accentRaw == 0) {
                if (spec != "theme") return resolveThemePaletteInternal(host, "theme")
                return DEFAULT_DARK.copyOf()
            }
            val bg = Color.rgb(Color.red(bgRaw), Color.green(bgRaw), Color.blue(bgRaw))
            val fg = compositeOver(fgRaw, bg)
            val accent = compositeOver(accentRaw, bg)
            return IntArray(ACCENT_STEPS.size) { idx ->
                val step = ACCENT_STEPS[idx]
                if (step <= 0f) mixRgb(bg, fg, 0.10f) else mixRgb(bg, accent, step)
            }
        }

        private fun serviceAccent(service: String): Int = when (service) {
            "gh" -> Color.parseColor("#2EA043")
            else -> 0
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

        /**
         * Музыкальная рампа: оттенок берём от обложки, а различимость уровней
         * обеспечиваем плановой сеткой светлоты. Два цвета карточки сами по себе
         * почти всегда близки по яркости, и линейный микс между ними даёт
         * неразличимые ступени.
         */
        private fun musicRamp(bg: Int, fg: Int, colors: IntArray): IntArray {
            val zero = mixRgb(bg, fg, 0.10f)
            val raw = colors.filter { it != 0 }
                .map { Color.rgb(Color.red(it), Color.green(it), Color.blue(it)) }
            if (raw.isEmpty()) return IntArray(6) { idx -> if (idx == 0) zero else mixRgb(bg, fg, idx / 5f) }
            // The first color is the selected accent. Keep one hue for the
            // whole ramp; unrelated swatches must not manufacture new colors.
            val accent = raw.first()
            val accentHsl = rgbToHsl(accent)
            val chromatic = accentHsl[1] >= 0.14f
            val hue = if (chromatic) accentHsl[0] else 0f
            val saturation = if (chromatic) accentHsl[1].coerceAtMost(0.9f) else 0f
            val darkTheme = luma(bg) < 0.5f
            val lStart = if (darkTheme) 0.22f else 0.78f
            val lEnd = if (darkTheme) 0.58f else 0.36f
            val result = IntArray(6)
            result[0] = zero
            for (idx in 1..5) {
                val t = (idx - 1) / 4f
                result[idx] = hslToColor(hue, saturation, lStart + (lEnd - lStart) * t)
            }
            return result
        }

        private fun luma(color: Int): Float =
            (0.299f * Color.red(color) + 0.587f * Color.green(color) + 0.114f * Color.blue(color)) / 255f

        private fun rgbToHsl(color: Int): FloatArray {
            val r = Color.red(color) / 255f
            val g = Color.green(color) / 255f
            val b = Color.blue(color) / 255f
            val max = maxOf(r, g, b)
            val min = minOf(r, g, b)
            val l = (max + min) / 2f
            if (max == min) return floatArrayOf(0f, 0f, l)
            val d = max - min
            val s = if (l > 0.5f) d / (2f - max - min) else d / (max + min)
            val h = when (max) {
                r -> (g - b) / d + (if (g < b) 6f else 0f)
                g -> (b - r) / d + 2f
                else -> (r - g) / d + 4f
            } * 60f
            return floatArrayOf(h, s, l)
        }

        private fun hslToColor(h: Float, s: Float, l: Float): Int {
            val hue = ((h % 360f) + 360f) % 360f
            val c = (1f - abs(2f * l - 1f)) * s
            val x = c * (1f - abs(hue / 60f % 2f - 1f))
            val m = l - c / 2f
            val (r, g, b) = when {
                hue < 60f -> Triple(c, x, 0f)
                hue < 120f -> Triple(x, c, 0f)
                hue < 180f -> Triple(0f, c, x)
                hue < 240f -> Triple(0f, x, c)
                hue < 300f -> Triple(x, 0f, c)
                else -> Triple(c, 0f, x)
            }
            return Color.rgb(
                ((r + m) * 255f).roundToInt().coerceIn(0, 255),
                ((g + m) * 255f).roundToInt().coerceIn(0, 255),
                ((b + m) * 255f).roundToInt().coerceIn(0, 255),
            )
        }


        internal fun blendPalettes(from: IntArray, to: IntArray, amount: Float): IntArray {
            val size = maxOf(from.size, to.size)
            if (size == 0) return IntArray(0)
            val fromLast = from.lastOrNull() ?: to.lastOrNull() ?: Color.GRAY
            val toLast = to.lastOrNull() ?: fromLast
            return IntArray(size) { idx ->
                val a = from.getOrNull(idx) ?: fromLast
                val b = to.getOrNull(idx) ?: toLast
                mixRgb(a, b, amount)
            }
        }

        fun parsePalette(spec: String?): IntArray {
            if (spec.isNullOrEmpty()) return DEFAULT_DARK
            val parts = spec.split(",")
            if (parts.size < 5) {
                PluginLog.logOnce("palette-short", "palette too short: '$spec'")
                return DEFAULT_DARK
            }
            val result = IntArray(parts.size)
            for (i in parts.indices) {
                result[i] = try {
                    Color.parseColor(parts[i].trim())
                } catch (t: Throwable) {
                    PluginLog.logOnce("palette-bad", "palette parse '${parts[i]}': ${t.javaClass.simpleName}")
                    Color.GRAY
                }
            }
            return result
        }
    }
}

/**
 * Scrollable container driving ColumnView Venetian blinds ("жалюзи") only on the edge-crossing
 * columns plus a tiny fade on the month header strip, without touching inner RenderNodes.
 * Taps and long-presses stay owned by RecyclerListView.
 */
class ContributionScrollView(
    context: Context,
    private val strip: ContributionGridView,
) : HorizontalScrollView(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(value: Float): Float = value * density

    private val touchSlop = ViewConfiguration.get(context).scaledTouchSlop.toFloat()
    private val monthFadeWidth = dp(12f)
    private val monthLeftPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val monthRightPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private var monthFadeColor = 0
    private var shaderWidth = 0
    private var leftMonthAlpha = 0f
    private var rightMonthAlpha = 0f

    private var flinging = false
    private var lastFlingFrameUptimeMs = 0L
    private var downX = 0f
    private var downY = 0f
    private var draggingHorizontally = false
    private var ignoringUntilUp = false
    internal var pendingPress: PointF? = null
    internal var tapCompleted = false
    private var pendingScrollToken = 0

    init {
        isHorizontalScrollBarEnabled = false
        isClickable = false
        isLongClickable = false
        overScrollMode = OVER_SCROLL_NEVER
        addView(strip, FrameLayout.LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT, Gravity.RIGHT))
    }

    fun canScroll(): Boolean {
        val child = getChildAt(0) ?: return false
        return child.width > (width - paddingLeft - paddingRight)
    }

    fun isActivelyFlinging(): Boolean =
        flinging && (SystemClock.uptimeMillis() - lastFlingFrameUptimeMs < 48L)

    fun cancelTouch() {
        pendingPress = null
        tapCompleted = false
        draggingHorizontally = false
        ignoringUntilUp = true
        val now = SystemClock.uptimeMillis()
        val cancel = MotionEvent.obtain(now, now, MotionEvent.ACTION_CANCEL, 0f, 0f, 0)
        try {
            super.onTouchEvent(cancel)
        } finally {
            cancel.recycle()
        }
    }

    fun scrollToRightEdge() {
        scrollTo((strip.right - width + paddingRight).coerceAtLeast(0), 0)
    }

    fun stopForLayoutAnimation() {
        val now = SystemClock.uptimeMillis()
        val down = MotionEvent.obtain(now, now, MotionEvent.ACTION_DOWN, 0f, 0f, 0)
        try {
            super.onTouchEvent(down)
        } finally {
            down.recycle()
        }
        cancelTouch()
        flinging = false
    }

    override fun fling(velocityX: Int) {
        flinging = true
        lastFlingFrameUptimeMs = SystemClock.uptimeMillis()
        super.fling(velocityX)
    }

    override fun computeScroll() {
        val prevX = scrollX
        super.computeScroll()
        if (flinging) {
            if (scrollX != prevX) {
                lastFlingFrameUptimeMs = SystemClock.uptimeMillis()
            } else if (SystemClock.uptimeMillis() - lastFlingFrameUptimeMs > 32L) {
                flinging = false
            }
        }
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
        pendingPress = null
        tapCompleted = false
        pendingScrollToken++
        flinging = false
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

    override fun onInterceptTouchEvent(ev: MotionEvent): Boolean {
        if (!canScroll()) return false
        return super.onInterceptTouchEvent(ev)
    }

    override fun onTouchEvent(ev: MotionEvent): Boolean {
        if (!canScroll()) return false
        when (ev.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                flinging = false
                tapCompleted = false
                downX = ev.x
                downY = ev.y
                draggingHorizontally = false
                ignoringUntilUp = false
                return super.onTouchEvent(ev)
            }
            MotionEvent.ACTION_MOVE -> {
                if (ignoringUntilUp) return false
                if (!draggingHorizontally) {
                    val dx = abs(ev.x - downX)
                    val dy = abs(ev.y - downY)
                    if (dx > touchSlop || dy > touchSlop) pendingPress = null
                    if (dy > touchSlop && dy > dx * 1.15f) {
                        ignoringUntilUp = true
                        val cancel = MotionEvent.obtain(ev)
                        cancel.action = MotionEvent.ACTION_CANCEL
                        try {
                            super.onTouchEvent(cancel)
                        } finally {
                            cancel.recycle()
                        }
                        return false
                    }
                    if (dx > touchSlop) {
                        draggingHorizontally = true
                    }
                }
                return super.onTouchEvent(ev)
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
                if (ev.actionMasked == MotionEvent.ACTION_CANCEL) {
                    pendingPress = null
                    tapCompleted = false
                } else {
                    tapCompleted = pendingPress != null
                }
                val wasIgnoring = ignoringUntilUp
                draggingHorizontally = false
                ignoringUntilUp = false
                if (wasIgnoring) return false
                return super.onTouchEvent(ev)
            }
        }
        return super.onTouchEvent(ev)
    }
}

/**
 * Per-column RenderNode-backed Views paired with a cached MonthStripView.
 * Inner columns draw flat once and stay cached; only the 1–2 columns actively crossing the
 * left/right viewport edges invalidate and fold open/shut like SelectAnimatedEmojiDialog's blinds.
 */
class ContributionGridView(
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
    private val labelDisplayHeight = dp(17f)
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
        val radius = (cell * 0.1f).coerceAtLeast(dp(1f))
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

    fun setLabelAlpha(alpha: Float) {
        monthsView.setLabelAlpha(alpha)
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
                MeasureSpec.makeMeasureSpec(ceil(maxOf(monthHeight, labelDisplayHeight).toDouble()).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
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
            monthsView.layout(0, 0, measuredWidth, monthsView.measuredHeight)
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
                    if (code < '0' || code > '5') continue
                    val level = (code - '0').coerceAtMost(pal.size - 1)
                    val y = row * step
                    cellPaint.style = Paint.Style.FILL
                    cellPaint.color = pal[level]
                    cellPaint.alpha = 255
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
                if (code < '0' || code > '5') continue
                val level = (code - '0').coerceAtMost(pal.size - 1)
                val color = pal[level]
                val baseCy = row * step + cell * 0.5f
                val cy = midY + (baseCy - midY) * rowPull
                val centerFactor = if (ROWS > 1) 1f - 2f * row / (ROWS - 1f) else 0f
                val skewY = skewDir * centerFactor * 0.22f * (1f - eased)

                cellPaint.style = Paint.Style.FILL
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

        private class MonthBoundary(val column: Int, val text: String, val width: Float)

        private var monthBoundaries: List<MonthBoundary> = emptyList()
        private var labelColor: Int = Color.GRAY
        private var labelAlpha: Float = 1f
        private var labels: List<MonthLabel> = emptyList()

        fun bind(startIso: String, cols: Int, cell: Float, gap: Float, show: Boolean, color: Int) {
            labelColor = color
            val start = try {
                if (startIso.isNotEmpty()) dateFormat.parse(startIso) else null
            } catch (_: Exception) {
                null
            }
            cacheMonthBoundaries(start, cols)
            rebuild(cols, cell, gap, show)
        }

        fun setLabelAlpha(alpha: Float) {
            val next = alpha.coerceIn(0f, 1f)
            if (labelAlpha == next) return
            labelAlpha = next
            invalidate()
        }

        fun setLabelColor(color: Int) {
            if (labelColor == color) return
            labelColor = color
            invalidate()
        }

        private fun cacheMonthBoundaries(start: Date?, cols: Int) {
            if (start == null || cols <= 0) {
                monthBoundaries = emptyList()
                return
            }
            val calendar = Calendar.getInstance()
            calendar.time = start
            calendar.set(Calendar.HOUR_OF_DAY, 12)
            calendar.set(Calendar.MINUTE, 0)
            calendar.set(Calendar.SECOND, 0)
            calendar.set(Calendar.MILLISECOND, 0)
            val boundaries = ArrayList<MonthBoundary>(14)
            var lastMonth = -1
            for (col in 0 until cols) {
                val month = calendar.get(Calendar.MONTH)
                if (month != lastMonth) {
                    val label = monthFormat.format(calendar.time)
                    boundaries.add(MonthBoundary(col, label, monthPaint.measureText(label)))
                    lastMonth = month
                }
                calendar.add(Calendar.DAY_OF_YEAR, 7)
            }
            monthBoundaries = boundaries
        }

        fun rebuild(cols: Int, cell: Float, gap: Float, show: Boolean) {
            if (!show || cols <= 0 || cell <= 0f || monthBoundaries.isEmpty()) {
                labels = emptyList()
                invalidate()
                return
            }
            val totalW = cols * cell + (cols - 1) * gap
            val step = cell + gap
            val out = ArrayList<MonthLabel>(monthBoundaries.size)
            var lastLabelRight = -Float.MAX_VALUE
            val minGap = 4f * density
            for (boundary in monthBoundaries) {
                if (boundary.column >= cols) break
                val x = boundary.column * step
                if (x >= lastLabelRight + minGap && x + boundary.width <= totalW) {
                    out.add(MonthLabel(boundary.text, x))
                    lastLabelRight = x + boundary.width
                }
            }
            labels = out
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            if (labels.isEmpty() || height <= 0 || labelAlpha <= 0f) return
            val y = height - 3f * density
            monthPaint.color = labelColor
            monthPaint.alpha = (Color.alpha(labelColor) * labelAlpha).roundToInt().coerceIn(0, 255)
            for (i in labels.indices) {
                val item = labels[i]
                canvas.drawText(item.text, item.x, y, monthPaint)
            }
            monthPaint.alpha = 255
        }
    }
}
