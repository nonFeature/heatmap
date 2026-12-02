import os
from typing import Any

from hook_utils import find_class

from ..utils.log_utils import log_event, log_once

VIEW_AUTO = "auto"
VIEW_MODES = ("auto", "compact", "large", "full")

# Порядок карточек в профиле и режим карточки WakaTime.
CARD_ORDERS = ("github_first", "wakatime_first")
WAKA_DISPLAY_MODES = ("both", "heatmap", "stats")
PALETTES = ("theme", "mono", "service", "music", "profile")

ENTRY_CLASS = "non.feature.ghheatmap.core.HeatmapBridge"
DEX_ASSET_CANDIDATES = ("dex/gh_heatmap.dex", "gh_heatmap.dex")


def res_path(rel: str) -> str | None:
    """Абсолютный путь к файлу из res/ распакованного плагина.

    Работает там, где `__file__` entry-модуля пуст (main.py его не имеет,
    а этот модуль — имеет): так же резолвится DEX-фолбэк.
    """
    try:
        here = os.path.dirname(os.path.abspath(__file__))
        base = os.path.normpath(os.path.join(here, "..", ".."))
        candidate = os.path.join(base, "res", *rel.split("/"))
        return candidate if os.path.exists(candidate) else None
    except Exception:
        return None


def load_svg_bitmap(rel: str, width: int = 96, height: int = 96) -> Any:
    """SVG из res/ -> Bitmap через elyx (SvgHelper). Вызывать из этого модуля:
    фасад elyx и __file__ на устройстве живут только в пакетных модулях плагина,
    а не в entry-модуле main.py."""
    try:
        from elyx import assets as _assets
    except Exception:
        _assets = None
    if _assets is not None:
        for key in (rel, rel.removesuffix(".svg")):
            try:
                asset = _assets.get(key)
            except Exception:
                asset = None
            if asset is None:
                continue
            try:
                return asset.to_svg_bitmap(width=width, height=height)
            except Exception:
                break
    try:
        from elyx import Asset

        path = res_path(rel)
        if path is not None:
            return Asset.from_path(path).to_svg_bitmap(width=width, height=height)
    except Exception:
        pass
    return None


def debug_res_layout() -> str:
    """Одна диагностическая строка: откуда грузится res/ на устройстве."""
    try:
        here = os.path.dirname(os.path.abspath(__file__))
        base = os.path.normpath(os.path.join(here, "..", ".."))
        parts = [f"__file__={__file__}"]
        for cand in (os.path.join(base, "res"), os.path.join(base, "res", "svg")):
            try:
                parts.append(f"{cand}=[{','.join(sorted(os.listdir(cand)))[:200]}]")
            except Exception as exc:
                parts.append(f"{cand} ERR {type(exc).__name__}")
        return " ".join(parts)
    except Exception as exc:
        return f"diag {exc!r}"


# SDK find_class() adapts numeric wrappers, so ids and counts travel as strings.
SIG_LOAD = ("java.lang.ClassLoader",)
SIG_UNLOAD = ()
SIG_SET_HEATMAP = ("java.lang.String",) * 9
SIG_CLEAR_HEATMAP = ("java.lang.String",)
SIG_SET_VIEW_MODE = ("java.lang.String", "java.lang.String")
SIG_SET_WAKATIME = ("java.lang.String",) * 11
SIG_CLEAR_WAKATIME = ("java.lang.String",)
SIG_SET_CARD_ORDER = ("java.lang.String",)
SIG_SET_PROFILE_PREFS = ("java.lang.String",) * 7
SIG_CLEAR_PROFILE_PREFS = ("java.lang.String",)
SIG_SET_EDIT_LISTENER = ("java.lang.Runnable",)
SIG_SET_SERVICE_ICON = ("java.lang.String", "android.graphics.Bitmap")
SIG_GET_EDIT_TARGET = ()
SIG_GET_EDIT_ANCHOR = ()


class NativeBridge:
    def __init__(self, entry_class: str = ENTRY_CLASS) -> None:
        self.entry_class = entry_class
        self.clazz: Any = None
        self.loader: Any = None
        self.loaded = False
        self.plugin: Any = None
        self._method_cache: dict[tuple[str, tuple[str, ...]], Any] = {}
        self._instance_clazz: Any = None
        self._instance_target: Any = None

    def _log(self, message: str) -> None:
        if self.plugin is not None:
            log_event(self.plugin, "dex", message)

    def _fail(self, what: str, exc: Any) -> None:
        if self.plugin is not None:
            log_once(self.plugin, "dex:" + what, f"{what}: {exc}")

    def _log_once(self, key: str, message: str) -> None:
        if self.plugin is not None:
            log_once(self.plugin, "dex:" + key, message)

    @staticmethod
    def _asset_to_bytes(asset: Any) -> bytes | None:
        try:
            content_bytes = getattr(asset, "content_bytes", None)
            if callable(content_bytes):
                data = content_bytes()
                if data:
                    return bytes(data)
        except Exception:
            pass
        for attr in ("path", "path_str"):
            try:
                cand = getattr(asset, attr, None)
                cand = cand() if callable(cand) else cand
                if cand and os.path.exists(str(cand)):
                    with open(str(cand), "rb") as handle:
                        return handle.read()
            except Exception:
                pass
        try:
            java_file = getattr(asset, "java_file", None)
            java_file = java_file() if callable(java_file) else java_file
            if java_file is not None:
                abs_path = str(java_file.getAbsolutePath())
                if abs_path and os.path.exists(abs_path):
                    with open(abs_path, "rb") as handle:
                        return handle.read()
        except Exception:
            pass
        return None

    def _load_dex_bytes(self) -> bytes | None:
        try:
            from elyx import assets as _assets
        except Exception:
            _assets = None

        if _assets is not None:
            for name in DEX_ASSET_CANDIDATES:
                try:
                    asset = _assets.get(name)
                except Exception:
                    asset = None
                if asset is None:
                    continue
                data = self._asset_to_bytes(asset)
                if data and len(data) > 112 and data[:4] == b"dex\n":
                    self._log(f"dex via elyx.assets:{name}")
                    return data

        try:
            here = os.path.dirname(os.path.abspath(__file__))
            base = os.path.normpath(os.path.join(here, "..", ".."))
            for rel in ("res/dex/gh_heatmap.dex", "res/gh_heatmap.dex"):
                cand = os.path.join(base, rel)
                if os.path.exists(cand) and os.path.getsize(cand) > 112:
                    with open(cand, "rb") as handle:
                        data = handle.read()
                    if data[:4] == b"dex\n":
                        self._log(f"dex via file:{cand}")
                        return data
        except Exception:
            pass
        return None

    def load(self, plugin: Any = None) -> None:
        if plugin is not None:
            self.plugin = plugin
        if self.loaded:
            return

        dex_bytes = self._load_dex_bytes()
        if not dex_bytes:
            self._log("DEX asset missing (res/dex/gh_heatmap.dex)")
            return

        try:
            application_loader = find_class("org.telegram.messenger.ApplicationLoader")
            if not application_loader:
                self._log("ApplicationLoader not found")
                return
            context = getattr(application_loader, "applicationContext", None)
            parent_loader = None
            if context:
                try:
                    parent_loader = context.getClassLoader()
                except Exception:
                    parent_loader = None
            if parent_loader is None and hasattr(application_loader, "getClass"):
                try:
                    parent_loader = application_loader.getClass().getClassLoader()
                except Exception:
                    parent_loader = None
            if not parent_loader:
                self._log("parent ClassLoader not resolved")
                return

            byte_buffer = find_class("java.nio.ByteBuffer")
            in_memory_loader = find_class("dalvik.system.InMemoryDexClassLoader")
            if in_memory_loader and byte_buffer:
                try:
                    self.loader = in_memory_loader(byte_buffer.wrap(dex_bytes), parent_loader)
                    self.clazz = self.loader.loadClass(self.entry_class)
                except Exception as exc:
                    self._log(f"InMemoryDexClassLoader failed: {exc}")
                    self.clazz = None
                    self.loader = None

            if self.clazz is None:
                self._log("entry class not loaded")
                return

            self._invoke("load", SIG_LOAD, (parent_loader,))
            self.loaded = True
        except Exception as exc:
            try:
                self._invoke("unload", SIG_UNLOAD, ())
            except Exception:
                pass
            self.loaded = False
            self.clazz = None
            self.loader = None
            self._method_cache.clear()
            self._instance_clazz = None
            self._instance_target = None
            self._log(f"load failed: {exc}")

    def unload(self) -> None:
        if self.clazz is not None and self.loaded:
            try:
                self._invoke("unload", SIG_UNLOAD, ())
            except Exception:
                pass
        self.loaded = False
        self.clazz = None
        self.loader = None
        self._method_cache.clear()
        self._instance_clazz = None
        self._instance_target = None

    def is_loaded(self) -> bool:
        return self.loaded and self.clazz is not None

    def set_heatmap(
        self,
        dialog_id: int,
        login: str,
        cols: int,
        levels: str,
        total: int,
        palette: str,
        caption: str = "",
        start: str = "",
        view: str = VIEW_AUTO,
    ) -> None:
        if not self.is_loaded():
            self._log_once("set-skip", "set_heatmap skipped: not loaded")
            return
        try:
            self._invoke(
                "setHeatmap",
                SIG_SET_HEATMAP,
                (
                    str(dialog_id),
                    str(login),
                    str(cols),
                    str(levels),
                    str(total),
                    str(palette),
                    str(caption),
                    str(start),
                    str(view),
                ),
            )
        except Exception as exc:
            self._fail("setHeatmap", exc)

    def clear_heatmap(self, dialog_id: int) -> None:
        if not self.is_loaded():
            return
        try:
            self._invoke("clearHeatmap", SIG_CLEAR_HEATMAP, (str(dialog_id),))
        except Exception as exc:
            self._fail("clearHeatmap", exc)

    def set_view_mode(self, gh_view: str, wk_view: str | None = None) -> None:
        if not self.is_loaded():
            return
        if wk_view is None:
            wk_view = gh_view
        try:
            self._invoke("setViewMode", SIG_SET_VIEW_MODE, (str(gh_view), str(wk_view)))
        except Exception as exc:
            self._fail("setViewMode", exc)

    def set_wakatime(
        self,
        dialog_id: int,
        login: str,
        total_text: str,
        daily_text: str,
        langs: str,
        cols: int = 0,
        levels: str = "",
        start: str = "",
        palette: str = "",
        view: str = VIEW_AUTO,
        waka_id: str = "",
    ) -> None:
        if not self.is_loaded():
            self._log_once("set-waka-skip", "set_wakatime skipped: not loaded")
            return
        try:
            self._invoke(
                "setWakatime",
                SIG_SET_WAKATIME,
                (
                    str(dialog_id),
                    str(login),
                    str(total_text),
                    str(daily_text),
                    str(langs),
                    str(cols),
                    str(levels),
                    str(start),
                    str(palette),
                    str(view),
                    str(waka_id),
                ),
            )
        except Exception as exc:
            self._fail("setWakatime", exc)

    def clear_wakatime(self, dialog_id: int) -> None:
        if not self.is_loaded():
            return
        try:
            self._invoke("clearWakatime", SIG_CLEAR_WAKATIME, (str(dialog_id),))
        except Exception as exc:
            self._fail("clearWakatime", exc)

    def set_card_order(self, order: str) -> None:
        if not self.is_loaded():
            return
        try:
            self._invoke("setCardOrder", SIG_SET_CARD_ORDER, (str(order),))
        except Exception as exc:
            self._fail("setCardOrder", exc)

    def set_profile_prefs(
        self,
        dialog_id: int,
        card_order: str,
        waka_display: str,
        gh_view: str = VIEW_AUTO,
        wk_view: str = VIEW_AUTO,
        gh_palette: str = "theme",
        wk_palette: str = "theme",
    ) -> None:
        if not self.is_loaded():
            return
        try:
            self._invoke(
                "setProfilePrefs",
                SIG_SET_PROFILE_PREFS,
                (
                    str(dialog_id),
                    str(card_order),
                    str(waka_display),
                    str(gh_view),
                    str(wk_view),
                    str(gh_palette),
                    str(wk_palette),
                ),
            )
        except Exception as exc:
            self._fail("setProfilePrefs", exc)

    def clear_profile_prefs(self, dialog_id: int) -> None:
        if not self.is_loaded():
            return
        try:
            self._invoke("clearProfilePrefs", SIG_CLEAR_PROFILE_PREFS, (str(dialog_id),))
        except Exception as exc:
            self._fail("clearProfilePrefs", exc)

    def set_edit_listener(self, listener: Any) -> None:
        """listener — java.lang.Runnable (например, android_utils.R)."""
        if not self.is_loaded():
            self._log_once("edit-skip", "set_edit_listener skipped: not loaded")
            return
        if listener is None:
            # None -> null varargs в Method.invoke: «Wrong number of arguments; expected 1, got 0».
            self._log_once("edit-none", "set_edit_listener skipped: no listener")
            return
        try:
            self._invoke("setEditListener", SIG_SET_EDIT_LISTENER, (listener,))
        except Exception as exc:
            self._fail("setEditListener", exc)

    def set_service_icon(self, name: str, bitmap: Any) -> None:
        """Иконка сервиса для заголовка карточки: Bitmap сыплется в DEX как есть."""
        if not self.is_loaded():
            return
        if bitmap is None:
            return
        try:
            self._invoke("setServiceIcon", SIG_SET_SERVICE_ICON, (str(name), bitmap))
        except Exception as exc:
            self._fail("setServiceIcon", exc)

    def get_edit_target(self) -> tuple[int, str]:
        if not self.is_loaded():
            return 0, ""
        try:
            raw = str(self._invoke("getEditTarget", SIG_GET_EDIT_TARGET, ()) or "")
            did_str, _, kind = raw.partition("|")
            return int(did_str or 0), kind
        except Exception as exc:
            self._fail("getEditTarget", exc)
            return 0, ""

    def get_edit_anchor(self) -> Any:
        """View зажатой карточки (android.view.View) или None."""
        if not self.is_loaded():
            return None
        try:
            return self._invoke("getEditAnchor", SIG_GET_EDIT_ANCHOR, ())
        except Exception as exc:
            self._fail("getEditAnchor", exc)
            return None

    def _resolve(self, method_name: str, signature: tuple[str, ...]) -> Any:
        cache_key = (method_name, signature)
        cached = self._method_cache.get(cache_key)
        if cached is not None:
            return cached

        candidates = []
        for method in self.clazz.getDeclaredMethods():
            if str(method.getName()) != method_name:
                continue
            types = tuple(str(pt.getName()) for pt in method.getParameterTypes())
            candidates.append(types)
            if types == signature:
                method.setAccessible(True)
                self._method_cache[cache_key] = method
                return method

        self._log(f"resolve {method_name}{list(signature)} FAILED, candidates={candidates}")
        raise RuntimeError(f"method not found: {method_name}{signature}")

    def _invoke(self, method_name: str, signature: tuple[str, ...], args: tuple[Any, ...]) -> Any:
        if self.clazz is None:
            raise RuntimeError("DEX class is not loaded")

        method = self._resolve(method_name, signature)

        converted = []
        for index, arg in enumerate(args):
            type_name = signature[index]
            if type_name == "java.lang.String":
                converted.append(str(arg))
            else:
                converted.append(arg)

        if self._instance_clazz is not self.clazz:
            target = None
            try:
                target = self.clazz.getField("INSTANCE").get(None)
            except Exception:
                pass
            self._instance_target = target
            self._instance_clazz = self.clazz
        return method.invoke(self._instance_target, *converted)


dex_bridge = NativeBridge(ENTRY_CLASS)
