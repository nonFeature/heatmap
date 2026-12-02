package non.feature.ghheatmap.heatmap

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.PorterDuff
import android.graphics.PorterDuffColorFilter
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.text.TextUtils
import android.view.MotionEvent
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.FrameLayout
import java.text.DateFormatSymbols
import java.util.Locale
import kotlin.math.ceil
import kotlin.math.roundToInt

private const val WAKA_ROWS = 7

/**
 * Карточка WakaTime в профиле. Поддерживает три режима отображения:
 *  - "both": календарная хитмапа (из /insights/days/public) + сводка и топ-языки;
 *  - "heatmap": только календарная хитмапа (с фолбэком на статистику, если дни закрыты);
 *  - "stats": только текстовая статистика и языки.
 */
class WakatimeRowView(context: Context) : FrameLayout(context) {

    private enum class GridLayout { COMPACT, LARGE, FULL }

    private val density = context.resources.displayMetrics.density
    private val fontScale = context.resources.displayMetrics.scaledDensity
    private fun dp(v: Float) = v * density

    private val padX = dp(18f)
    private val padTop = dp(11.6f)
    private val padBottom = dp(12f)
    private val headerGap = dp(6f)
    private val footerGap = dp(8f)
    private val lineGap = dp(2f)
    private val langRowHeight = dp(18f)
    private val dotSize = dp(9f)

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
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val iconRect = RectF()
    private val captionPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val totalPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * fontScale
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 13f * fontScale
    }
    private val labelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = labelSize
        textAlign = Paint.Align.LEFT
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotRect = RectF()
    private val bottomDividerPaint = Paint()
    private val weekdayNames = DateFormatSymbols(Locale.getDefault()).shortWeekdays
    private val weekdayWidth = computeWeekdayWidth()

    private val strip: HeatmapStripView
    private val scroll: HeatmapScrollContainer

    private var host: Any? = null
    private var login: String? = null
    private var wakaId: String = ""
    private var totalText: String = ""
    private var dailyText: String = ""
    private var langs: List<LangChip> = emptyList()
    private var levels: String = ""
    private var cols: Int = 0
    private var start: String = ""
    private var paletteSpec: String = ""
    private var palette: IntArray = HeatmapRowView.DEFAULT_DARK
    private var viewMode: String = "auto"
    private var displayMode: String = "both"

    private var gridLayout = GridLayout.LARGE
    private var layoutCell = largeCell
    private var layoutGap = largeGap
    private var layoutMonth = largeMonth
    private var layoutLabels = true
    private var layoutGutter = weekdayWidth
    private var pendingScrollEnd = false

    private var cardBgColor = 0
    private var titleColor = 0
    private var totalColor = 0
    private var bodyColor = 0
    private var dividerColor = 0
    private var needsDivider = false
    private var showLineDivider = false
    private var bottomDividerColor = 0
    private var titleFace: Typeface? = null
    private var pendingColorRefresh = false
    private var paletteAnimator: ValueAnimator? = null
    private var paletteReady = false

    private var totalLayout: StaticLayout? = null
    private var dailyLayout: StaticLayout? = null
    private var contentHeight = 0

    private class LangChip(val name: String, val percent: Int, val color: Int)

    init {
        setWillNotDraw(false)
        strip = HeatmapStripView(context, labelSize)
        scroll = HeatmapScrollContainer(context, strip)
        addView(scroll)
        strip.setMetrics(largeCell, largeGap, largeMonth, true)
        updateThemeColors()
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
        totalText: String,
        dailyText: String,
        langs: String,
        cols: Int = 0,
        levels: String = "",
        start: String = "",
        paletteSpec: String = "",
        view: String = "auto",
        display: String = "both",
        wakaId: String = "",
        needsDivider: Boolean = false,
    ) {
        if (host != null) this.host = host

        // "service" из prefs означает «цвет этого сервиса»; WakaTime — синий.
        val spec = if (paletteSpec == "service") "service:wk" else paletteSpec
        val normalizedDisplay = normalizeDisplayMode(display)
        val modeChanged = this.viewMode != view || this.displayMode != normalizedDisplay
        val firstGrid = this.levels.isEmpty() && levels.isNotEmpty()
        val shapeChanged = this.cols != 0 && (this.cols != cols || this.start != start)
        val dataChanged = this.levels != levels || this.cols != cols || this.start != start || this.paletteSpec != spec
        if (firstGrid || shapeChanged || modeChanged) pendingScrollEnd = true

        this.login = login?.takeIf { it.isNotEmpty() }
        this.wakaId = wakaId
        this.totalText = totalText
        this.dailyText = dailyText
        this.langs = parseLangs(langs)
        this.cols = cols
        this.levels = levels
        this.start = start
        this.paletteSpec = spec
        this.viewMode = view
        this.displayMode = normalizedDisplay
        this.needsDivider = needsDivider

        titleFace = HeatmapHook.boldTypeface()
        pendingColorRefresh = false
        val paletteUpdated = updateThemeColors()
        paletteReady = true
        strip.setZeroStyle(
            !HeatmapHook.isDebugProfileColors(host) &&
                spec.equals("music", ignoreCase = true) &&
                HeatmapHook.musicCoverPalette(host) != null
        )

        val showGrid = shouldShowGrid()
        scroll.visibility = if (showGrid) VISIBLE else GONE
        if (showGrid && (dataChanged || paletteUpdated)) {
            strip.bind(levels, cols, palette, start, if (bodyColor != 0) bodyColor else Color.GRAY)
        }
        if (modeChanged && showGrid) pulseGrid()

        rebuildLayouts(width)
        requestLayout()
        invalidate()
    }

    private fun pulseGrid() {
        if (!strip.isAttachedToWindow) return
        strip.animate().cancel()
        strip.alpha = 0.55f
        strip.animate().alpha(1f).setDuration(180L).setInterpolator(DecelerateInterpolator()).start()
    }

    private fun shouldShowGrid(): Boolean = displayMode != "stats" && cols > 0 && levels.isNotEmpty()

    private fun shouldShowFooter(): Boolean = displayMode != "heatmap" || !shouldShowGrid()

    fun setViewMode(view: String) {
        val normalized = HeatmapRowView.normalizeViewMode(view)
        if (this.viewMode == normalized) return
        this.viewMode = normalized
        pendingScrollEnd = true
        if (shouldShowGrid()) pulseGrid()
        requestLayout()
        invalidate()
    }

    fun setDisplayMode(display: String) {
        val normalized = normalizeDisplayMode(display)
        if (this.displayMode == normalized) return
        this.displayMode = normalized
        val showGrid = shouldShowGrid()
        scroll.visibility = if (showGrid) VISIBLE else GONE
        if (showGrid) {
            pendingScrollEnd = true
            strip.bind(levels, cols, palette, start, if (bodyColor != 0) bodyColor else Color.GRAY)
            pulseGrid()
        }
        rebuildLayouts(width)
        requestLayout()
        invalidate()
    }

    fun setNeedsDivider(needs: Boolean) {
        if (this.needsDivider == needs) return
        this.needsDivider = needs
        invalidate()
    }

    fun refreshThemeColors() {
        if (!isAttachedToWindow) {
            pendingColorRefresh = true
            return
        }
        pendingColorRefresh = false
        val changed = updateThemeColors()
        if (!changed) return
        if (shouldShowGrid()) {
            strip.setPaletteAndLabelColor(palette, if (bodyColor != 0) bodyColor else Color.GRAY)
        }
        invalidate()
    }

    private fun updateThemeColors(): Boolean {
        val prevBg = cardBgColor
        val prevTitle = titleColor
        val prevTotal = totalColor
        val prevBody = bodyColor
        val prevShowLine = showLineDivider
        val prevBottomDivider = bottomDividerColor
        val prevPalette = palette

        cardBgColor = HeatmapHook.themeColor("key_windowBackgroundWhite", host)
        titleColor = HeatmapHook.primaryTextColor(host)
        totalColor = HeatmapHook.primaryTextColor(host)
        bodyColor = HeatmapHook.secondaryTextColor(host)
        dividerColor = HeatmapHook.themeColor("key_divider", host)
        showLineDivider = HeatmapHook.isLineDividerStyle()
        bottomDividerColor = if (showLineDivider) HeatmapHook.dividerLineColor(host) else 0
        if (totalColor == 0) totalColor = Color.BLACK
        if (titleColor == 0) titleColor = totalColor
        if (bodyColor == 0) bodyColor = Color.GRAY
        if (dividerColor == 0) dividerColor = 0x1E000000

        titlePaint.color = titleColor
        totalPaint.color = totalColor
        bodyPaint.color = bodyColor
        scroll.setMonthFadeColor(cardBgColor)

        val resolved = HeatmapRowView.resolveThemePalette(host, paletteSpec)
        val animatePalette = paletteReady && isAttachedToWindow && palette.isNotEmpty() && !palette.contentEquals(resolved)
        if (animatePalette) {
            animatePaletteTo(resolved)
        } else {
            paletteAnimator?.cancel()
            paletteAnimator = null
            palette = resolved
        }

        return prevBg != cardBgColor ||
            prevTitle != titleColor ||
            prevTotal != totalColor ||
            prevBody != bodyColor ||
            prevShowLine != showLineDivider ||
            prevBottomDivider != bottomDividerColor ||
            !prevPalette.contentEquals(resolved)
    }

    /** Плавно перекрашивает клетки между старой и новой палитрой. */
    private fun animatePaletteTo(target: IntArray) {
        paletteAnimator?.cancel()
        val from = palette.copyOf()
        val value = ValueAnimator.ofFloat(0f, 1f)
        value.duration = 220L
        value.interpolator = DecelerateInterpolator()
        value.addUpdateListener { anim ->
            palette = HeatmapRowView.blendPalettes(from, target, anim.animatedValue as Float)
            strip.setPaletteAndLabelColor(palette, if (bodyColor != 0) bodyColor else Color.GRAY)
            invalidate()
        }
        value.addListener(object : AnimatorListenerAdapter() {
            override fun onAnimationEnd(animation: Animator) {
                palette = target.copyOf()
                strip.setPaletteAndLabelColor(palette, if (bodyColor != 0) bodyColor else Color.GRAY)
                if (paletteAnimator === value) paletteAnimator = null
                invalidate()
            }
        })
        paletteAnimator = value
        value.start()
    }

    fun releaseResources() {
        paletteAnimator?.cancel()
        paletteAnimator = null
        scroll.cancelPendingScroll()
        totalLayout = null
        dailyLayout = null
        host = null
    }

    override fun dispatchSetPressed(pressed: Boolean) {}

    override fun onTouchEvent(event: MotionEvent): Boolean {
        if (event.actionMasked == MotionEvent.ACTION_DOWN && event.eventTime == 0L && event.downTime == 0L) {
            val inScroll = scroll.visibility == VISIBLE &&
                event.x >= scroll.left && event.x <= scroll.right &&
                event.y >= scroll.top && event.y <= scroll.bottom
            return inScroll && scroll.canScroll() && scroll.isActivelyFlinging()
        }
        return false
    }

    /** «Kotlin 42%|#438a63;Python 31%|#3572A5» → чипы. Битые записи молча пропускаем. */
    private fun parseLangs(spec: String): List<LangChip> {
        if (spec.isBlank()) return emptyList()
        val out = ArrayList<LangChip>(4)
        for (raw in spec.split(';')) {
            val parts = raw.split('|')
            if (parts.size != 2) continue
            val label = parts[0].trim()
            val pct = label.substringAfterLast(' ').toIntOrNull() ?: continue
            val name = label.substringBeforeLast(' ').trim()
            if (name.isEmpty()) continue
            val color = try {
                Color.parseColor(parts[1].trim())
            } catch (_: IllegalArgumentException) {
                Color.GRAY
            }
            out.add(LangChip(name, pct, color))
            if (out.size >= 4) break
        }
        return out
    }

    private fun resolveGridLayout(width: Int) {
        val mode = when (viewMode) {
            "compact" -> GridLayout.COMPACT
            "large" -> GridLayout.LARGE
            "full" -> GridLayout.FULL
            else -> {
                val available = width - padX * 2 - weekdayWidth
                val perColumn = available / cols.coerceAtLeast(1)
                if (perColumn >= fullMinCell + largeGap) GridLayout.FULL else GridLayout.LARGE
            }
        }
        val gap: Float
        val cell: Float
        val month: Float
        val labels: Boolean
        when (mode) {
            GridLayout.COMPACT -> {
                gap = compactGap
                val available = width - padX * 2
                cell = ((available - (cols - 1) * gap) / cols).coerceIn(compactMinCell, compactMaxCell)
                month = 0f
                labels = false
            }
            GridLayout.LARGE -> {
                gap = largeGap
                cell = largeCell
                month = largeMonth
                labels = true
            }
            GridLayout.FULL -> {
                gap = largeGap
                val available = width - padX * 2 - weekdayWidth
                cell = ((available - (cols - 1) * gap) / cols).coerceIn(fullMinCell, largeCell)
                month = largeMonth
                labels = true
            }
        }
        val gutter = if (labels) weekdayWidth else 0f
        if (mode != gridLayout || cell != layoutCell || gap != layoutGap || month != layoutMonth || labels != layoutLabels) {
            gridLayout = mode
            layoutCell = cell
            layoutGap = gap
            layoutMonth = month
            layoutLabels = labels
            layoutGutter = gutter
            strip.setMetrics(cell, gap, month, month > 0f)
            pendingScrollEnd = true
        }
    }

    private fun rebuildLayouts(viewWidth: Int) {
        val contentW = (viewWidth - padX * 2).toInt().coerceAtLeast(1)
        val showGrid = shouldShowGrid()
        val showFooter = shouldShowFooter()

        totalLayout = if (!showGrid && showFooter && totalText.isNotEmpty()) {
            StaticLayout.Builder.obtain(totalText, 0, totalText.length, totalPaint, contentW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .build()
        } else null

        dailyLayout = if (showFooter && dailyText.isNotEmpty()) {
            StaticLayout.Builder.obtain(dailyText, 0, dailyText.length, bodyPaint, contentW)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .build()
        } else null

        val gridHeight = if (showGrid) {
            layoutMonth + WAKA_ROWS * layoutCell + (WAKA_ROWS - 1) * layoutGap
        } else 0f

        var h = padTop + headerHeight
        if (showGrid) {
            h += headerGap + gridHeight
        }
        if (showFooter) {
            h += if (showGrid) footerGap else headerGap
            totalLayout?.let { h += it.height + lineGap }
            dailyLayout?.let { h += it.height + lineGap }
            if (langs.isNotEmpty()) {
                h += lineGap + langs.size * langRowHeight
            }
        }
        h += padBottom
        contentHeight = h.roundToInt().coerceAtLeast(1)
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        if (shouldShowGrid()) {
            resolveGridLayout(width)
            val gridHeight = layoutMonth + WAKA_ROWS * layoutCell + (WAKA_ROWS - 1) * layoutGap
            val viewport = (width - padX * 2 - layoutGutter).coerceAtLeast(1f)
            scroll.measure(
                MeasureSpec.makeMeasureSpec(viewport.toInt(), MeasureSpec.EXACTLY),
                MeasureSpec.makeMeasureSpec(ceil(gridHeight.toDouble()).toInt().coerceAtLeast(1), MeasureSpec.EXACTLY),
            )
        }
        rebuildLayouts(width)
        setMeasuredDimension(width, contentHeight)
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

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        if (pendingColorRefresh) {
            refreshThemeColors()
        }
    }

    override fun onDetachedFromWindow() {
        super.onDetachedFromWindow()
        scroll.cancelPendingScroll()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val showGrid = shouldShowGrid()
        val showFooter = shouldShowFooter()
        val baseline = padTop + headerHeight * 0.75f

        val rightHeader = if (showGrid) totalText else ""
        var reservedRight = 0f
        if (rightHeader.isNotEmpty()) {
            captionPaint.typeface = Typeface.DEFAULT
            captionPaint.textSize = captionSize
            captionPaint.color = if (bodyColor != 0) bodyColor else Color.GRAY
            captionPaint.textAlign = Paint.Align.RIGHT
            val capW = captionPaint.measureText(rightHeader)
            if (capW <= width - padX * 2) {
                canvas.drawText(rightHeader, width - padX, baseline, captionPaint)
                reservedRight = capW + dp(10f)
            }
        }

        val leftHeader = login?.takeIf { it.isNotEmpty() } ?: "WakaTime"
        titlePaint.typeface = titleFace ?: Typeface.DEFAULT_BOLD
        titlePaint.textSize = titleSize
        titlePaint.color = if (titleColor != 0) titleColor else Color.BLACK
        titlePaint.textAlign = Paint.Align.LEFT
        val iconW = drawServiceIcon(canvas, baseline, titlePaint)
        val maxTitleW = (width - padX * 2 - reservedRight - iconW).coerceAtLeast(0f)
        val clippedTitle = TextUtils.ellipsize(leftHeader, titlePaint, maxTitleW, TextUtils.TruncateAt.END)
        if (clippedTitle.isNotEmpty()) {
            canvas.drawText(clippedTitle, 0, clippedTitle.length, padX + iconW, baseline, titlePaint)
        }

        var y = padTop + headerHeight
        if (showGrid) {
            drawWeekdayLabels(canvas)
            val gridHeight = layoutMonth + WAKA_ROWS * layoutCell + (WAKA_ROWS - 1) * layoutGap
            y += headerGap + gridHeight + footerGap
        } else {
            y += headerGap
        }
        if (needsDivider && showLineDivider && bottomDividerColor != 0 && height > 0) {
            bottomDividerPaint.color = bottomDividerColor
            canvas.drawRect(padX, height - 1f, width - padX, height.toFloat(), bottomDividerPaint)
        }
        if (!showFooter) return

        totalLayout?.let {
            canvas.save()
            canvas.translate(padX, y)
            it.draw(canvas)
            canvas.restore()
            y += it.height + lineGap
        }
        dailyLayout?.let {
            canvas.save()
            canvas.translate(padX, y)
            it.draw(canvas)
            canvas.restore()
            y += it.height + lineGap
        }
        if (langs.isNotEmpty()) {
            dotPaint.color = dividerColor
            dotPaint.strokeWidth = dp(1f)
            canvas.drawLine(padX, y, width - padX, y, dotPaint)
            y += lineGap
        }
        for (lang in langs) {
            val cy = y + langRowHeight * 0.5f
            dotRect.set(padX, cy - dotSize / 2f, padX + dotSize, cy + dotSize / 2f)
            dotPaint.color = lang.color
            canvas.drawRoundRect(dotRect, dotSize * 0.25f, dotSize * 0.25f, dotPaint)
            val textY = y + langRowHeight * 0.5f + bodyPaint.fontSpacing * 0.35f
            val savedAlign = bodyPaint.textAlign
            bodyPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(lang.name, padX + dotSize + dp(8f), textY, bodyPaint)
            bodyPaint.textAlign = Paint.Align.RIGHT
            bodyPaint.typeface = Typeface.DEFAULT_BOLD
            canvas.drawText("${lang.percent}%", width - padX, textY, bodyPaint)
            bodyPaint.typeface = Typeface.DEFAULT
            bodyPaint.textAlign = savedAlign
            y += langRowHeight
        }
    }

    /** Иконка сервиса слева от заголовка, тонируется в цвет текста. Возвращает занятую ширину. */
    private fun drawServiceIcon(canvas: Canvas, baseline: Float, paint: TextPaint): Float {
        val bmp = HeatmapHook.serviceIcon("wakatime") ?: return 0f
        val size = paint.textSize * 1.05f
        val mid = baseline + (paint.ascent() + paint.descent()) / 2f
        iconRect.set(padX, mid - size / 2f, padX + size, mid + size / 2f)
        iconPaint.colorFilter = PorterDuffColorFilter(paint.color, PorterDuff.Mode.SRC_IN)
        canvas.drawBitmap(bmp, null, iconRect, iconPaint)
        return size + dp(6f)
    }

    private fun drawWeekdayLabels(canvas: Canvas) {
        if (!layoutLabels) return
        val bodyTop = padTop + headerHeight + headerGap + layoutMonth
        labelPaint.textSize = labelSize
        labelPaint.color = if (bodyColor != 0) bodyColor else Color.GRAY
        labelPaint.textAlign = Paint.Align.LEFT
        for (row in intArrayOf(1, 3, 5)) {
            val name = if (row + 1 < weekdayNames.size) weekdayNames[row + 1] else ""
            if (name.isEmpty()) continue
            val y = bodyTop + row * (layoutCell + layoutGap) + layoutCell * 0.5f + labelSize * 0.33f
            canvas.drawText(name, padX, y, labelPaint)
        }
    }

    internal fun onCardClick() {
        // Профиль открывается и по UUID: wakatime.com/@<uuid> редиректит на @ник.
        val raw = login?.takeIf { it.isNotEmpty() }
        val handle = when {
            raw != null && raw.startsWith("@") && raw.length > 1 -> raw.substring(1)
            else -> wakaId.takeIf { it.isNotEmpty() } ?: return
        }
        val target = HeatmapHook.activityContextOf(host) ?: context
        HeatmapHook.openUrl(target, "https://wakatime.com/@$handle")
    }

    internal fun onCardLongClick(): Boolean {
        scroll.cancelTouch()
        HeatmapHook.requestEdit(this, host, "wakatime")
        return true
    }

    companion object {
        fun normalizeDisplayMode(raw: String?): String {
            val mode = raw?.trim()?.lowercase() ?: "both"
            return if (mode == "heatmap" || mode == "stats") mode else "both"
        }
    }
}
