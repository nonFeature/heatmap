package non.feature.heatmap.core

import de.robv.android.xposed.XC_MethodHook
import java.util.ArrayList
import non.feature.heatmap.profile.PluginLog
import non.feature.heatmap.profile.ProfileCardsHook

class PluginSession {
    private val hooks = ArrayList<XC_MethodHook.Unhook>()

    fun load(cl: ClassLoader) {
        try {
            ProfileCardsHook.init(cl, hooks)
        } catch (t: Throwable) {
            PluginLog.log("init FAILED: $t")
        }
    }

    fun unload() {
        try {
            ProfileCardsHook.unload()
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
        displayName: String,
    ) {
        ProfileCardsHook.setHeatmap(dialogId, login, cols, levels, total, palette, caption, start, view, displayName)
    }

    fun clearHeatmap(dialogId: String) {
        ProfileCardsHook.clearHeatmap(dialogId)
    }

    fun setViewMode(ghView: String, wkView: String) {
        ProfileCardsHook.setViewMode(ghView, wkView)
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
        displayName: String,
    ) {
        ProfileCardsHook.setWakatime(dialogId, login, totalText, dailyText, langs, cols, levels, start, palette, view, wakaId, displayName)
    }

    fun clearWakatime(dialogId: String) {
        ProfileCardsHook.clearWakatime(dialogId)
    }

    fun setCardOrder(order: String) {
        ProfileCardsHook.setCardOrder(order)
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
        ProfileCardsHook.setProfilePrefs(dialogId, cardOrder, wakaDisplay, ghView, wkView, ghPalette, wkPalette)
    }

    fun clearProfilePrefs(dialogId: String) {
        ProfileCardsHook.clearProfilePrefs(dialogId)
    }

    fun setEditListener(listener: Runnable?) {
        ProfileCardsHook.setEditListener(listener)
    }

    fun setServiceIcon(name: String, icon: android.graphics.Bitmap?) {
        ProfileCardsHook.setServiceIcon(name, icon)
    }

    fun getEditAnchor(): android.view.View? = ProfileCardsHook.getEditAnchor()

    fun getEditTarget(): String = ProfileCardsHook.getEditTarget()

}
