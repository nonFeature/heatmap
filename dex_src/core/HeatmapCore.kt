package non.feature.ghheatmap.core

import de.robv.android.xposed.XC_MethodHook
import java.util.ArrayList
import non.feature.ghheatmap.heatmap.HeatmapDebug
import non.feature.ghheatmap.heatmap.HeatmapHook

class HeatmapCore {
    private val hooks = ArrayList<XC_MethodHook.Unhook>()

    fun load(cl: ClassLoader) {
        try {
            HeatmapHook.init(cl, hooks)
        } catch (t: Throwable) {
            HeatmapDebug.log("init FAILED: $t")
        }
    }

    fun unload() {
        try {
            HeatmapHook.unload()
        } catch (_: Throwable) {}

        synchronized(hooks) {
            for (u in hooks) {
                try {
                    u.unhook()
                } catch (_: Throwable) {}
            }
            hooks.clear()
        }

        ReflectionCache.clear()
    }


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
        HeatmapHook.setHeatmap(dialogId, login, cols, levels, total, palette, caption, start, view)
    }

    fun clearHeatmap(dialogId: String) {
        HeatmapHook.clearHeatmap(dialogId)
    }

    fun setViewMode(ghView: String, wkView: String) {
        HeatmapHook.setViewMode(ghView, wkView)
    }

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
    ) {
        HeatmapHook.setWakatime(dialogId, login, totalText, dailyText, langs, cols, levels, start, palette, view, wakaId)
    }

    fun clearWakatime(dialogId: String) {
        HeatmapHook.clearWakatime(dialogId)
    }

    fun setCardOrder(order: String) {
        HeatmapHook.setCardOrder(order)
    }

    fun setProfilePrefs(
        dialogId: String,
        cardOrder: String,
        wakaDisplay: String,
        ghView: String,
        wkView: String,
        ghPalette: String,
        wkPalette: String,
    ) {
        HeatmapHook.setProfilePrefs(dialogId, cardOrder, wakaDisplay, ghView, wkView, ghPalette, wkPalette)
    }

    fun clearProfilePrefs(dialogId: String) {
        HeatmapHook.clearProfilePrefs(dialogId)
    }

    fun setEditListener(listener: Runnable?) {
        HeatmapHook.setEditListener(listener)
    }

    fun setServiceIcon(name: String, icon: android.graphics.Bitmap?) {
        HeatmapHook.setServiceIcon(name, icon)
    }

    fun getEditAnchor(): android.view.View? = HeatmapHook.getEditAnchor()

    fun getEditTarget(): String = HeatmapHook.getEditTarget()

}
