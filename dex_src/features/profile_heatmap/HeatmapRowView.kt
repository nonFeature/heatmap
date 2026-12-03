package non.feature.ghheatmap.heatmap

import android.content.Context

/**
 * Карточка GitHub: год контрибуций гридом, заголовок @login, справа — подпись со счётом.
 * Вся механика строки (раскладка, скролл, тема, анимации) — в HeatmapCardView.
 */
class HeatmapRowView(context: Context) : HeatmapCardView(context) {

    override val serviceIconName: String get() = "github"
    override val cardKind: String get() = "github"

    private var caption: String = ""

    fun bind(
        host: Any?,
        login: String?,
        levels: String?,
        cols: Int,
        caption: String,
        paletteSpec: String,
        start: String = "",
        view: String = "auto",
        needsDivider: Boolean = false,
    ) {
        if (host != null) this.host = host

        // "service" из prefs означает «цвет этого сервиса»; GitHub — зелёный.
        val spec = if (paletteSpec == "service") "service:gh" else paletteSpec
        val modeChanged = this.cardViewMode != view
        val firstData = this.levels.isNullOrEmpty() && !levels.isNullOrEmpty()
        val shapeChanged = this.cols != 0 && (this.cols != cols || this.start != start)
        val dataChanged = this.levels != levels || this.cols != cols || this.start != start || this.paletteSpec != spec
        if (firstData || shapeChanged || modeChanged) pendingScrollEnd = true

        this.login = login
        this.levels = levels
        this.cols = cols
        this.caption = caption
        this.paletteSpec = spec
        this.start = start
        this.cardViewMode = view
        this.cardNeedsDivider = needsDivider

        titleFace = HeatmapHook.boldTypeface()
        pendingColorRefresh = false
        val paletteUpdated = updateThemeColors()
        val animatedSwitch = updateHeightAnimationState(modeChanged)

        scroll.visibility = if (hasContent()) VISIBLE else GONE
        if (dataChanged || paletteUpdated) {
            strip.bind(levels ?: "", cols, palette, start, secondaryOrGray())
        }
        if (animatedSwitch) pulseGrid()

        requestLayout()
        invalidate()
    }

    override fun hasContent(): Boolean = !levels.isNullOrEmpty() && cols > 0

    override fun gridVisible(): Boolean = hasContent()

    override fun titleText(): String? = login?.takeIf { it.isNotEmpty() }?.let { "@$it" }

    override fun rightHeaderText(): String = caption

    override fun measureContentHeight(width: Int): Int =
        (padTop + headerHeight + headerGap + gridHeight() + padBottom).toInt()

    override fun onCardClick() {
        val handle = login
        if (!handle.isNullOrEmpty()) {
            val target = HeatmapHook.activityContextOf(host) ?: context
            HeatmapHook.openGithub(target, handle)
        }
    }
}
