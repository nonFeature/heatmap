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

    fun setViewMode(view: String) {
        HeatmapHook.setViewMode(view)
    }

    fun setWakatime(
        dialogId: String,
        login: String,
        totalText: String,
        dailyText: String,
        langs: String,
    ) {
        HeatmapHook.setWakatime(dialogId, login, totalText, dailyText, langs)
    }

    fun clearWakatime(dialogId: String) {
        HeatmapHook.clearWakatime(dialogId)
    }

    fun setCardOrder(order: String) {
        HeatmapHook.setCardOrder(order)
    }

    fun setAppearance(shape: String, labels: String) {
        HeatmapHook.setAppearance(shape, labels)
    }

    fun setEditListener(listener: Runnable?) {
        HeatmapHook.setEditListener(listener)
    }

}
