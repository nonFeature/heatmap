package non.feature.heatmap.profile

import android.content.Context

/**
 * Карточка GitHub: год контрибуций гридом, логин и имя в шапке, справа — подпись со счётом.
 * Вся механика строки (раскладка, скролл, тема, анимации) — в ContributionCardView.
 */
class GithubRowView(context: Context) : ContributionCardView(context) {

    override val serviceIconName: String get() = "github"
    override val cardKind: String get() = "github"

    private var caption: String = ""
    private var displayName: String = ""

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
        displayName: String = "",
    ) {
        if (host != null) this.host = host
        prepareForBind(host, cardKind)

        // "service" из prefs означает «цвет этого сервиса»; GitHub — зелёный.
        val spec = if (paletteSpec == "service") "service:gh" else paletteSpec
        val modeChanged = this.cardViewMode != view
        val dataChanged = this.levels != levels || this.cols != cols || this.start != start || this.paletteSpec != spec

        this.login = login
        this.displayName = singleLineName(displayName)
        this.levels = levels
        this.cols = cols
        this.caption = caption
        this.paletteSpec = spec
        this.start = start
        this.cardViewMode = view
        this.cardNeedsDivider = needsDivider

        titleFace = ProfileCardsHook.boldTypeface()
        pendingColorRefresh = false
        val paletteUpdated = updateThemeColors()
        val animatedSwitch = updateHeightAnimationState(modeChanged)

        scroll.visibility = if (hasContent()) VISIBLE else GONE
        if (dataChanged || paletteUpdated) {
            strip.bind(levels ?: "", cols, palette, start, secondaryOrGray())
        }
        if (animatedSwitch) requestLayout()

        requestLayout()
        invalidate()
    }

    override fun hasContent(): Boolean = !levels.isNullOrEmpty() && cols > 0

    override fun gridVisible(): Boolean = hasContent()

    override fun titleText(): String? = login?.takeIf { it.isNotEmpty() }

    override fun secondaryTitleText(): String = displayName

    override fun rightHeaderText(): String = caption

    override fun measureContentHeight(width: Int): Int =
        (padTop + headerHeight + headerGap + gridHeight() + padBottom).toInt()

    override fun onCardClick() {
        val handle = login
        if (!handle.isNullOrEmpty()) {
            val target = ProfileCardsHook.activityContextOf(host) ?: context
            ProfileCardsHook.openGithub(target, handle)
        }
    }
}
