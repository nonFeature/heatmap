package non.feature.heatmap.core

object PluginBridge {
    private const val ACTIVE_UNLOAD_PROP = "non.feature.heatmap.unload"

    @Volatile private var core: PluginSession? = null

    @JvmStatic
    @Synchronized
    fun load(cl: ClassLoader) {
        try {
            (System.getProperties().remove(ACTIVE_UNLOAD_PROP) as? Runnable)?.run()
        } catch (_: Throwable) {}
        try {
            core?.unload()
        } catch (_: Throwable) {}
        core = null
        val newCore = PluginSession()
        try {
            newCore.load(cl)
            core = newCore
            System.getProperties()[ACTIVE_UNLOAD_PROP] = Runnable { unload() }
        } catch (t: Throwable) {
            try {
                newCore.unload()
            } catch (_: Throwable) {}
            core = null
            throw t
        }
    }

    @JvmStatic
    @Synchronized
    fun unload() {
        System.getProperties().remove(ACTIVE_UNLOAD_PROP)
        val current = core ?: return
        try {
            current.unload()
        } finally {
            core = null
        }
    }

    /** Everything travels as a string: the SDK's find_class() adapts numeric wrappers, so a
     *  reflective Integer parameter can arrive boxed as Long. */
    @JvmStatic
    fun setHeatmap(
        dialogId: String,
        login: String,
        cols: String,
        levels: String,
        total: String,
        palette: String,
        caption: String,
        start: String,
        view: String,
        displayName: String,
    ) {
        core?.setHeatmap(dialogId, login, cols, levels, total, palette, caption, start, view, displayName)
    }

    @JvmStatic
    fun clearHeatmap(dialogId: String) {
        core?.clearHeatmap(dialogId)
    }

    @JvmStatic
    fun setViewMode(ghView: String, wkView: String) {
        core?.setViewMode(ghView, wkView)
    }

    @JvmStatic
    fun setWakatime(
        dialogId: String,
        login: String,
        totalText: String,
        dailyText: String,
        langs: String,
        cols: String,
        levels: String,
        start: String,
        palette: String,
        view: String,
        wakaId: String,
        displayName: String,
    ) {
        core?.setWakatime(dialogId, login, totalText, dailyText, langs, cols, levels, start, palette, view, wakaId, displayName)
    }

    @JvmStatic
    fun clearWakatime(dialogId: String) {
        core?.clearWakatime(dialogId)
    }

    @JvmStatic
    fun setCardOrder(order: String) {
        core?.setCardOrder(order)
    }

    @JvmStatic
    fun setProfilePrefs(
        dialogId: String,
        cardOrder: String,
        wakaDisplay: String,
        ghView: String,
        wkView: String,
        ghPalette: String,
        wkPalette: String,
    ) {
        core?.setProfilePrefs(dialogId, cardOrder, wakaDisplay, ghView, wkView, ghPalette, wkPalette)
    }

    @JvmStatic
    fun clearProfilePrefs(dialogId: String) {
        core?.clearProfilePrefs(dialogId)
    }

    /** Обратный канал: Python передаёт java.lang.Runnable, который ProfileCardsHook дёргает по зажатию. */
    @JvmStatic
    fun setEditListener(listener: Runnable?) {
        core?.setEditListener(listener)
    }

    /** Иконка сервиса из res/svg, отрендеренная elyx в Bitmap на стороне Python. */
    @JvmStatic
    fun setServiceIcon(name: String, icon: android.graphics.Bitmap?) {
        core?.setServiceIcon(name, icon)
    }

    /** View зажатой карточки для нативного попапа; null, если его уже выкинул GC. */
    @JvmStatic
    fun getEditAnchor(): android.view.View? = core?.getEditAnchor()

    @JvmStatic
    fun getEditTarget(): String = core?.getEditTarget() ?: ""

}
