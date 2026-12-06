package non.feature.ghheatmap.heatmap

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Typeface
import android.net.Uri
import android.util.SparseIntArray
import android.os.Handler
import android.os.Looper
import android.view.View
import android.view.ViewGroup
import de.robv.android.xposed.XC_MethodHook
import de.robv.android.xposed.XposedBridge
import java.lang.ref.WeakReference
import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.ArrayList
import java.util.Collections
import java.util.HashMap
import java.util.WeakHashMap
import non.feature.ghheatmap.core.ReflectionCache

/**
 * Adds two extra rows (the card + its own ShadowSectionCell) to ProfileActivity$ListAdapter
 * below the top cards.
 *
 * The rows get their own indices: after updateRowsIds rebuilds the row map, every stock `*Row`
 * position at/after the slot is shifted by two and rowCount is bumped, so no call site ever
 * needs its position argument rewritten. Heatmap data is keyed by dialog id, so two profiles
 * in the back stack never share a strip.
 */
object HeatmapHook {

    private const val ROW_TYPE = 200
    private const val SECTION_TYPE = 201
    private const val WAKA_TYPE = 202
    private const val PROFILE_ACTIVITY = "org.telegram.ui.ProfileActivity"
    private const val ITEM_ID = 200
    private const val SECTION_ITEM_ID = 201
    private const val WAKA_ITEM_ID = 202
    private val EXTRA_ROW_FIELDS = setOf(
        "helpSectionCell",
        "botPermissionsHeader",
        "botPermissionLocation",
        "botPermissionEmojiStatus",
        "botPermissionBiometry",
        "botPermissionsDivider",
    )

    class RowData(
        val login: String,
        val cols: Int,
        val levels: String,
        val total: Int,
        val palette: String,
        val caption: String,
        val start: String,
        val view: String,
    )

    /** Карточка WakaTime: все строки приходят готовыми из Python, Kotlin только рисует. */
    class WakaRowData(
        val login: String,
        val totalText: String,
        val dailyText: String,
        val langs: String,
        val cols: Int,
        val levels: String,
        val start: String,
        val palette: String,
        val view: String,
        val wakaId: String = "",
    )

    class ProfilePrefs(
        val cardOrder: String,
        val wakaDisplay: String,
        val ghView: String,
        val wkView: String,
        val ghPalette: String,
        val wkPalette: String,
    )

    private val rows = HashMap<Long, RowData>()
    private val wakaRows = HashMap<Long, WakaRowData>()
    private val profilePrefs = HashMap<Long, ProfilePrefs>()
    private val localUnhooks = ArrayList<XC_MethodHook.Unhook>()
    private val ownIndex = WeakHashMap<Any, Int>()
    private val ownWakaIndex = WeakHashMap<Any, Int>()
    private val ownSectionIndex = WeakHashMap<Any, Int>()
    private val prevOwnIndex = WeakHashMap<Any, Int>()
    private val prevWakaIndex = WeakHashMap<Any, Int>()
    private val prevSectionIndex = WeakHashMap<Any, Int>()
    private val activeAdapters = Collections.newSetFromMap(WeakHashMap<Any, Boolean>())
    private val hookedListenerClasses = HashSet<Class<*>>()
    private val listenerAttachLock = Any()
    private val pendingListListenerAttaches = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())
    private val attachedListListenerViews = Collections.newSetFromMap(WeakHashMap<ViewGroup, Boolean>())
    private var listenerAttachSession = 0L
    private var listenerAttachmentEnabled = false
    private val hostViews = WeakHashMap<Any, MutableSet<WeakReference<HeatmapRowView>>>()
    private val wakaHostViews = WeakHashMap<Any, MutableSet<WeakReference<WakatimeRowView>>>()
    private val scrollPositions = HashMap<String, Int>()
    private var rowFieldCache: List<Field>? = null
    private val rowFieldCacheLock = Any()
    private val TOP_BLOCK_CHAIN = arrayOf("channelRow", "channelDividerRow", "nowPlayingRow", "nowPlayingSectionRow")

    private var holderCtor: Constructor<*>? = null
    private var sectionCtor: Constructor<*>? = null
    private var sectionProviderCtor: Constructor<*>? = null
    private var outerField: Field? = null
    private var themeClass: Class<*>? = null
    private var resourcesProviderClass: Class<*>? = null
    private var exteraConfigClass: Class<*>? = null
    private var getDialogIdMethod: Method? = null
    private var lastAdapter: WeakReference<Any>? = null
    private var classLoader: ClassLoader? = null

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
        val id = dialogId.trim().toLongOrNull()
        if (id == null) {
            HeatmapDebug.log("setHeatmap: bad dialogId '$dialogId'")
            return
        }
        val parsedCols = cols.trim().toIntOrNull() ?: 0
        if (parsedCols <= 0 || levels.isEmpty()) {
            val removed = synchronized(rows) { rows.remove(id) }
            if (removed != null) {
                notifyAdapter(id)
            }
            return
        }
        val parsedTotal = total.trim().toIntOrNull() ?: -1
        val previous = synchronized(rows) { rows[id] }
        if (previous != null &&
            previous.cols == parsedCols &&
            previous.total == parsedTotal &&
            previous.levels == levels &&
            previous.palette == palette &&
            previous.caption == caption &&
            previous.start == start &&
            previous.view == view
        ) {
            return
        }
        synchronized(rows) { rows[id] = RowData(login, parsedCols, levels, parsedTotal, palette, caption, start, view) }
        // Let the list rebind our row: RecyclerView measures it and the cells below follow.
        notifyAdapter(id)
    }

    @JvmStatic
    fun clearHeatmap(dialogId: String) {
        val id = dialogId.trim().toLongOrNull() ?: return
        synchronized(rows) { rows.remove(id) } ?: return
        notifyAdapter(id)
    }

    @JvmStatic
    fun setViewMode(ghView: String, wkView: String) {
        val nextGh = HeatmapCardView.normalizeViewMode(ghView)
        val nextWk = HeatmapCardView.normalizeViewMode(wkView)
        if (defaultGhView == nextGh && defaultWkView == nextWk) return
        defaultGhView = nextGh
        defaultWkView = nextWk
        refreshLiveAppearance(targetDialogId = null)
        notifyAdapter(null)
    }

    /** Глобальные настройки по умолчанию (переопределяются profilePrefs[dialogId] при синке). */
    @Volatile
    private var cardOrder: String = "github_first"

    @Volatile
    private var defaultGhView: String = "auto"

    @Volatile
    private var defaultWkView: String = "auto"

    /** Колбэк редактирования по зажатию: приходит из Python как java.lang.Runnable. */
    @Volatile
    private var editListener: Runnable? = null

    @Volatile
    private var lastEditDialogId: Long = 0L

    @Volatile
    private var lastEditKind: String = "github"

    private fun normalizeOrder(order: String): String =
        if (order.trim().equals("wakatime_first", true)) "wakatime_first" else "github_first"

    private fun normalizePalette(palette: String): String =
        when (palette.trim().lowercase()) {
            "mono" -> "mono"
            "music" -> "music"
            "profile" -> "profile"
            "service" -> "service"
            else -> "theme"
        }

    private fun effectiveOrder(dialogId: Long): String =
        synchronized(profilePrefs) { profilePrefs[dialogId]?.cardOrder } ?: cardOrder

    private fun effectiveWakaDisplay(dialogId: Long): String =
        synchronized(profilePrefs) { profilePrefs[dialogId]?.wakaDisplay } ?: "both"

    private fun effectiveGhView(dialogId: Long): String =
        synchronized(profilePrefs) { profilePrefs[dialogId]?.ghView } ?: defaultGhView

    private fun effectiveWkView(dialogId: Long): String =
        synchronized(profilePrefs) { profilePrefs[dialogId]?.wkView } ?: defaultWkView

    private fun effectiveGhPalette(dialogId: Long, fallback: String? = null): String =
        synchronized(profilePrefs) { profilePrefs[dialogId]?.ghPalette } ?: fallback ?: "theme"

    private fun effectiveWkPalette(dialogId: Long, fallback: String? = null): String =
        synchronized(profilePrefs) { profilePrefs[dialogId]?.wkPalette } ?: fallback ?: "theme"

    private fun ghNeedsDivider(dialogId: Long): Boolean =
        hasRowData(dialogId) && hasWakaData(dialogId) && !effectiveOrder(dialogId).equals("wakatime_first", true)

    private fun wakaNeedsDivider(dialogId: Long): Boolean =
        hasRowData(dialogId) && hasWakaData(dialogId) && effectiveOrder(dialogId).equals("wakatime_first", true)

    @JvmStatic
    fun setCardOrder(order: String) {
        val normalized = normalizeOrder(order)
        if (cardOrder == normalized) return
        cardOrder = normalized
        refreshLiveAppearance(targetDialogId = null)
        // Слот-структура меняется — нужен полный пересчёт, обычный notifyItemChanged не годится.
        notifyAdapter(null, force = true)
    }

    /** Иконки сервисов в заголовках карточек: приходят из Python как Bitmap (res/svg). */
    private val serviceIcons = HashMap<String, Bitmap>()

    @JvmStatic
    fun setServiceIcon(name: String, icon: Bitmap?) {
        val key = name.trim().lowercase()
        if (key.isEmpty() || icon == null) return
        val isNew = synchronized(serviceIcons) { serviceIcons.put(key, icon) } == null
        if (isNew) notifyAdapter(null)
    }

    fun serviceIcon(name: String): Bitmap? = synchronized(serviceIcons) { serviceIcons[name] }

    @JvmStatic
    fun setProfilePrefs(
        dialogId: String,
        order: String,
        wakaDisplay: String,
        ghView: String,
        wkView: String,
        ghPalette: String,
        wkPalette: String,
    ) {
        val id = dialogId.trim().toLongOrNull() ?: return
        val next = ProfilePrefs(
            cardOrder = normalizeOrder(order),
            wakaDisplay = WakatimeRowView.normalizeDisplayMode(wakaDisplay),
            ghView = HeatmapCardView.normalizeViewMode(ghView),
            wkView = HeatmapCardView.normalizeViewMode(wkView),
            ghPalette = normalizePalette(ghPalette),
            wkPalette = normalizePalette(wkPalette),
        )
        val prevOrder = effectiveOrder(id)
        val prev = synchronized(profilePrefs) {
            val old = profilePrefs[id]
            profilePrefs[id] = next
            old
        }
        if (prev != null &&
            prev.cardOrder == next.cardOrder &&
            prev.wakaDisplay == next.wakaDisplay &&
            prev.ghView == next.ghView &&
            prev.wkView == next.wkView &&
            prev.ghPalette == next.ghPalette &&
            prev.wkPalette == next.wkPalette
        ) {
            return
        }
        refreshLiveAppearance(targetDialogId = id)
        notifyAdapter(id, force = prevOrder != next.cardOrder)
    }

    @JvmStatic
    fun clearProfilePrefs(dialogId: String) {
        val id = dialogId.trim().toLongOrNull() ?: return
        val prevOrder = effectiveOrder(id)
        synchronized(profilePrefs) { profilePrefs.remove(id) } ?: return
        refreshLiveAppearance(targetDialogId = id)
        notifyAdapter(id, force = prevOrder != cardOrder)
    }

    private fun refreshLiveAppearance(targetDialogId: Long?) {
        val ghViews = synchronized(hostViews) {
            val out = ArrayList<Pair<Long, HeatmapRowView>>()
            for ((host, set) in hostViews) {
                val did = dialogIdOf(host)
                if (targetDialogId != null && did != targetDialogId) continue
                for (ref in set) {
                    ref.get()?.let { out.add(did to it) }
                }
            }
            out
        }
        for ((did, v) in ghViews) {
            try {
                v.setViewMode(effectiveGhView(did))
                v.setNeedsDivider(ghNeedsDivider(did))
            } catch (_: Throwable) {}
        }
        val wkViews = synchronized(wakaHostViews) {
            val out = ArrayList<Pair<Long, WakatimeRowView>>()
            for ((host, set) in wakaHostViews) {
                val did = dialogIdOf(host)
                if (targetDialogId != null && did != targetDialogId) continue
                for (ref in set) {
                    ref.get()?.let { out.add(did to it) }
                }
            }
            out
        }
        for ((did, v) in wkViews) {
            try {
                v.setDisplayMode(effectiveWakaDisplay(did))
                v.setViewMode(effectiveWkView(did))
                v.setNeedsDivider(wakaNeedsDivider(did))
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun rememberScrollPosition(host: Any?, kind: String, position: Int) {
        val id = dialogIdOf(host)
        if (id <= 0L || kind.isBlank()) return
        synchronized(scrollPositions) {
            scrollPositions["$id:$kind"] = position.coerceAtLeast(0)
        }
    }

    @JvmStatic
    fun restoredScrollPosition(host: Any?, kind: String): Int? {
        val id = dialogIdOf(host)
        if (id <= 0L || kind.isBlank()) return null
        return synchronized(scrollPositions) { scrollPositions["$id:$kind"] }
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
    ) {
        val id = dialogId.trim().toLongOrNull()
        if (id == null) {
            HeatmapDebug.log("setWakatime: bad dialogId '$dialogId'")
            return
        }
        val parsedCols = cols.trim().toIntOrNull() ?: 0
        if (totalText.isEmpty() && (parsedCols <= 0 || levels.isEmpty())) {
            clearWakatime(dialogId)
            return
        }
        val previous = synchronized(wakaRows) { wakaRows[id] }
        if (previous != null &&
            previous.login == login &&
            previous.totalText == totalText &&
            previous.dailyText == dailyText &&
            previous.langs == langs &&
            previous.cols == parsedCols &&
            previous.levels == levels &&
            previous.start == start &&
            previous.palette == palette &&
            previous.view == view &&
            previous.wakaId == wakaId
        ) {
            return
        }
        synchronized(wakaRows) {
            wakaRows[id] = WakaRowData(login, totalText, dailyText, langs, parsedCols, levels, start, palette, view, wakaId)
        }
        notifyAdapter(id)
    }

    @JvmStatic
    fun clearWakatime(dialogId: String) {
        val id = dialogId.trim().toLongOrNull() ?: return
        synchronized(wakaRows) { wakaRows.remove(id) } ?: return
        notifyAdapter(id)
    }

    /** Зовётся из long-press в карточках: единственный обратный канал в Python. */
    @Volatile
    private var editAnchorRef: WeakReference<View>? = null

    @JvmStatic
    fun requestEdit(anchor: View?, host: Any? = null, kind: String = "github") {
        lastEditDialogId = dialogIdOf(host)
        lastEditKind = kind
        // The framework child is proxyable in Python and has exactly this card's bounds for ItemOptions.
        val proxySafeAnchor = (anchor as? HeatmapCardView)?.editAnchor
        editAnchorRef = proxySafeAnchor?.let { WeakReference(it) }
        val listener = editListener ?: return
        try {
            listener.run()
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("edit-err", "requestEdit: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    /** View карточки, по которой зажали: нужен Python для нативного ItemOptions-попапа. */
    @JvmStatic
    fun getEditAnchor(): View? = editAnchorRef?.get()

    @JvmStatic
    fun getEditTarget(): String = "$lastEditDialogId|$lastEditKind"

    @JvmStatic
    fun setEditListener(listener: Runnable?) {
        editListener = listener
    }

    @JvmStatic
    fun init(cl: ClassLoader, unhooks: MutableList<XC_MethodHook.Unhook> = localUnhooks) {
        rebuildsLeft = 5
        synchronized(listenerAttachLock) {
            listenerAttachSession++
            listenerAttachmentEnabled = true
            pendingListListenerAttaches.clear()
            attachedListListenerViews.clear()
        }
        HeatmapDebug.init(cl)
        classLoader = cl
        themeClass = ReflectionCache.findClass("org.telegram.ui.ActionBar.Theme", cl)
        resourcesProviderClass = ReflectionCache.findClass("org.telegram.ui.ActionBar.Theme\$ResourcesProvider", cl)
        exteraConfigClass = ReflectionCache.findClass("com.exteragram.messenger.ExteraConfig", cl)

        val adapterClass = ReflectionCache.findClass("$PROFILE_ACTIVITY\$ListAdapter", cl)
        if (adapterClass == null) {
            HeatmapDebug.log("init FAILED: ListAdapter not found")
            return
        }
        holderCtor = try {
            ReflectionCache.findClass("org.telegram.ui.Components.RecyclerListView\$Holder", cl)
                ?.getDeclaredConstructor(View::class.java)
                ?.apply { isAccessible = true }
        } catch (t: Throwable) {
            HeatmapDebug.log("holder ctor FAILED: ${t.javaClass.simpleName}: ${t.message}")
            null
        }

        val shadowClass = ReflectionCache.findClass("org.telegram.ui.Cells.ShadowSectionCell", cl)
        sectionCtor = try {
            shadowClass?.getDeclaredConstructor(Context::class.java)?.apply { isAccessible = true }
        } catch (t: Throwable) {
            HeatmapDebug.log("section ctor FAILED: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
        sectionProviderCtor = resourcesProviderClass?.let { rpClass ->
            try {
                shadowClass?.getDeclaredConstructor(Context::class.java, rpClass)?.apply { isAccessible = true }
            } catch (_: Throwable) {
                null
            }
        }

        var bound = 0
        val profileClass = ReflectionCache.findClass(PROFILE_ACTIVITY, cl)
        if (profileClass != null) {
            bound += hook(profileClass, "updateRowsIds", object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    applyOwnSlot(param.thisObject)
                }
            }, unhooks)
            val colorHook = object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    refreshHostColors(param.thisObject)
                }
            }
            // ProfileActivity.onProfileColorsChanged() already invokes onThemeColorsChanged().
            bound += hook(profileClass, "updatedPeerColor", colorHook, unhooks)
            bound += hook(profileClass, "onThemeColorsChanged", colorHook, unhooks)
            bound += hook(profileClass, "onFragmentDestroy", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    destroyHostViews(param.thisObject)
                }
            }, unhooks)
        } else {
            HeatmapDebug.log("init: ProfileActivity not found, own slot disabled")
        }

        val diffUtil = ReflectionCache.findClass("androidx.recyclerview.widget.DiffUtil", cl)
        if (diffUtil != null) {
            bound += hook(diffUtil, "calculateDiff", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    tagOwnItem(param.args.getOrNull(0))
                }
            }, unhooks)
        } else {
            HeatmapDebug.log("init: DiffUtil not found, row will not ride the diff animation")
        }

        bound += hook(adapterClass, "getItemCount", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    trackAdapter(param.thisObject)
                } catch (t: Throwable) {
                    HeatmapDebug.logOnce("count-err", "getItemCount: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, unhooks)

        bound += hook(adapterClass, "getItemViewType", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    trackAdapter(param.thisObject)
                    if (holderCtor == null || param.args.isEmpty()) return
                    val position = param.args[0] as? Int ?: return
                    val outer = outerOf(param.thisObject) ?: return
                    val own = ownIndexFor(outer)
                    val ownWaka = ownWakaIndexFor(outer)
                    val ownSection = ownSectionFor(outer)
                    if (own >= 0 && position == own) {
                        param.result = ROW_TYPE
                    } else if (ownWaka >= 0 && position == ownWaka) {
                        param.result = WAKA_TYPE
                    } else if (ownSection >= 0 && position == ownSection) {
                        param.result = SECTION_TYPE
                    }
                } catch (t: Throwable) {
                    HeatmapDebug.logOnce("type-err", "getItemViewType: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, unhooks)

        bound += hook(adapterClass, "isEnabled", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                val holder = param.args.getOrNull(0) ?: return
                val viewType = try {
                    ReflectionCache.getMethod(holder.javaClass, "getItemViewType")?.invoke(holder) as? Int
                } catch (_: Throwable) {
                    null
                }
                if (viewType == ROW_TYPE || viewType == WAKA_TYPE) {
                    param.result = true
                } else if (viewType == SECTION_TYPE) {
                    param.result = false
                }
            }
        }, unhooks)

        bound += hook(adapterClass, "onCreateViewHolder", object : XC_MethodHook() {
            override fun afterHookedMethod(param: MethodHookParam) {
                try {
                    if (param.args.size < 2) return
                    val parent = param.args[0] as? ViewGroup
                    val viewType = param.args[1] as? Int
                    if (viewType == SECTION_TYPE) {
                        val ctx = contextOf(param.thisObject, parent) ?: return
                        val rp = resourcesProviderOf(outerOf(param.thisObject))
                        val view = if (sectionProviderCtor != null && rp != null) {
                            sectionProviderCtor?.newInstance(ctx, rp)
                        } else {
                            sectionCtor?.newInstance(ctx)
                        }
                        if (view != null) {
                            param.result = holderCtor?.newInstance(view)
                        }
                        return
                    }
                    if (viewType != ROW_TYPE && viewType != WAKA_TYPE) return
                    attachListListeners(parent)
                    val ctor = holderCtor ?: return
                    val ctx = contextOf(param.thisObject, parent) ?: return
                    val outer = outerOf(param.thisObject)
                    if (viewType == WAKA_TYPE) {
                        val wakaView = WakatimeRowView(ctx)
                        registerWakaHostView(outer, wakaView)
                        param.result = ctor.newInstance(wakaView)
                        return
                    }
                    val row = HeatmapRowView(ctx)
                    registerHostView(outer, row)
                    param.result = ctor.newInstance(row)
                } catch (t: Throwable) {
                    HeatmapDebug.logOnce("create-err", "onCreateViewHolder: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, unhooks)

        bound += hook(adapterClass, "onBindViewHolder", object : XC_MethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                try {
                    trackAdapter(param.thisObject)
                    if (param.args.size < 2) return
                    val position = param.args[1] as? Int ?: return
                    val outer = outerOf(param.thisObject) ?: return
                    if (holderCtor == null) return
                    val at = ownIndexFor(outer)
                    val atWaka = ownWakaIndexFor(outer)
                    if (position == at || position == atWaka) {
                        attachHostListListeners(outer)
                    }
                    if (at < 0 && atWaka < 0) return
                    if (position == ownSectionFor(outer)) {
                        param.result = null
                        return
                    }
                    if (position == atWaka) {
                        val dialogId = dialogIdOf(outer)
                        val holder = param.args[0]
                        val itemView = ReflectionCache.getFieldValue(holder, "itemView") as? WakatimeRowView
                        if (itemView != null) {
                            registerWakaHostView(outer, itemView)
                            bindWakaView(itemView, dialogId, outer)
                        } else {
                            HeatmapDebug.logOnce("bind-miss-waka", "bind holder=${holder?.javaClass?.simpleName} is not WakatimeRowView")
                            scheduleRebuild(dialogId)
                        }
                        param.result = null
                        return
                    }
                    if (position == at) {
                        val dialogId = dialogIdOf(outer)
                        val holder = param.args[0]
                        val itemView = ReflectionCache.getFieldValue(holder, "itemView") as? HeatmapRowView
                        if (itemView != null) {
                            registerHostView(outer, itemView)
                            bindView(itemView, dialogId, outer)
                        } else {
                            HeatmapDebug.logOnce("bind-miss", "bind holder=${holder?.javaClass?.simpleName} is not HeatmapRowView")
                            scheduleRebuild(dialogId)
                        }
                        param.result = null
                    }
                } catch (t: Throwable) {
                    HeatmapDebug.logOnce("bind-err", "onBindViewHolder: ${t.javaClass.simpleName}: ${t.message}")
                }
            }
        }, unhooks)

    }

    @JvmStatic
    fun unload() {
        rebuildsLeft = 0
        synchronized(listenerAttachLock) {
            listenerAttachSession++
            listenerAttachmentEnabled = false
            pendingListListenerAttaches.clear()
            attachedListListenerViews.clear()
        }
        val openHosts = synchronized(ownIndex) { ArrayList<Any>(ownIndex.keys) }
        synchronized(localUnhooks) {
            for (u in localUnhooks) {
                try {
                    u.unhook()
                } catch (_: Throwable) {}
            }
            localUnhooks.clear()
        }
        val allViews = synchronized(hostViews) {
            val out = ArrayList<HeatmapRowView>()
            for (set in hostViews.values) {
                for (ref in set) {
                    ref.get()?.let { out.add(it) }
                }
            }
            hostViews.clear()
            out
        }
        for (v in allViews) {
            try {
                v.releaseResources()
            } catch (_: Throwable) {}
        }
        val allWakaViews = synchronized(wakaHostViews) {
            val out = ArrayList<WakatimeRowView>()
            for (set in wakaHostViews.values) {
                for (ref in set) {
                    ref.get()?.let { out.add(it) }
                }
            }
            wakaHostViews.clear()
            out
        }
        for (v in allWakaViews) {
            try {
                v.releaseResources()
            } catch (_: Throwable) {}
        }
        synchronized(rows) { rows.clear() }
        synchronized(wakaRows) { wakaRows.clear() }
        synchronized(profilePrefs) { profilePrefs.clear() }
        synchronized(scrollPositions) { scrollPositions.clear() }
        synchronized(activeAdapters) { activeAdapters.clear() }
        synchronized(hookedListenerClasses) { hookedListenerClasses.clear() }
        synchronized(ownIndex) { ownIndex.clear() }
        synchronized(ownWakaIndex) { ownWakaIndex.clear() }
        synchronized(ownSectionIndex) { ownSectionIndex.clear() }
        synchronized(prevOwnIndex) { prevOwnIndex.clear() }
        synchronized(prevWakaIndex) { prevWakaIndex.clear() }
        synchronized(prevSectionIndex) { prevSectionIndex.clear() }
        editListener = null
        synchronized(rowFieldCacheLock) { rowFieldCache = null }
        holderCtor = null
        sectionCtor = null
        sectionProviderCtor = null
        outerField = null
        themeClass = null
        resourcesProviderClass = null
        exteraConfigClass = null
        getDialogIdMethod = null
        lastAdapter = null
        classLoader = null
        if (openHosts.isNotEmpty()) {
            try {
                Handler(Looper.getMainLooper()).post {
                    for (host in openHosts) {
                        try {
                            val cls = host.javaClass
                            cls.getMethod("getParentActivity").invoke(host) ?: continue
                            cls.getMethod("updateListAnimated", Boolean::class.javaPrimitiveType!!).invoke(host, false)
                        } catch (_: Throwable) {}
                    }
                }
            } catch (_: Throwable) {}
        }
        HeatmapDebug.clear()
    }

    private fun hook(clazz: Class<*>, methodName: String, hook: XC_MethodHook, unhooks: MutableList<XC_MethodHook.Unhook>): Int {
        return try {
            val result = XposedBridge.hookAllMethods(clazz, methodName, hook)
            if (result == null) {
                HeatmapDebug.log("hook $methodName -> 0")
                0
            } else {
                synchronized(unhooks) { unhooks.addAll(result) }
                result.size
            }
        } catch (t: Throwable) {
            HeatmapDebug.log("hook $methodName FAILED: ${t.javaClass.simpleName}: ${t.message}")
            0
        }
    }

    /** Retries once after ProfileActivity.createView() has installed RecyclerListView callbacks. */
    private fun attachHostListListeners(host: Any?) {
        val listView = ReflectionCache.getFieldValue(host, "listView") as? ViewGroup ?: return
        val session: Long
        synchronized(listenerAttachLock) {
            if (!listenerAttachmentEnabled || attachedListListenerViews.contains(listView)) return
            if (!pendingListListenerAttaches.add(listView)) return
            session = listenerAttachSession
        }
        listView.post {
            synchronized(listenerAttachLock) {
                pendingListListenerAttaches.remove(listView)
                if (session == listenerAttachSession && listView.isAttachedToWindow) {
                    if (listenerAttachmentEnabled && attachListListenersLocked(listView)) {
                        attachedListListenerViews.add(listView)
                    }
                }
            }
        }
    }

    private fun attachListListeners(listView: ViewGroup?): Boolean {
        if (listView == null) return false
        synchronized(listenerAttachLock) {
            if (!listenerAttachmentEnabled) return false
            return attachListListenersLocked(listView)
        }
    }

    /** Caller holds listenerAttachLock. True once a long-press listener exists on this list. */
    private fun attachListListenersLocked(listView: ViewGroup): Boolean {
        var hasLongListener = false
        for (fieldName in arrayOf(
            "onItemClickListener",
            "onItemClickListenerExtended",
            "onItemLongClickListener",
            "onItemLongClickListenerExtended",
        )) {
            val listener = ReflectionCache.getFieldValue(listView, fieldName) ?: continue
            if (fieldName == "onItemLongClickListener" || fieldName == "onItemLongClickListenerExtended") {
                hasLongListener = true
            }
            val cls = listener.javaClass
            val shouldHook = synchronized(hookedListenerClasses) {
                hookedListenerClasses.add(cls)
            }
            if (!shouldHook) continue
            hook(cls, "onItemClick", object : XC_MethodHook() {
                override fun beforeHookedMethod(param: MethodHookParam) {
                    val view = param.args.getOrNull(0) ?: return
                    val isLong = (param.method as? Method)?.returnType == Boolean::class.javaPrimitiveType
                    when (view) {
                        is HeatmapCardView -> {
                            if (isLong) {
                                param.result = view.onCardLongClick()
                            } else {
                                view.onCardClick()
                                param.result = null
                            }
                        }
                    }
                }
            }, localUnhooks)
        }
        return hasLongListener
    }

    private fun trackAdapter(adapter: Any?) {
        if (adapter == null) return
        lastAdapter = WeakReference(adapter)
        synchronized(activeAdapters) {
            activeAdapters.add(adapter)
        }
    }

    private fun contextOf(adapter: Any?, parent: ViewGroup?): Context? {
        if (parent != null) return parent.context
        return ReflectionCache.getFieldValue(adapter, "mContext") as? Context
    }

    private fun registerHostView(host: Any?, view: HeatmapRowView) {
        if (host == null) return
        synchronized(hostViews) {
            val set = hostViews.getOrPut(host) { HashSet() }
            val iter = set.iterator()
            while (iter.hasNext()) {
                val existing = iter.next().get()
                if (existing == null || existing === view) {
                    iter.remove()
                }
            }
            set.add(WeakReference(view))
        }
    }

    private fun refreshHostColors(host: Any?) {
        if (host == null) return
        refreshWakaHostColors(host)
        val views = synchronized(hostViews) {
            val set = hostViews[host] ?: return
            val out = ArrayList<HeatmapRowView>(set.size)
            val iter = set.iterator()
            while (iter.hasNext()) {
                val v = iter.next().get()
                if (v == null) {
                    iter.remove()
                } else {
                    out.add(v)
                }
            }
            out
        }
        for (v in views) {
            try {
                v.refreshThemeColors()
            } catch (t: Throwable) {
                HeatmapDebug.logOnce("color-refresh-err", "refreshThemeColors: ${t.javaClass.simpleName}")
            }
        }
    }

    private fun destroyHostViews(host: Any?) {
        if (host == null) return
        synchronized(ownIndex) { ownIndex.remove(host) }
        synchronized(ownWakaIndex) { ownWakaIndex.remove(host) }
        synchronized(ownSectionIndex) { ownSectionIndex.remove(host) }
        synchronized(prevOwnIndex) { prevOwnIndex.remove(host) }
        synchronized(prevWakaIndex) { prevWakaIndex.remove(host) }
        synchronized(prevSectionIndex) { prevSectionIndex.remove(host) }
        val views = synchronized(hostViews) {
            val set = hostViews.remove(host) ?: return
            val out = ArrayList<HeatmapRowView>(set.size)
            for (ref in set) {
                ref.get()?.let { out.add(it) }
            }
            out
        }
        for (v in views) {
            try {
                v.releaseResources()
            } catch (_: Throwable) {}
        }
        val wakaViews = synchronized(wakaHostViews) {
            val set = wakaHostViews.remove(host) ?: return
            val out = ArrayList<WakatimeRowView>(set.size)
            for (ref in set) {
                ref.get()?.let { out.add(it) }
            }
            out
        }
        for (v in wakaViews) {
            try {
                v.releaseResources()
            } catch (_: Throwable) {}
        }
    }

    @JvmStatic
    fun isColorThemeAnimating(host: Any?): Boolean {
        val rp = resourcesProviderOf(host) ?: return false
        return try {
            ReflectionCache.getMethod(rp.javaClass, "isAnimating")?.invoke(rp) as? Boolean ?: false
        } catch (_: Throwable) {
            false
        }
    }

    private fun resourcesProviderOf(host: Any?): Any? {
        if (host == null) return null
        val fieldVal = ReflectionCache.getFieldValue(host, "resourcesProvider")
        if (fieldVal != null) return fieldVal
        return try {
            ReflectionCache.getMethod(host.javaClass, "getResourceProvider")?.invoke(host)
        } catch (_: Throwable) {
            null
        }
    }

    private fun bindView(view: HeatmapRowView, dialogId: Long, host: Any?) {
        val data = synchronized(rows) { rows[dialogId] }
        val ghView = effectiveGhView(dialogId)
        val divider = ghNeedsDivider(dialogId)
        if (data == null || data.cols <= 0 || data.levels.isEmpty()) {
            view.bind(host, data?.login, null, 0, "", "", "", ghView, divider)
        } else {
            view.bind(host, data.login, data.levels, data.cols, data.caption, effectiveGhPalette(dialogId, data.palette), data.start, ghView, divider)
        }
    }

    private fun bindWakaView(view: WakatimeRowView, dialogId: Long, host: Any?) {
        val data = synchronized(wakaRows) { wakaRows[dialogId] }
        val display = effectiveWakaDisplay(dialogId)
        val wkView = effectiveWkView(dialogId)
        val divider = wakaNeedsDivider(dialogId)
        if (data == null) {
            view.bind(host, null, "", "", "", 0, "", "", "", wkView, display, "", divider)
        } else {
            view.bind(
                host, data.login, data.totalText, data.dailyText, data.langs,
                data.cols, data.levels, data.start, effectiveWkPalette(dialogId, data.palette), wkView, display, data.wakaId, divider,
            )
        }
    }

    private fun registerWakaHostView(host: Any?, view: WakatimeRowView) {
        if (host == null) return
        synchronized(wakaHostViews) {
            val set = wakaHostViews.getOrPut(host) { HashSet() }
            val iter = set.iterator()
            while (iter.hasNext()) {
                val existing = iter.next().get()
                if (existing == null || existing === view) {
                    iter.remove()
                }
            }
            set.add(WeakReference(view))
        }
    }

    private fun refreshWakaHostColors(host: Any?) {
        if (host == null) return
        val views = synchronized(wakaHostViews) {
            val set = wakaHostViews[host] ?: return
            val out = ArrayList<WakatimeRowView>(set.size)
            val iter = set.iterator()
            while (iter.hasNext()) {
                val v = iter.next().get()
                if (v == null) {
                    iter.remove()
                } else {
                    out.add(v)
                }
            }
            out
        }
        for (v in views) {
            try {
                v.refreshThemeColors()
            } catch (t: Throwable) {
                HeatmapDebug.logOnce("waka-color-err", "refreshThemeColors: ${t.javaClass.simpleName}")
            }
        }
    }

    /** Theme colour by key field name (`key_windowBackgroundWhite` etc.); 0 when unavailable. */
    @JvmStatic
    @JvmOverloads
    fun themeColor(name: String, host: Any? = null): Int {
        val theme = themeClass ?: return 0
        return try {
            val key = ReflectionCache.getField(theme, name)?.getInt(null) ?: return 0
            val rp = resourcesProviderOf(host)
            val rpClass = resourcesProviderClass
            if (rp != null && rpClass != null) {
                val getColorRp = ReflectionCache.getMethod(theme, "getColor", Int::class.javaPrimitiveType!!, rpClass)
                if (getColorRp != null) {
                    (getColorRp.invoke(null, key, rp) as? Int)?.let { return it }
                }
            }
            val getColor = ReflectionCache.getMethod(theme, "getColor", Int::class.javaPrimitiveType!!) ?: return 0
            getColor.invoke(null, key) as? Int ?: 0
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("color-$name", "themeColor $name: ${t.javaClass.simpleName}")
            0
        }
    }

    /** Цвет профиля: peer-градиент из ProfileActivity.TopView; 0 -> тема. */
    @JvmStatic
    @JvmOverloads
    fun profileAccent(host: Any? = null): Int {
        return try {
            if (host == null) {
                0
            } else {
                // color1/color2 лежат не в ProfileActivity, а в его inner TopView.
                val topView = ReflectionCache.getFieldValue(host, "topView") ?: host
                var result = 0
                for (name in arrayOf("color1", "color2")) {
                    val field = ReflectionCache.getField(topView.javaClass, name) ?: continue
                    val color = (field.get(topView) as? Number)?.toInt() ?: 0
                    if (color != 0) {
                        result = color
                        break
                    }
                }
                result
            }
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("profile-accent", "profileAccent: ${t.javaClass.simpleName}")
            0
        }
    }

    /** Два цвета видимой музыкальной карточки: nowPlaying-карточка, иначе пилюля профиля. */
    @JvmStatic
    @JvmOverloads
    fun musicCoverPalette(host: Any? = null): IntArray? {
        if (host == null) return null
        // Берём то, что реально показано: карточка nowPlaying в списке, а не просто
        // первый попавшийся nowPlayingCardData / сохранённая музыка.
        val card = ReflectionCache.getFieldValue(host, "nowPlayingCardData")
        val row = intField(host, "nowPlayingRow")
        if (card != null && row >= 0) {
            val bg = intField(card, "backgroundColor")
            var accent = intField(card, "accentColor")
            if (bg != 0 || accent != 0) {
                if (accent == 0) accent = bg
                // Если обложка серая, Palette в карточке даёт серый accent.
                // Ищем цветной пиксель в самой обложке, чтобы не получить серую кашу.
                if (saturation(accent) < 0.18f) {
                    val cover = ReflectionCache.getFieldValue(card, "coverBitmap") as? Bitmap
                    val vivid = vividFromBitmap(cover)
                    if (vivid != 0) accent = vivid
                }
                return intArrayOf(bg, accent)
            }
        }
        // Если карточки в списке нет (или она ещё без палитры), но видна
        // музыкальная пилюля в шапке — берём её цвета.
        val musicView = ReflectionCache.getFieldValue(host, "musicView")
        if (musicView != null && (musicView as? View)?.visibility == View.VISIBLE) {
            val button = intField(musicView, "buttonColor")
            if (button != 0) return intArrayOf(button, intField(musicView, "textColor"))
        }
        return null
    }

    /** Два цвета музыки: обложка now-playing; пока её палитры нет — тема. */

    private fun intField(obj: Any?, name: String): Int {
        val field = ReflectionCache.getField(obj?.javaClass, name) ?: return 0
        return try {
            (field.get(obj) as? Number)?.toInt() ?: 0
        } catch (_: Throwable) {
            0
        }
    }

    private fun saturation(color: Int): Float {
        if (color == 0) return 0f
        val r = (color shr 16) and 0xff
        val g = (color shr 8) and 0xff
        val b = color and 0xff
        val max = maxOf(r, g, b)
        val min = minOf(r, g, b)
        return if (max == 0) 0f else (max - min).toFloat() / max
    }

    /** Самый насыщенный цвет обложки: синие кроссовки важнее серого фона. */
    private fun vividFromBitmap(bitmap: Bitmap?): Int {
        if (bitmap == null || bitmap.width <= 0 || bitmap.height <= 0) return 0
        val step = maxOf(1, maxOf(bitmap.width, bitmap.height) / 28)
        var best = 0
        var bestScore = 0f
        var y = 0
        while (y < bitmap.height) {
            var x = 0
            while (x < bitmap.width) {
                val color = bitmap.getPixel(x, y)
                val sat = saturation(color)
                if (sat >= 0.24f) {
                    val value = (maxOf((color shr 16) and 0xff, (color shr 8) and 0xff, color and 0xff)).toFloat() / 255f
                    val score = sat * (0.20f + value * 0.80f)
                    if (score > bestScore) {
                        bestScore = score
                        best = color
                    }
                }
                x += step
            }
            y += step
        }
        return best
    }

    @JvmStatic
    @JvmOverloads
    fun isDebugProfileColors(host: Any? = null): Boolean {
        val loader = classLoader ?: return false
        val cls = ReflectionCache.findClass("com.exteragram.messenger.debug.DebugConfig", loader) ?: return false
        val method = ReflectionCache.getMethod(cls, "getProfileColorDesign") ?: return false
        val enabled = try {
            method.invoke(null) as? Boolean == true
        } catch (_: Throwable) {
            false
        }
        // Монохром нужен только там, где реально есть peer-цвет.
        // У нон-премиума цвета нет — его палитру не трогаем.
        return enabled && (host == null || profileAccent(host) != 0)
    }

    /** Client's bold typeface (the one its own cells use), falls back to the system bold. */
    @JvmStatic
    fun boldTypeface(): Typeface? {
        val loader = classLoader ?: return null
        val androidUtilities = ReflectionCache.findClass("org.telegram.messenger.AndroidUtilities", loader)
            ?: return null
        return try {
            ReflectionCache.getMethod(androidUtilities, "bold")?.invoke(null) as? Typeface
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("bold-face", "bold(): ${t.javaClass.simpleName}")
            null
        }
    }

    @JvmStatic
    fun isLineDividerStyle(): Boolean {
        val cfg = exteraConfigClass ?: return false
        return try {
            val style = ReflectionCache.getMethod(cfg, "getDividerStyle")?.invoke(null) ?: return false
            (style as? Enum<*>)?.name == "LINE" || style.toString() == "LINE"
        } catch (_: Throwable) {
            false
        }
    }

    @JvmStatic
    @JvmOverloads
    fun dividerLineColor(host: Any? = null): Int {
        val theme = themeClass ?: return 0
        val rp = resourcesProviderOf(host)
        val rpClass = resourcesProviderClass
        if (rpClass != null) {
            try {
                val getDividerColor = ReflectionCache.getMethod(theme, "getDividerColor", rpClass)
                if (getDividerColor != null) {
                    val color = getDividerColor.invoke(null, rp) as? Int
                    if (color != null && color != 0) return color
                }
            } catch (_: Throwable) {}
        }
        return themeColor("key_divider", host)
    }

    @JvmStatic
    @JvmOverloads
    fun primaryTextColor(host: Any? = null): Int = themeColor("key_windowBackgroundWhiteBlackText", host)

    @JvmStatic
    @JvmOverloads
    fun secondaryTextColor(host: Any? = null): Int = themeColor("key_windowBackgroundWhiteGrayText", host)

    @JvmStatic
    fun activityContextOf(host: Any?): Context? {
        if (host == null) return null
        return try {
            val cls = host.javaClass
            (ReflectionCache.getMethod(cls, "getParentActivity")?.invoke(host) as? Context)
                ?: (ReflectionCache.getMethod(cls, "getContext")?.invoke(host) as? Context)
        } catch (_: Throwable) {
            null
        }
    }

    @JvmStatic
    fun openGithub(context: Context, login: String) = openUrl(context, "https://github.com/$login")

    @JvmStatic
    fun openUrl(context: Context, url: String) {
        val loader = classLoader ?: context.classLoader
        val browser = ReflectionCache.findClass("org.telegram.messenger.browser.Browser", loader)
        if (browser == null) {
            HeatmapDebug.logOnce("browser-miss", "org.telegram.messenger.browser.Browser not found")
            return
        }
        val progressClass = ReflectionCache.findClass("org.telegram.messenger.browser.Browser\$Progress", loader)
        val uri = Uri.parse(url)

        // 1) in-app viewer (what ChatActivity/ArticleViewer call): openInTelegramBrowser(ctx, url, progress)
        if (progressClass != null) {
            val opened = tryBoolean(
                browser,
                "openInTelegramBrowser",
                arrayOf<Class<*>>(Context::class.java, String::class.java, progressClass),
                arrayOf<Any?>(context, url, null),
            )
            if (opened == true) return
        }

        // 2) the chat message link call: openUrl(ctx, Uri, true, true, progress)
        if (progressClass != null) {
            val done = tryVoid(
                browser,
                "openUrl",
                arrayOf<Class<*>>(
                    Context::class.java,
                    Uri::class.java,
                    Boolean::class.javaPrimitiveType!!,
                    Boolean::class.javaPrimitiveType!!,
                    progressClass,
                ),
                arrayOf<Any?>(context, uri, true, true, null),
            )
            if (done) return
        }

        // 3) plain two-arg overload
        if (tryVoid(browser, "openUrl", arrayOf<Class<*>>(Context::class.java, String::class.java), arrayOf<Any?>(context, url))) return
        HeatmapDebug.logOnce("browser-miss", "no Browser in-app/openUrl overload resolved")
    }

    private fun tryBoolean(clazz: Class<*>, name: String, types: Array<Class<*>>, args: Array<Any?>): Boolean? {
        val method = ReflectionCache.getMethod(clazz, name, *types) ?: return null
        return try {
            method.invoke(null, *args) as? Boolean
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("browser-$name-${types.size}", "$name: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

    private fun tryVoid(clazz: Class<*>, name: String, types: Array<Class<*>>, args: Array<Any?>): Boolean {
        val method = ReflectionCache.getMethod(clazz, name, *types) ?: return false
        return try {
            method.invoke(null, *args)
            true
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("browser-$name-${types.size}", "$name: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    private fun notifyAdapter(targetDialogId: Long? = null, force: Boolean = false) {
        val candidates = synchronized(activeAdapters) {
            val list = ArrayList<Any>(activeAdapters.size)
            for (adapter in activeAdapters) {
                list.add(adapter)
            }
            list
        }
        val fallback = lastAdapter?.get()
        if (fallback != null && candidates.none { it === fallback }) {
            candidates.add(fallback)
        }
        if (candidates.isEmpty()) {
            return
        }
        try {
            Handler(Looper.getMainLooper()).post(Runnable {
                for (adapter in candidates) {
                    try {
                        val outer = outerOf(adapter) ?: continue
                        val dialogId = dialogIdOf(outer)
                        if (targetDialogId != null && dialogId != targetDialogId) {
                            continue
                        }
                        if (!isEligibleProfile(outer, dialogId)) {
                            continue
                        }
                        val own = ownIndexFor(outer)
                        val ownWaka = ownWakaIndexFor(outer)
                        val hasGhSlot = own >= 0
                        val hasWakaSlot = ownWaka >= 0
                        val shouldHaveGh = hasRowData(dialogId)
                        val shouldHaveWaka = hasWakaData(dialogId)
                        val slotShapeChanged = hasGhSlot != shouldHaveGh || hasWakaSlot != shouldHaveWaka
                        if (force || slotShapeChanged) {
                            refreshLiveAppearance(targetDialogId = dialogId)
                            if (!updateListAnimated(outer)) {
                                ReflectionCache.getMethod(outer.javaClass, "updateRowsIds")?.invoke(outer)
                                ReflectionCache.getMethod(adapter.javaClass, "notifyDataSetChanged")?.invoke(adapter)
                            }
                        } else if (hasGhSlot || hasWakaSlot) {
                            if (own >= 0) {
                                ReflectionCache.getMethod(adapter.javaClass, "notifyItemChanged", Int::class.javaPrimitiveType)
                                    ?.invoke(adapter, own)
                            }
                            if (ownWaka >= 0 && ownWaka != own) {
                                ReflectionCache.getMethod(adapter.javaClass, "notifyItemChanged", Int::class.javaPrimitiveType)
                                    ?.invoke(adapter, ownWaka)
                            }
                        }
                    } catch (t: Throwable) {
                        HeatmapDebug.logOnce("notify-err", "notify: ${t.javaClass.simpleName}: ${t.message}")
                    }
                }
            })
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("notify-post-err", "post notify: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private var rebuildsLeft = 5

    /** A holder created for another view type can be bound to our index during a mid-layout
     *  type change; one notify rebuilds the row with the correct holder. Capped to avoid a loop. */
    private fun scheduleRebuild(targetDialogId: Long? = null) {
        if (rebuildsLeft <= 0) return
        rebuildsLeft--
        try {
            Handler(Looper.getMainLooper()).postDelayed(Runnable { notifyAdapter(targetDialogId) }, 60L)
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("rebuild-err", "scheduleRebuild: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun field(outer: Any, name: String): Int = (ReflectionCache.getFieldValue(outer, name) as? Int) ?: -1

    /** Registers our row in the client's DiffCallback, so it moves together with native rows. */
    private fun tagOwnItem(callback: Any?) {
        if (callback == null) return
        val name = callback.javaClass.name
        if (!name.endsWith("ProfileActivity\$DiffCallback")) return
        val activity = activityOf(callback) ?: return
        val newIndex = ownIndexFor(activity)
        val newWakaIndex = ownWakaIndexFor(activity)
        val newSectionIndex = ownSectionFor(activity)
        val oldIndex = synchronized(prevOwnIndex) { prevOwnIndex[activity] ?: -1 }
        val oldWakaIndex = synchronized(prevWakaIndex) { prevWakaIndex[activity] ?: -1 }
        val oldSectionIndex = synchronized(prevSectionIndex) { prevSectionIndex[activity] ?: -1 }
        if (newSectionIndex < 0 && oldSectionIndex < 0 && oldIndex < 0) return
        try {
            val newMap = ReflectionCache.getFieldValue(callback, "newPositionToItem") as? SparseIntArray
            if (newMap != null) {
                if (newIndex >= 0) newMap.put(newIndex, ITEM_ID)
                if (newWakaIndex >= 0) newMap.put(newWakaIndex, WAKA_ITEM_ID)
                if (newSectionIndex >= 0) newMap.put(newSectionIndex, SECTION_ITEM_ID)
            }
            val oldMap = ReflectionCache.getFieldValue(callback, "oldPositionToItem") as? SparseIntArray
            if (oldMap != null) {
                if (oldIndex >= 0) oldMap.put(oldIndex, ITEM_ID)
                if (oldWakaIndex >= 0) oldMap.put(oldWakaIndex, WAKA_ITEM_ID)
                if (oldSectionIndex >= 0) oldMap.put(oldSectionIndex, SECTION_ITEM_ID)
            }
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("diff-err", "tagOwnItem: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun activityOf(owner: Any?): Any? {
        if (owner == null) return null
        var curr: Class<*>? = owner.javaClass
        while (curr != null) {
            for (candidate in curr.declaredFields) {
                if (candidate.type.name == PROFILE_ACTIVITY) {
                    candidate.isAccessible = true
                    return try {
                        candidate.get(owner)
                    } catch (_: Throwable) {
                        null
                    }
                }
            }
            curr = curr.superclass
        }
        return null
    }

    private fun hasRowData(dialogId: Long): Boolean {
        if (dialogId <= 0L) return false
        val data = synchronized(rows) { rows[dialogId] } ?: return false
        return data.cols > 0 && data.levels.isNotEmpty()
    }

    private fun hasWakaData(dialogId: Long): Boolean {
        if (dialogId <= 0L) return false
        return synchronized(wakaRows) { wakaRows[dialogId] } != null
    }

    private fun isSettingsProfile(activity: Any): Boolean {
        val method = ReflectionCache.getMethod(activity.javaClass, "isSettings")
        if (method != null) {
            return try {
                (method.invoke(activity) as? Boolean) == true
            } catch (_: Throwable) {
                false
            }
        }
        return ReflectionCache.getFieldValue(activity, "imageUpdater") != null &&
            (ReflectionCache.getFieldValue(activity, "myProfile") as? Boolean) != true
    }

    private fun isEligibleProfile(activity: Any, dialogId: Long = dialogIdOf(activity)): Boolean {
        if (dialogId <= 0L) return false
        if ((ReflectionCache.getFieldValue(activity, "isBot") as? Boolean) == true) return false
        if (isSettingsProfile(activity)) return false
        return true
    }

    private fun updateListAnimated(activity: Any): Boolean {
        val method = ReflectionCache.getMethod(
            activity.javaClass,
            "updateListAnimated",
            Boolean::class.javaPrimitiveType!!,
        ) ?: return false
        return try {
            method.invoke(activity, false)
            true
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("update-anim-err", "updateListAnimated: ${t.javaClass.simpleName}: ${t.message}")
            false
        }
    }

    /**
     * Gives the row its own index: after the client rebuilds its row map we shift every `*Row`
     * position at/after the slot by two and bump rowCount, so the adapter sees a real slot
     * and no call needs to rewrite positions.
     *
     * Skips non-user profiles (chats/channels/topics, bots, Telegram Settings) and profiles
     * without loaded heatmap data so ShadowSectionCell never introduces an empty 12dp gap.
     */
    private fun applyOwnSlot(activity: Any?) {
        if (activity == null) return
        try {
            val rowCount = (ReflectionCache.getFieldValue(activity, "rowCount") as? Int) ?: return
            if (rowCount <= 0) return
            val previousOwn = ownIndexFor(activity)
            val previousWaka = ownWakaIndexFor(activity)
            val previousSection = ownSectionFor(activity)
            val dialogId = dialogIdOf(activity)
            val gh = hasRowData(dialogId)
            val waka = hasWakaData(dialogId)
            if (!isEligibleProfile(activity, dialogId) || (!gh && !waka)) {
                synchronized(ownIndex) { ownIndex.remove(activity) }
                synchronized(ownWakaIndex) { ownWakaIndex.remove(activity) }
                synchronized(ownSectionIndex) { ownSectionIndex.remove(activity) }
                synchronized(prevOwnIndex) { prevOwnIndex[activity] = previousOwn }
                synchronized(prevWakaIndex) { prevWakaIndex[activity] = previousWaka }
                synchronized(prevSectionIndex) { prevSectionIndex[activity] = previousSection }
                return
            }
            val wakaFirst = effectiveOrder(dialogId).equals("wakatime_first", true) && gh && waka
            val cardSlots = (if (gh) 1 else 0) + (if (waka) 1 else 0)
            val at = slotIndex(activity, rowCount)
            for (f in rowFields()) {
                val value = f.getInt(activity)
                if (value in at..rowCount) {
                    f.setInt(activity, value + 1 + cardSlots)
                }
            }
            ReflectionCache.getField(activity.javaClass, "rowCount")?.setInt(activity, rowCount + 1 + cardSlots)
            var cursor = at
            val ghIndex: Int
            val wakaIndex: Int
            if (wakaFirst) {
                wakaIndex = cursor
                cursor++
                ghIndex = cursor
                cursor++
            } else {
                ghIndex = if (gh) cursor else -1
                if (gh) cursor++
                wakaIndex = if (waka) cursor else -1
                if (waka) cursor++
            }
            synchronized(ownIndex) { ownIndex[activity] = ghIndex }
            synchronized(ownWakaIndex) { ownWakaIndex[activity] = wakaIndex }
            synchronized(ownSectionIndex) { ownSectionIndex[activity] = cursor }
            synchronized(prevOwnIndex) { prevOwnIndex[activity] = previousOwn }
            synchronized(prevWakaIndex) { prevWakaIndex[activity] = previousWaka }
            synchronized(prevSectionIndex) { prevSectionIndex[activity] = previousSection }
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("ownslot-err", "applyOwnSlot: ${t.javaClass.simpleName}: ${t.message}")
        }
    }

    private fun ownSectionFor(outer: Any?): Int {
        if (outer == null) return -1
        return synchronized(ownSectionIndex) { ownSectionIndex[outer] ?: -1 }
    }

    private fun ownIndexFor(outer: Any?): Int {
        if (outer == null) return -1
        return synchronized(ownIndex) { ownIndex[outer] ?: -1 }
    }

    private fun ownWakaIndexFor(outer: Any?): Int {
        if (outer == null) return -1
        return synchronized(ownWakaIndex) { ownWakaIndex[outer] ?: -1 }
    }

    /**
     * The strip owns its slot: it is not a child of the channel card. It lands right under the top
     * cards when they are on screen, and at the top of the profile content when they are not — the
     * card is always present, the channel is only a convenient neighbour.
     */
    private fun slotIndex(outer: Any, rowCount: Int): Int {
        var lastCard = -1
        for (name in TOP_BLOCK_CHAIN) {
            val value = field(outer, name)
            if (value in 0 until rowCount && value > lastCard) lastCard = value
        }
        // Foreign plugins may insert rows before infoStartRow and shift that marker.
        // Append after those rows: their private positions cannot be shifted by us.
        val infoStart = field(outer, "infoStartRow")
        if (infoStart in 1..rowCount) return maxOf(lastCard + 1, infoStart).coerceAtMost(rowCount)
        if (lastCard >= 0) return (lastCard + 1).coerceAtMost(rowCount)
        return 1
    }

    /** True for client row-index fields: `…Row`, `…Row<N>`, and non-`*Row` indices in ProfileActivity. */
    private fun isRowName(name: String): Boolean {
        if (name in EXTRA_ROW_FIELDS) return true
        val index = name.lastIndexOf("Row")
        if (index < 0) return false
        val tail = name.substring(index + 3)
        if (tail.isEmpty()) return true
        for (ch in tail) {
            if (ch < '0' || ch > '9') return false
        }
        return true
    }

    private fun rowFields(): List<Field> {
        synchronized(rowFieldCacheLock) {
            rowFieldCache?.let { return it }
        }
        val loader = classLoader ?: return emptyList()
        val cls = ReflectionCache.findClass(PROFILE_ACTIVITY, loader) ?: return emptyList()
        val out = ArrayList<Field>()
        var curr: Class<*>? = cls
        while (curr != null) {
            for (f in curr.declaredFields) {
                if (f.type != Int::class.javaPrimitiveType) continue
                if (!isRowName(f.name)) continue
                try {
                    f.isAccessible = true
                } catch (_: Throwable) {
                    continue
                }
                out.add(f)
            }
            curr = curr.superclass
        }
        synchronized(rowFieldCacheLock) { rowFieldCache = out }
        return out
    }

    private fun dialogIdOf(outer: Any?): Long {
        if (outer == null) return 0L
        return try {
            val method = getDialogIdMethod ?: ReflectionCache.getMethod(outer.javaClass, "getDialogId")?.also { getDialogIdMethod = it }
            if (method == null) {
                HeatmapDebug.logOnce("dialogid-miss", "getDialogId not found")
                0L
            } else {
                (method.invoke(outer) as? Long) ?: 0L
            }
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("dialogid-err", "getDialogId: ${t.javaClass.simpleName}: ${t.message}")
            0L
        }
    }

    private fun outerOf(adapter: Any?): Any? {
        if (adapter == null) return null
        val cached = outerField
        if (cached != null) {
            return try {
                cached.get(adapter)
            } catch (t: Throwable) {
                HeatmapDebug.logOnce("outer-err", "outer field: ${t.javaClass.simpleName}: ${t.message}")
                null
            }
        }

        var resolved: Field? = try {
            adapter.javaClass.getDeclaredField("this\$0").apply { isAccessible = true }
        } catch (_: Throwable) {
            null
        }
        if (resolved == null || resolved.type.name != PROFILE_ACTIVITY) {
            var curr: Class<*>? = adapter.javaClass
            while (curr != null && resolved == null) {
                for (candidate in curr.declaredFields) {
                    if (candidate.type.name == PROFILE_ACTIVITY) {
                        candidate.isAccessible = true
                        resolved = candidate
                        break
                    }
                }
                curr = curr.superclass
            }
        }
        outerField = resolved
        if (resolved == null) {
            HeatmapDebug.logOnce("outer-miss", "outer ProfileActivity field not found on ${adapter.javaClass.name}")
            return null
        }
        return try {
            resolved.get(adapter)
        } catch (t: Throwable) {
            HeatmapDebug.logOnce("outer-get-err", "outer get: ${t.javaClass.simpleName}: ${t.message}")
            null
        }
    }

}

/** Thin adapter over the client's own logger (FileLog), falling back to android.util.Log. */
internal object HeatmapDebug {
    private const val TAG = "gh_heatmap"
    private val counters = HashMap<String, Int>()
    private val onceKeys = HashMap<String, Boolean>()

    private var logMethod: Method? = null

    fun init(cl: ClassLoader) {
        val fileLog = ReflectionCache.findClass("org.telegram.messenger.FileLog", cl)
        logMethod = ReflectionCache.getMethod(fileLog, "d", String::class.java)
    }

    @JvmStatic
    fun log(message: String) {
        write(logMethod, message)
    }

    private fun write(method: Method?, message: String) {
        val line = "[$TAG] $message"
        if (method != null) {
            try {
                method.invoke(null, line)
                return
            } catch (_: Throwable) {
            }
        }
        android.util.Log.d(TAG, line)
    }

    @JvmStatic
    fun logOnce(key: String, message: String) {
        synchronized(onceKeys) {
            if (onceKeys.containsKey(key)) return
            onceKeys[key] = true
        }
        log(message)
    }

    fun clear() {
        synchronized(counters) { counters.clear() }
        synchronized(onceKeys) { onceKeys.clear() }
    }

    @JvmStatic
    fun logLimited(key: String, message: String, limit: Int) {
        val current: Int
        synchronized(counters) {
            current = (counters[key] ?: 0) + 1
            counters[key] = current
            if (current > limit) return
        }
        log("$message #$current")
    }
}
