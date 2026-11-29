package non.feature.ghheatmap.heatmap

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.graphics.drawable.RippleDrawable
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View
import kotlin.math.roundToInt

/**
 * Карточка WakaTime под хитмап-карточкой GitHub. Вся логика отображения (формат строк,
 * проценты, названия языков) живёт в Python и приходит сюда готовыми строками; Kotlin
 * только рисует — та же философия моста «everything travels as a string».
 *
 * Строки приходят из Python:
 *  - totalText  — «1 234 ч за последний год»;
 *  - dailyText  — «в среднем 3.5 ч в день»;
 *  - langs      — «Kotlin 42%|#438a63;Python 31%|#3572A5;…» (до 4 записей).
 *
 * Редакт карточек — только по зажатию (performLongClick → HeatmapHook.requestEdit()),
 * тап открывает профиль wakatime.com/@login.
 */
class WakatimeRowView(context: Context) : View(context) {

    private val density = context.resources.displayMetrics.density
    private fun dp(v: Float) = v * density

    private val titlePaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(14f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val totalPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(13f)
        typeface = Typeface.DEFAULT_BOLD
    }
    private val bodyPaint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = dp(13f)
    }
    private val dotPaint = Paint(Paint.ANTI_ALIAS_FLAG)
    private val dotRect = RectF()

    private var host: Any? = null
    private var login: String? = null
    private var totalText: String = ""
    private var dailyText: String = ""
    private var langs: List<LangChip> = emptyList()

    private var titleColor = 0
    private var totalColor = 0
    private var bodyColor = 0
    private var dividerColor = 0

    private var totalLayout: StaticLayout? = null
    private var dailyLayout: StaticLayout? = null
    private var contentHeight = 0

    // Telegram-паддинги профиля: карточка визуально продолжает хитмап.
    private val padH = dp(16f)
    private val padV = dp(10f)
    private val headerGap = dp(3f)
    private val lineGap = dp(2f)
    private val langRowHeight = dp(18f)
    private val dotSize = dp(9f)
    private val chipGap = dp(12f)

    private class LangChip(val name: String, val percent: Int, val color: Int)

    init {
        // Хаптик-стиль отклика как у обычных ячеек профиля: рябь на всю карточку.
        background = RippleDrawable(
            android.content.res.ColorStateList.valueOf(0x33888888.toInt()),
            null,
            null,
        )
        isClickable = true
        isLongClickable = true
        updateThemeColors()
    }

    fun bind(host: Any?, login: String?, totalText: String, dailyText: String, langs: String) {
        this.host = host
        this.login = login?.takeIf { it.isNotEmpty() }
        this.totalText = totalText
        this.dailyText = dailyText
        this.langs = parseLangs(langs)
        updateThemeColors()
        rebuildLayouts()
        requestLayout()
        invalidate()
    }

    fun updateThemeColors() {
        titleColor = HeatmapHook.themeColor("key_windowBackgroundWhiteGrayText")
        totalColor = HeatmapHook.themeColor("key_windowBackgroundWhiteBlackText")
        bodyColor = HeatmapHook.themeColor("key_windowBackgroundWhiteGrayText")
        dividerColor = HeatmapHook.themeColor("key_divider")
        if (titleColor == 0) titleColor = Color.GRAY
        if (totalColor == 0) totalColor = Color.BLACK
        if (bodyColor == 0) bodyColor = Color.GRAY
        if (dividerColor == 0) dividerColor = 0x1E000000
        titlePaint.color = titleColor
        totalPaint.color = totalColor
        bodyPaint.color = bodyColor
        invalidate()
    }

    fun releaseResources() {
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

    private fun rebuildLayouts() {
        val width = (width - padH * 2).toInt().coerceAtLeast(1)
        totalLayout = if (totalText.isNotEmpty()) {
            StaticLayout.Builder.obtain(totalText, 0, totalText.length, totalPaint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .build()
        } else null
        dailyLayout = if (dailyText.isNotEmpty()) {
            StaticLayout.Builder.obtain(dailyText, 0, dailyText.length, bodyPaint, width)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL)
                .setLineSpacing(0f, 1f)
                .build()
        } else null
        contentHeight = (
            padV * 2 +
                titlePaint.fontSpacing.roundToInt() + headerGap +
                (totalLayout?.height ?: 0) + lineGap +
                (dailyLayout?.height ?: 0) +
                if (langs.isEmpty()) 0f else langs.size * langRowHeight + lineGap
            ).roundToInt()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val width = MeasureSpec.getSize(widthMeasureSpec)
        setMeasuredDimension(width, contentHeight.coerceAtLeast(1))
        rebuildLayouts()
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        rebuildLayouts()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        var y = padV
        // Заголовок: «WakaTime» слева, ссылка-логин справа.
        canvas.drawText("WakaTime", padH, y + titlePaint.fontSpacing * 0.8f, titlePaint)
        login?.let {
            val savedAlign = titlePaint.textAlign
            titlePaint.textAlign = Paint.Align.RIGHT
            canvas.drawText("@$it", width - padH, y + titlePaint.fontSpacing * 0.8f, titlePaint)
            titlePaint.textAlign = savedAlign
        }
        y += titlePaint.fontSpacing.roundToInt() + headerGap

        totalLayout?.let {
            canvas.save()
            canvas.translate(padH, y)
            it.draw(canvas)
            canvas.restore()
            y += it.height + lineGap
        }
        dailyLayout?.let {
            canvas.save()
            canvas.translate(padH, y)
            it.draw(canvas)
            canvas.restore()
            y += it.height + lineGap
        }
        // Полоска-разделитель перед языками, как между блоками профиля.
        if (langs.isNotEmpty()) {
            dotPaint.color = dividerColor
            dotPaint.strokeWidth = dp(1f)
            canvas.drawLine(padH, y, width - padH, y, dotPaint)
            y += lineGap
        }
        for (lang in langs) {
            val cy = y + langRowHeight * 0.5f
            dotRect.set(padH, cy - dotSize / 2f, padH + dotSize, cy + dotSize / 2f)
            dotPaint.color = lang.color
            canvas.drawRoundRect(dotRect, dotSize * 0.25f, dotSize * 0.25f, dotPaint)
            val textY = y + langRowHeight * 0.5f + bodyPaint.fontSpacing * 0.35f
            // Название языка — слева у точки, доля — справа у края карточки.
            val savedAlign = bodyPaint.textAlign
            bodyPaint.textAlign = Paint.Align.LEFT
            canvas.drawText(lang.name, padH + dotSize + dp(8f), textY, bodyPaint)
            bodyPaint.textAlign = Paint.Align.RIGHT
            bodyPaint.typeface = Typeface.DEFAULT_BOLD
            canvas.drawText("${lang.percent}%", width - padH, textY, bodyPaint)
            bodyPaint.typeface = Typeface.DEFAULT
            bodyPaint.textAlign = savedAlign
            y += langRowHeight
        }
    }

    override fun performClick(): Boolean {
        super.performClick()
        val handle = login ?: return true
        val target = HeatmapHook.activityContextOf(host) ?: context
        HeatmapHook.openUrl(target, "https://wakatime.com/@$handle")
        return true
    }

    override fun performLongClick(): Boolean {
        super.performLongClick()
        // Редакт — только по зажатию; тап остаётся штатным действием (профиль WakaTime).
        HeatmapHook.requestEdit()
        return true
    }
}
