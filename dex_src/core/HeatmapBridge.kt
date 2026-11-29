package non.feature.ghheatmap.core

object HeatmapBridge {
    private const val ACTIVE_UNLOAD_PROP = "non.feature.ghheatmap.unload"

    @Volatile private var core: HeatmapCore? = null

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
        val newCore = HeatmapCore()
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
    ) {
        core?.setHeatmap(dialogId, login, cols, levels, total, palette, caption, start, view)
    }

    @JvmStatic
    fun clearHeatmap(dialogId: String) {
        core?.clearHeatmap(dialogId)
    }

    @JvmStatic
    fun setViewMode(view: String) {
        core?.setViewMode(view)
    }

    @JvmStatic
    fun setWakatime(
        dialogId: String,
        login: String,
        totalText: String,
        dailyText: String,
        langs: String,
    ) {
        core?.setWakatime(dialogId, login, totalText, dailyText, langs)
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
    fun setAppearance(shape: String, labels: String) {
        core?.setAppearance(shape, labels)
    }

    /** Обратный канал: Python передаёт java.lang.Runnable, который HeatmapHook дёргает по зажатию. */
    @JvmStatic
    fun setEditListener(listener: Runnable?) {
        core?.setEditListener(listener)
    }

}
