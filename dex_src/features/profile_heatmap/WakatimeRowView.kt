package non.feature.heatmap.profile

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.text.Layout as TextLayout
import android.text.StaticLayout
import android.text.TextPaint
import kotlin.math.roundToInt

/**
 * Карточка WakaTime в профиле. Поддерживает три режима отображения:
 *  - "both": календарная хитмапа (из /insights/days/public) + сводка и топ-языки;
 *  - "heatmap": только календарная хитмапа (с фолбэком на статистику, если дни закрыты);
 *  - "stats": только текстовая статистика и языки.
 */
class WakatimeRowView(context: Context) : ContributionCardView(context) {

    override val serviceIconName: String get() = "wakatime"
    override val cardKind: String get() = "wakatime"

    private val footerGap = dp(8f)
    private val lineGap = dp(2f)
    private val langRowHeight = dp(18f)
    private val dotSize = dp(9f)

    private val totalPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = captionSize
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = captionSize
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotRect = RectF()

    private var wakaId: String = ""
    private var displayName: String = ""
    private var totalText: String = ""
    private var dailyText: String = ""
    private var langs: List<LangChip> = emptyList()
    private var displayMode: String = "both"
    private var dividerColor = 0

    private var totalLayout: StaticLayout? = null
    private var dailyLayout: StaticLayout? = null
    private var contentHeight = 0

    private class LangChip(val name: String, val percent: Int, val color: Int)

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
        displayName: String = "",
    ) {
        if (host != null) this.host = host
        prepareForBind(host, cardKind)

        // "service" из prefs означает «цвет этого сервиса»; WakaTime — синий.
        val spec = if (paletteSpec == "service") "service:wk" else paletteSpec
        val normalizedDisplay = normalizeDisplayMode(display)
        val modeChanged = this.cardViewMode != view || this.displayMode != normalizedDisplay
        val dataChanged = this.levels != levels || this.cols != cols || this.start != start || this.paletteSpec != spec

        this.login = login?.takeIf { it.isNotEmpty() }
        this.displayName = singleLineName(displayName)
        this.wakaId = wakaId
        this.totalText = totalText
        this.dailyText = dailyText
        this.langs = parseLangs(langs)
        this.cols = cols
        this.levels = levels
        this.start = start
        this.paletteSpec = spec
        this.cardViewMode = view
        this.displayMode = normalizedDisplay
        this.cardNeedsDivider = needsDivider

        titleFace = ProfileCardsHook.boldTypeface()
        pendingColorRefresh = false
        val paletteUpdated = updateThemeColors()
        updateHeightAnimationState(modeChanged)

        val showGrid = shouldShowGrid()
        scroll.visibility = if (showGrid) VISIBLE else GONE
        if (showGrid && (dataChanged || paletteUpdated)) {
            strip.bind(levels, cols, palette, start, secondaryOrGray())
        }
        if (modeChanged && showGrid) requestLayout()

        rebuildLayouts(width)
        requestLayout()
        invalidate()
    }

    private fun shouldShowGrid(): Boolean = displayMode != "stats" && cols > 0 && !levels.isNullOrEmpty()

    private fun shouldShowFooter(): Boolean = displayMode != "heatmap" || !shouldShowGrid()

    private fun footerHasContent(): Boolean =
        totalText.isNotEmpty() || dailyText.isNotEmpty() || langs.isNotEmpty()

    override fun hasContent(): Boolean = shouldShowGrid() || (shouldShowFooter() && footerHasContent())

    override fun gridVisible(): Boolean = shouldShowGrid()

    override fun titleText(): String =
        login?.takeIf { it.isNotEmpty() } ?: displayName.takeIf { it.isNotEmpty() } ?: "WakaTime"

    override fun secondaryTitleText(): String = displayName

    override fun rightHeaderText(): String = if (shouldShowGrid()) totalText else ""

    fun setDisplayMode(display: String) {
        val normalized = normalizeDisplayMode(display)
        if (this.displayMode == normalized) return
        this.displayMode = normalized
        animateNextResize()
        val showGrid = shouldShowGrid()
        scroll.visibility = if (showGrid) VISIBLE else GONE
        if (showGrid) {
            resetScrollForViewModeChange()
            strip.bind(levels ?: "", cols, palette, start, secondaryOrGray())
            requestLayout()
        }
        rebuildLayouts(width)
        requestLayout()
        invalidate()
    }

    override fun measureContentHeight(width: Int): Int {
        rebuildLayouts(width)
        return contentHeight
    }

    override fun titleFallbackColor(): Int = Color.BLACK

    override fun onThemePaintsUpdated() {
        totalPaint.color = if (titleColor != 0) titleColor else Color.BLACK
        bodyPaint.color = secondaryOrGray()
        dividerColor = ProfileCardsHook.themeColor("key_divider", host)
    }

    override fun releaseResources() {
        super.releaseResources()
        totalLayout = null
        dailyLayout = null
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

    private fun rebuildLayouts(viewWidth: Int) {
        val contentW = (viewWidth - padX * 2).toInt().coerceAtLeast(1)
        val showGrid = shouldShowGrid()
        val showFooter = shouldShowFooter()
        if (!hasContent()) {
            totalLayout = null
            dailyLayout = null
            contentHeight = 0
            return
        }

        totalLayout = if (!showGrid && showFooter && totalText.isNotEmpty()) {
            StaticLayout.Builder.obtain(totalText, 0, totalText.length, totalPaint, contentW)
                .setAlignment(TextLayout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .build()
        } else null

        dailyLayout = if (showFooter && dailyText.isNotEmpty()) {
            StaticLayout.Builder.obtain(dailyText, 0, dailyText.length, bodyPaint, contentW)
                .setAlignment(TextLayout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .build()
        } else null

        var h = padTop + headerHeight
        if (showGrid) {
            h += headerGap + gridHeight()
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

    override fun drawFooter(canvas: Canvas) {
        if (!shouldShowFooter()) return
        var y = padTop + headerHeight + headerGap
        if (shouldShowGrid()) {
            y += gridHeight() + footerGap
        }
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
            dotPaint.color = if (dividerColor != 0) dividerColor else 0x1E000000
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

    override fun onCardClick() {
        // Профиль открывается и по UUID: wakatime.com/@<uuid> редиректит на @ник.
        val raw = login?.takeIf { it.isNotEmpty() }
        val handle = when {
            raw != null && raw.startsWith("@") && raw.length > 1 -> raw.substring(1)
            else -> wakaId.takeIf { it.isNotEmpty() } ?: return
        }
        val target = ProfileCardsHook.activityContextOf(host) ?: context
        ProfileCardsHook.openUrl(target, "https://wakatime.com/@$handle")
    }

    companion object {
        fun normalizeDisplayMode(raw: String?): String {
            val mode = raw?.trim()?.lowercase() ?: "both"
            return if (mode == "heatmap" || mode == "stats") mode else "both"
        }
    }
}
