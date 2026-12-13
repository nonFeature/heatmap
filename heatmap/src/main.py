import threading
import time
from collections.abc import Callable
from typing import Any
from urllib.parse import urlsplit

import client_utils
from android_utils import run_on_ui_thread
from base_plugin import BasePlugin
from client_utils import get_last_fragment
from hook_utils import find_class, get_private_field
from org.telegram.messenger.browser import Browser
from ui.bulletin import BulletinHelper

from .features.account_switch import register_account_switch
from .features.profile_heatmap import register_profile_heatmap
from .methods import get_system_language, t
from .ui.settings import Keys, PendingLink, get_settings_list, palette_modes
from .ui.settings_header import register_settings_header
from .ui.tos import show_tos
from .utils.dex_utils import (
    CARD_ORDERS,
    PALETTES,
    VIEW_DEFAULT,
    VIEW_DEFAULT_INDEX,
    VIEW_MODES,
    WAKA_DISPLAY_MODES,
    describe_res_layout,
    dex_bridge,
    load_svg_bitmap,
)
from .utils.github import clean_display_name, clean_login, fetch_contributions
from .utils.inline import INLINE_BOT, RESOLVE_MISS_TTL, RESOLVE_TTL, Cache, ask, parse_answer, parse_info
from .utils.log_utils import log_event, log_once
from .utils.plural import plural_index
from .utils.store import HeatmapStore
from .utils.wakatime import WakatimeProfileError, clean_waka_id, fetch_wakatime_stats, langs_string

REFRESH_INTERVAL = 600
ROWS = 7
NO_DAY = "."
LINK_POLL_INTERVAL = 5.0
LINK_POLL_TIMEOUT = 15 * 60
FAIL_BACKOFF = 600
PREFS_SYNC_DELAY = 3.0

__id__ = "heatmap"
__name__ = "Heatmap"
__sdk_version__ = ">=1.4.5.0"
try:
    from elyx import metainfo as _metainfo

    __version__ = str(_metainfo.get("version", "0.13"))
    __icon__ = str(_metainfo.get("icon", "nonPlugins/4"))
except Exception:
    __version__ = "0.13"
    __icon__ = "nonPlugins/4"


def _nonce() -> str:
    return str(int(time.time() * 1000))


_WAKA_TOTAL_KEYS = {
    "all_time": "waka_total_all_time",
    "last_6_months": "waka_total_6m",
    "last_30_days": "waka_total_30d",
    "last_7_days": "waka_total_7d",
}


def _fmt_hours(value: float) -> str:
    if value >= 100:
        return f"{round(value):,d}".replace(",", " ")
    if value >= 10:
        return str(round(value))
    return f"{round(value, 1):.1f}".replace(".", ",")


def is_user_profile(dialog_id: int, user: Any) -> bool:
    if dialog_id <= 0 or user is None:
        return False
    if getattr(user, "bot", False) or getattr(user, "deleted", False):
        return False
    return True


def serialize_prefs(config: "HeatmapConfig") -> str:
    return (
        f"order={config.card_order};waka={config.waka_display}"
        f";gh_view={config.gh_view};wk_view={config.waka_view}"
        f";gh_palette={config.gh_palette};wk_palette={config.wk_palette}"
    )


def parse_prefs(spec: str) -> dict[str, Any]:
    out: dict[str, Any] = {}
    for part in str(spec or "").split(";"):
        if "=" not in part:
            continue
        k, v = part.split("=", 1)
        k = k.strip().lower()
        v = v.strip().lower()
        if k == "order" and v in CARD_ORDERS:
            out["card_order"] = v
        elif k == "waka" and v in WAKA_DISPLAY_MODES:
            out["waka_display"] = v
        elif k == "gh_view" and (v in VIEW_MODES or v == "auto"):
            out["gh_view"] = VIEW_DEFAULT if v == "auto" else v
        elif k == "wk_view" and (v in VIEW_MODES or v == "auto"):
            out["waka_view"] = VIEW_DEFAULT if v == "auto" else v
        elif k == "gh_palette" and v in PALETTES:
            out["gh_palette"] = v
        elif k == "wk_palette" and v in PALETTES:
            out["wk_palette"] = v
    return out


class HeatmapConfig:
    __slots__ = ("bot", "card_order", "gh_palette", "gh_view", "tos_accepted", "waka_display", "waka_view", "wk_palette")

    def __init__(self) -> None:
        self.bot: str = INLINE_BOT
        self.tos_accepted: bool = False
        self.gh_view: str = VIEW_DEFAULT
        self.waka_view: str = VIEW_DEFAULT
        self.card_order: str = CARD_ORDERS[0]
        self.waka_display: str = WAKA_DISPLAY_MODES[0]
        self.gh_palette: str = PALETTES[0]
        self.wk_palette: str = PALETTES[0]


class GitHubHeatmapPlugin(BasePlugin):
    pending_link: PendingLink | None = None
    _link_url: bytearray | None = None

    def __init__(self) -> None:
        super().__init__()
        self.config = HeatmapConfig()
        self.store = HeatmapStore()
        self._state_lock = threading.Lock()
        self.inflight: set[str] = set()
        self.pending: dict[str, set[int]] = {}
        self.last_dialog_id = 0
        self._refresh_lock = threading.Lock()
        self._refresh_stop: threading.Event | None = None
        self._refresh_login: str | None = None
        self._refresh_dialog = 0
        self.lookup = Cache()
        self.waka_lookup = Cache()
        self.prefs_lookup = Cache()
        self.info_inflight: set[int] = set()
        self._prefs_sync_lock = threading.Lock()
        self._prefs_sync_seq = 0
        self._prefs_sync_timer: Any = None
        self._prefs_sync_account: int | None = None
        self._prefs_sync_user_id = 0
        self._prefs_sync_dirty = False
        self._waka_stats: dict[str, dict] = {}
        self.waka_stats_inflight: set[str] = set()
        self.waka_pending: dict[str, set[int]] = {}
        self._gh_failed: dict[str, float] = {}
        self._waka_failed: dict[str, float] = {}
        self._link_stop: threading.Event | None = None

        self._tos_dialog: Any = None
        self._last_username: str | None = None
        self._usernames: dict[int, str] = {}
        self._accounts: dict[int, int | None] = {}
        self._generation = 0
        self._alive = False
        self._activated = False
        self._active_account: int | None = None
        self._active_user_id = 0
        self._switch_prepared_for: int | None = None

    def _migrate_view_modes(self) -> None:
        # Separate keys make migration safe to retry if one write fails.
        for key, old_key in ((Keys.gh_view, "gh_view"), (Keys.waka_view, "waka_view")):
            if self.get_setting(key, None) is not None:
                continue
            old_value = self.get_setting(old_key, None)
            if old_value is None:
                continue
            try:
                old = int(old_value)
            except (TypeError, ValueError):
                old = 0
            index = {0: VIEW_DEFAULT_INDEX, 1: 0, 2: 2, 3: 1}.get(old, VIEW_DEFAULT_INDEX)
            self.set_setting(key, index, reload_settings=False)

    def _mode_from_setting(self, key: str, modes: tuple[str, ...]) -> str:
        default = VIEW_DEFAULT_INDEX if modes is VIEW_MODES else 0
        try:
            index = int(self.get_setting(key, default))
        except (TypeError, ValueError):
            index = default
        if not 0 <= index < len(modes):
            index = default
        return modes[index]

    def refresh_config(self) -> None:
        self._migrate_view_modes()
        self.config.bot = INLINE_BOT
        self.config.tos_accepted = bool(self.get_setting(Keys.tos_accepted, False))
        self.config.gh_view = self._mode_from_setting(Keys.gh_view, VIEW_MODES)
        self.config.waka_view = self._mode_from_setting(Keys.waka_view, VIEW_MODES)
        self.config.card_order = self._mode_from_setting(Keys.card_order, CARD_ORDERS)
        self.config.waka_display = self._mode_from_setting(Keys.waka_display, WAKA_DISPLAY_MODES)
        self.config.gh_palette = self._mode_from_setting(Keys.gh_palette, PALETTES)
        self.config.wk_palette = self._mode_from_setting(Keys.wk_palette, PALETTES)

    def _palette_spec(self, service: str) -> str:
        palette = self.config.gh_palette if service == "gh" else self.config.wk_palette
        return f"service:{service}" if palette == "service" else palette

    def _rerender(self) -> None:
        if not self._alive:
            return
        with self._state_lock:
            dialog_id = self.last_dialog_id
            username = self._last_username
            account = self._accounts.get(dialog_id)
        if dialog_id and username is not None:
            self._apply_profile(dialog_id, username, account=account, make_current=True)

    def _apply_appearance(self) -> None:
        if not self._alive:
            return
        dex_bridge.set_card_order(self.config.card_order)
        dex_bridge.set_view_mode(self.config.gh_view, self.config.waka_view)
        my_id = self._current_user_id()
        if my_id > 0:
            dex_bridge.set_profile_prefs(
                my_id,
                self.config.card_order,
                self.config.waka_display,
                self.config.gh_view,
                self.config.waka_view,
                self.config.gh_palette,
                self.config.wk_palette,
            )

    def _refresh_style(self) -> None:
        self._apply_appearance()
        self._rerender()

    def _make_runnable(self, fn: Any) -> Any:
        try:
            from android_utils import R

            return R(fn)
        except Exception:
            pass
        try:
            from java import dynamic_proxy
            from java.lang import Runnable

            @dynamic_proxy(Runnable)
            class _FnRunnable:
                def run(self) -> None:
                    fn()

            return _FnRunnable()
        except Exception as exc:
            log_once(self, "runnable", str(exc))
            return None

    def _make_edit_listener(self) -> Any:
        return self._make_runnable(self._show_edit_dialog)

    def _drawable_id(self, name: str) -> int:
        if not name:
            return 0
        try:
            cls = getattr(self, "_drawable_cls", None)
            if cls is None:
                cls = find_class("org.telegram.messenger.R$drawable")
                self._drawable_cls = cls
            if cls is None:
                return 0
            return int(getattr(cls, name, 0) or 0)
        except Exception:
            return 0

    def _configure_options(self, opts: Any, anchor: Any = None) -> None:
        if anchor is not None:
            try:
                fragment = get_last_fragment()
                list_view = get_private_field(fragment, "listView") if fragment is not None else None
                if list_view is not None:
                    opts.setScrimViewBackground(list_view.getClipBackground(anchor))
            except Exception:
                pass
        try:
            opts.setLongPressSelectionEnabled(False)
        except Exception:
            pass

    def _create_options(self, anchor: Any) -> Any:
        if anchor is None:
            return None
        fragment = get_last_fragment()
        options_cls = find_class("org.telegram.ui.Components.ItemOptions")
        if fragment is None or options_cls is None:
            return None
        try:
            # The four-argument overload is unambiguous to Chaquopy.  The
            # three-argument overload competes with the ViewGroup overload on
            # some client builds and can silently create a non-swipeback root.
            opts = options_cls.makeOptions(fragment, anchor, True, False)
        except Exception:
            opts = options_cls.makeOptions(fragment, anchor, True)
        if opts is not None:
            self._configure_options(opts, anchor)
        return opts

    def _add_options_items(self, opts: Any, items: list, checked_items: list[Any] | None = None) -> bool:
        for item in items:
            if item is None:
                opts.addGap()
                continue
            icon_name, label, callback, checked = item
            runnable = self._make_runnable(callback)
            if runnable is None:
                return False
            if checked is not None:
                opts.addChecked(checked, label, runnable)
                if checked_items is not None:
                    try:
                        layout = opts.getLinearLayout()
                        checked_items.append(layout.getChildAt(layout.getChildCount() - 1))
                    except Exception:
                        checked_items.append(None)
                continue
            icon = self._drawable_id(icon_name)
            if icon:
                opts.add(icon, label, runnable)
            else:
                opts.add(label, runnable)
        return True

    @staticmethod
    def _move_checked_option(checked_items: list[Any], selected_index: int) -> None:
        for index, item in enumerate(checked_items):
            if item is None:
                continue
            try:
                item.setChecked(index == selected_index)
            except Exception:
                pass

    def _show_options(self, anchor: Any, items: list) -> bool:
        try:
            opts = self._create_options(anchor)
            if opts is None or not self._add_options_items(opts, items):
                return False
            opts.show()
            return True
        except Exception as exc:
            log_once(self, "options", str(exc))
            return False

    def _make_option_swipeback(self, root: Any, options: list, key: str) -> Any:
        child = root.makeSwipeback()
        child.add(
            self._drawable_id("msg_arrow_back"),
            t("edit_back"),
            self._make_runnable(root.closeSwipeback),
        )
        child.addGap()
        current = self._current_option(options, key)
        checked_items: list[Any] = []

        def apply_option(value: Any, index: int) -> None:
            if self._edit_apply(key, value):
                self._move_checked_option(checked_items, index)

        option_items = []
        for index, (label, value) in enumerate(options):

            def callback(value=value, index=index):
                return apply_option(value, index)

            option_items.append(("", label, callback, index == current))
        if not self._add_options_items(child, option_items, checked_items):
            return None
        return child

    def _supports_swipeback(self, root: Any) -> bool:
        try:
            enabled = getattr(root, "swipeback", None)
            if enabled is False:
                return False
            layout = get_private_field(root, "lastLayout")
            if layout is not None and layout.getSwipeBack() is None:
                return False
        except Exception:
            pass
        return True

    def _current_option(self, options: list, key: str) -> int:
        try:
            default = VIEW_DEFAULT_INDEX if key in (Keys.gh_view, Keys.waka_view) else 0
            raw = self.get_setting(key, default)
            values = [value for _, value in options]
            return values.index(raw) if raw in values else -1
        except Exception:
            return -1

    def _show_edit_dialog(self) -> None:
        def go() -> None:
            try:
                target_id, kind = dex_bridge.get_edit_target()
                if target_id <= 0:
                    with self._state_lock:
                        target_id = self.last_dialog_id
                my_id = self._current_user_id()
                is_own = target_id > 0 and my_id > 0 and target_id == my_id
                anchor = dex_bridge.get_edit_anchor()
                if not is_own:
                    self._card_menu(target_id, kind, anchor=anchor)
                    return
                root = self._create_options(anchor)
                if root is None:
                    return
                self._edit_popup = root

                submenus: dict[str, Any] = {}

                def open_option(options: list, key: str) -> None:
                    try:
                        if not self._supports_swipeback(root):
                            self._show_options(
                                anchor,
                                [
                                    ("", label, lambda value=value: self._edit_apply(key, value), index == self._current_option(options, key))
                                    for index, (label, value) in enumerate(options)
                                ],
                            )
                            return
                        child = submenus.get(key)
                        if child is None:
                            try:
                                child = self._make_option_swipeback(root, options, key)
                            except Exception:
                                try:
                                    root.dismiss()
                                except Exception:
                                    pass
                                self._show_options(
                                    anchor,
                                    [
                                        ("", label, lambda value=value: self._edit_apply(key, value), index == self._current_option(options, key))
                                        for index, (label, value) in enumerate(options)
                                    ],
                                )
                                return
                            if child is None:
                                return
                            submenus[key] = child
                        root.openSwipeback(child)
                    except Exception as exc:
                        log_event(self, "edit", f"submenu failed {exc!r}")

                bound = bool(str(self.get_setting(Keys.bound_login, "") or "").strip())
                waka_bound = bool(str(self.get_setting(Keys.waka_bound, "") or "").strip())
                waka_heatmap_on = self._mode_from_setting(Keys.waka_display, WAKA_DISPLAY_MODES) != "stats"
                view_opts = [(t(f"view_{mode}"), i) for i, mode in enumerate(VIEW_MODES)]
                menu: list[tuple[str, str, Any] | None] = []
                if bound:
                    menu.append(("", t("edit_gh_view"), lambda: open_option(view_opts, Keys.gh_view)))
                if waka_bound and waka_heatmap_on:
                    menu.append(("", t("edit_waka_view"), lambda: open_option(view_opts, Keys.waka_view)))
                modes = palette_modes(self)
                palette_opts = [(t(f"palette_{m}"), PALETTES.index(m)) for m in modes]
                if menu and (bound or (waka_bound and waka_heatmap_on)):
                    menu.append(None)
                if bound:
                    menu.append(("", t("edit_palette_gh"), lambda: open_option(palette_opts, Keys.gh_palette)))
                if waka_bound and waka_heatmap_on:
                    menu.append(("", t("edit_palette_wk"), lambda: open_option(palette_opts, Keys.wk_palette)))
                if menu and waka_bound:
                    menu.append(None)
                if bound and waka_bound:
                    order_opts = [(t("order_github_first"), 0), (t("order_wakatime_first"), 1)]
                    menu.append(("", t("edit_order"), lambda: open_option(order_opts, Keys.card_order)))
                if waka_bound:
                    waka_opts = [(t(f"waka_display_{m}"), i) for i, m in enumerate(WAKA_DISPLAY_MODES)]
                    menu.append(("", t("edit_waka_display"), lambda: open_option(waka_opts, Keys.waka_display)))
                if not bound:
                    if menu:
                        menu.append(None)
                    menu.append(("msg_link2", f"{t('link_action')} · GitHub", self.link_github))
                if menu:
                    menu.append(None)
                if self.get_setting(Keys.prefs_customized, False):
                    menu.append(("", t("edit_reset"), self.reset_appearance))
                menu.append(("msg_retry", t("refresh_action"), self.force_refresh))
                root_items = [None if item is None else (*item, None) for item in menu]
                if not self._add_options_items(root, root_items):
                    return
                root.show()

            except Exception as exc:
                log_event(self, "edit", f"dialog failed {exc!r}")

        run_on_ui_thread(go)

    def _view_choice(self, key: str) -> None:
        self._choose_option([(t(f"view_{mode}"), i) for i, mode in enumerate(VIEW_MODES)], key)

    def _copy_and_toast(self, value: str) -> None:
        self._copy_text(value)
        self._toast(t("card_copied"), error=False)

    def _open_card_url(self, url: str) -> None:
        try:
            context = self._ui_context()
            if context is not None:
                Browser.openUrl(context, url)
                return
        except Exception:
            pass
        self._open_url(url)

    def _card_menu(self, target_id: int, kind: str, anchor: Any = None) -> None:
        if target_id <= 0:
            return
        if kind == "wakatime":
            waka_id = self.waka_lookup.get(target_id)
            if not isinstance(waka_id, str) or not waka_id:
                return
            waka_data = self.store.waka_data(clean_waka_id(waka_id))
            handle = str((waka_data or {}).get("username") or "").strip().lstrip("@")
            copy_value = handle or waka_id
            url = f"https://wakatime.com/@{handle or clean_waka_id(waka_id)}"
            open_label = t("card_open_waka")
        else:
            raw_login = self.lookup.get(target_id)
            handle = clean_login(raw_login) if isinstance(raw_login, str) else ""
            if not handle:
                return
            copy_value = handle
            url = f"https://github.com/{handle}"
            open_label = t("card_open_github")

        menu: list[tuple[str, str, Any]] = [
            ("msg_openin", open_label, lambda: self._open_card_url(url)),
            ("msg_link2", t("card_copy_url"), lambda: self._copy_and_toast(url)),
            ("msg_copy", t("card_copy_login"), lambda: self._copy_and_toast(copy_value)),
            ("msg_retry", t("refresh_action"), lambda: self.force_refresh(target_id)),
        ]
        self._show_options(anchor, [(icon, label, fn, None) for icon, label, fn in menu])

    def _choose_option(self, options: list, key: str) -> None:

        def go() -> None:
            try:
                current = -1
                try:
                    default = VIEW_DEFAULT_INDEX if key in (Keys.gh_view, Keys.waka_view) else 0
                    raw = self.get_setting(key, default)
                    values = [value for _, value in options]
                    current = values.index(raw) if raw in values else -1
                except Exception:
                    pass
                anchor = dex_bridge.get_edit_anchor()
                items: list[tuple[str, str, Any, bool | None] | None] = [
                    ("msg_arrow_back", t("edit_back"), lambda: run_on_ui_thread(self._show_edit_dialog, delay=150), None),
                    None,
                ]
                items.extend(("", label, lambda value=value: self._edit_apply(key, value), idx == current) for idx, (label, value) in enumerate(options))
                self._show_options(anchor, items)
            except Exception as exc:
                log_event(self, "edit", f"dialog failed {exc!r}")

        run_on_ui_thread(go)

    def _edit_apply(self, key: str, value: Any) -> bool:
        try:
            self.set_setting(key, value, reload_settings=False)
            self.set_setting(Keys.prefs_customized, True, reload_settings=False)
        except Exception as exc:
            log_once(self, "edit-apply", str(exc))
            return False
        self.refresh_config()
        self._refresh_style()
        self._schedule_prefs_sync()
        if key == Keys.waka_display:
            popup = getattr(self, "_edit_popup", None)
            self._edit_popup = None
            try:
                if popup is not None:
                    popup.dismiss()
            except Exception:
                pass
            run_on_ui_thread(self._show_edit_dialog, delay=150)
        return True

    def _generation_ok(self, generation: int) -> bool:
        return self._alive and generation == self._generation

    @staticmethod
    def _binding_value(entry: dict, key: str) -> tuple[Any, bool]:
        try:
            stamp = float(entry.get(key + "_ts", 0) or 0)
        except (TypeError, ValueError):
            return None, False
        if stamp <= 0:
            return None, False
        value = entry.get(key) or None
        ttl = RESOLVE_TTL if value else RESOLVE_MISS_TTL
        if time.time() - stamp > ttl:
            return None, False
        return value, True

    def _apply_prefs_spec(self, dialog_id: int, spec: str | None) -> None:
        if isinstance(spec, str) and spec:
            parsed = parse_prefs(spec)
            if parsed:
                dex_bridge.set_profile_prefs(
                    dialog_id,
                    parsed.get("card_order", CARD_ORDERS[0]),
                    parsed.get("waka_display", WAKA_DISPLAY_MODES[0]),
                    parsed.get("gh_view", VIEW_DEFAULT),
                    parsed.get("waka_view", VIEW_DEFAULT),
                    parsed.get("gh_palette", PALETTES[0]),
                    parsed.get("wk_palette", PALETTES[0]),
                )
                return
        dex_bridge.clear_profile_prefs(dialog_id)

    def _ensure_profile_info(self, dialog_id: int, account: int | None = None) -> None:
        if not self._alive or not self.config.tos_accepted or dialog_id <= 0:
            return
        if account is None:
            account = self._active_account
        if account is None:
            account = self._current_account()
        own = dialog_id == self._safe_current_user_id(account)
        need_gh = self.lookup.get(dialog_id) is False
        need_wk = self.waka_lookup.get(dialog_id) is False
        need_prefs = self.prefs_lookup.get(dialog_id) is False
        if own:
            if need_gh:
                bound = clean_login(str(self.get_setting(Keys.bound_login, "") or ""))
                if bound:
                    self.lookup.put(dialog_id, bound)
                    need_gh = False
            if need_wk:
                waka = clean_waka_id(str(self.get_setting(Keys.waka_bound, "") or ""))
                if waka:
                    self.waka_lookup.put(dialog_id, waka)
                    need_wk = False
            dex_bridge.set_profile_prefs(
                dialog_id,
                self.config.card_order,
                self.config.waka_display,
                self.config.gh_view,
                self.config.waka_view,
                self.config.gh_palette,
                self.config.wk_palette,
            )
            if bool(self.get_setting(Keys.prefs_customized, False)):
                need_prefs = False
        if need_gh or need_wk or need_prefs:
            entry = self.store.binding(dialog_id)
            if entry is not None:
                if need_gh:
                    value, ok = self._binding_value(entry, "gh")
                    if ok:
                        self.lookup.put(dialog_id, value)
                        need_gh = False
                if need_wk:
                    value, ok = self._binding_value(entry, "wk")
                    if ok:
                        self.waka_lookup.put(dialog_id, value)
                        need_wk = False
                if need_prefs:
                    value, ok = self._binding_value(entry, "prefs")
                    if ok:
                        self.prefs_lookup.put(dialog_id, value)
                        self._apply_prefs_spec(dialog_id, value)
                        need_prefs = False
        if not (need_gh or need_wk or need_prefs):
            return
        with self._state_lock:
            if dialog_id in self.info_inflight:
                return
            self.info_inflight.add(dialog_id)
            if account is None:
                account = self._accounts.get(dialog_id)
        generation = self._generation

        def work() -> None:
            answer = ""
            try:
                answer = ask(self.config.bot, f"u {dialog_id} {_nonce()}", account=account)
            except Exception as exc:
                log_once(self, "info-lookup", str(exc))
            finally:
                with self._state_lock:
                    self.info_inflight.discard(dialog_id)
            if not self._generation_ok(generation):
                return
            kind = parse_answer(answer)[0]
            if kind == "pending":
                return
            if kind == "none":
                self.lookup.put(dialog_id, None)
                self.waka_lookup.put(dialog_id, None)
                self.prefs_lookup.put(dialog_id, None)
                run_on_ui_thread(
                    lambda: self._apply_remote_account_config_if_current(
                        generation,
                        int(account) if account is not None else self._current_account(),
                        dialog_id,
                        None,
                        None,
                        None,
                    )
                )
                return
            result = parse_info(answer)
            if kind != "info" or result is None:
                log_once(self, "info-lookup", f"kind={kind}")
                return
            gh_login = clean_login(result[0]) or None
            waka_id = clean_waka_id(result[1]) or None
            prefs = result[2] if isinstance(result[2], str) and result[2] else None
            self.lookup.put(dialog_id, gh_login)
            self.waka_lookup.put(dialog_id, waka_id)
            self.prefs_lookup.put(dialog_id, prefs)
            if kind == "info":
                self.store.remember_binding(dialog_id, gh=gh_login, wk=waka_id, prefs=prefs)
                if own:
                    if gh_login and not clean_login(str(self.get_setting(Keys.bound_login, "") or "")):
                        self._set_bound(gh_login)
                    if waka_id and not clean_waka_id(str(self.get_setting(Keys.waka_bound, "") or "")):
                        self._set_waka_bound(waka_id)
            if prefs:
                parsed = parse_prefs(prefs)
                if parsed:
                    run_on_ui_thread(lambda: self._apply_remote_prefs(dialog_id, parsed, generation))
            if gh_login or waka_id:
                with self._state_lock:
                    is_current = dialog_id == self.last_dialog_id
                    known_username = self._usernames.get(dialog_id)
                    known_account = self._accounts.get(dialog_id, account)
                if is_current:
                    run_on_ui_thread(self._rerender)
                elif known_username is not None:
                    run_on_ui_thread(
                        lambda did=dialog_id, uname=known_username, acc=known_account: self._apply_profile(
                            did,
                            uname,
                            account=acc,
                            make_current=False,
                        )
                    )

        threading.Thread(target=work, daemon=True).start()

    def _apply_remote_prefs(self, dialog_id: int, parsed: dict[str, Any], generation: int) -> None:
        if not self._generation_ok(generation):
            return
        if dialog_id == self._current_user_id() and not bool(self.get_setting(Keys.prefs_customized, False)):
            self._restore_own_prefs(parsed)
            return
        dex_bridge.set_profile_prefs(
            dialog_id,
            parsed.get("card_order", CARD_ORDERS[0]),
            parsed.get("waka_display", WAKA_DISPLAY_MODES[0]),
            parsed.get("gh_view", VIEW_DEFAULT),
            parsed.get("waka_view", VIEW_DEFAULT),
            parsed.get("gh_palette", PALETTES[0]),
            parsed.get("wk_palette", PALETTES[0]),
        )
        with self._state_lock:
            is_current = dialog_id == self.last_dialog_id
        if is_current:
            self._rerender()

    def _restore_own_prefs(self, parsed: dict[str, Any]) -> None:
        try:
            if "card_order" in parsed:
                self.set_setting(Keys.card_order, CARD_ORDERS.index(parsed["card_order"]), reload_settings=False)
            if "waka_display" in parsed:
                self.set_setting(Keys.waka_display, WAKA_DISPLAY_MODES.index(parsed["waka_display"]), reload_settings=False)
            if "gh_view" in parsed:
                self.set_setting(Keys.gh_view, VIEW_MODES.index(parsed["gh_view"]), reload_settings=False)
            if "waka_view" in parsed:
                self.set_setting(Keys.waka_view, VIEW_MODES.index(parsed["waka_view"]), reload_settings=False)
            if "gh_palette" in parsed:
                self.set_setting(Keys.gh_palette, PALETTES.index(parsed["gh_palette"]), reload_settings=False)
            if "wk_palette" in parsed:
                self.set_setting(Keys.wk_palette, PALETTES.index(parsed["wk_palette"]), reload_settings=False)
            self.set_setting(Keys.prefs_customized, True, reload_settings=True)
        except Exception as exc:
            log_once(self, "prefs-restore", str(exc))
            return
        self.refresh_config()
        self._refresh_style()

    def _schedule_prefs_sync(self) -> None:
        if not self._alive or not self.config.tos_accepted:
            return
        generation = self._generation
        spec = serialize_prefs(self.config)
        account = self._active_account
        if account is None:
            account = self._current_account()
        user_id = self._active_user_id or self._safe_current_user_id(account)
        with self._prefs_sync_lock:
            self._prefs_sync_seq += 1
            seq = self._prefs_sync_seq
            previous = self._prefs_sync_timer
            if previous is not None:
                try:
                    previous.cancel()
                except Exception:
                    pass
            self._prefs_sync_account = account
            self._prefs_sync_user_id = user_id
            self._prefs_sync_dirty = True

            def callback() -> None:
                self._sync_prefs_worker(generation, seq, spec, account, user_id)

            try:
                timer = threading.Timer(PREFS_SYNC_DELAY, callback)
            except TypeError:
                timer = threading.Thread(target=callback, args=(), daemon=True)
            timer.daemon = True
            self._prefs_sync_timer = timer
        timer.start()

    def _sync_prefs_worker(
        self,
        generation: int,
        seq: int,
        spec: str,
        account: int | None = None,
        user_id: int = 0,
        force: bool = False,
    ) -> None:
        if account is None:
            account = self._current_account()
        if user_id <= 0:
            user_id = self._safe_current_user_id(account)
        if (not self._alive if force else not self._generation_ok(generation)) or not self.config.tos_accepted:
            return
        with self._prefs_sync_lock:
            if not force and seq != self._prefs_sync_seq:
                return
        if not force:
            if account != self._current_account() or user_id != self._safe_current_user_id(account):
                return
        try:
            kind, value, _ = parse_answer(self._ask_for_account(f"p {spec} {_nonce()}", account))
        except Exception as exc:
            log_event(self, "prefs-sync", f"FAILED: {type(exc).__name__} {exc}")
            return
        if not force and not self._generation_ok(generation):
            return
        with self._prefs_sync_lock:
            if seq != self._prefs_sync_seq and not force:
                return
        if kind == "prefs":
            saved = value or spec
            if user_id > 0:
                self.prefs_lookup.put(user_id, saved)
                self.store.remember_binding(user_id, prefs=saved)
            with self._prefs_sync_lock:
                if force or seq == self._prefs_sync_seq:
                    self._prefs_sync_dirty = False
        else:
            log_event(self, "prefs-sync", f"rejected: kind={kind} value={value}")

    def _cancel_prefs_sync(self, *, flush: bool = False) -> None:
        with self._prefs_sync_lock:
            timer = self._prefs_sync_timer
            self._prefs_sync_timer = None
            self._prefs_sync_seq += 1
            seq = self._prefs_sync_seq
            account = self._prefs_sync_account
            user_id = self._prefs_sync_user_id
            dirty = self._prefs_sync_dirty
        if timer is not None:
            try:
                timer.cancel()
            except Exception:
                pass
        if not flush or not dirty or not self._alive or not self.config.tos_accepted:
            return
        if account is None:
            account = self._active_account
        if user_id <= 0:
            user_id = self._active_user_id or self._safe_current_user_id(account)
        if account is None or user_id <= 0:
            return
        generation = self._generation
        spec = serialize_prefs(self.config)
        threading.Thread(
            target=self._sync_prefs_worker,
            args=(generation, seq, spec, account, user_id, True),
            daemon=True,
        ).start()

    def reset_appearance(self, *_args: Any, **_kwargs: Any) -> None:
        threading.Thread(target=self._reset_appearance_worker, daemon=True).start()

    def _reset_appearance_worker(self) -> None:
        generation = self._generation
        account = self._active_account
        user_id = self._active_user_id or self._safe_current_user_id(account)
        with self._prefs_sync_lock:
            self._prefs_sync_seq += 1
        try:
            answer = self._ask_for_account(f"p - {_nonce()}", account)
        except Exception as exc:
            log_event(self, "prefs-reset", f"ask failed {exc!r}")
            self._toast(f"{t('link_err_net')} ({exc})", error=True)
            return
        kind, value, _ = parse_answer(answer)
        if not self._generation_ok(generation):
            return
        if kind != "prefs":
            log_event(self, "prefs-reset", f"rejected: kind={kind} value={value}")
            self._toast(t("appearance_reset_err"), error=True)
            return
        try:
            for key in (
                Keys.card_order,
                Keys.waka_display,
                Keys.gh_view,
                Keys.waka_view,
                Keys.gh_palette,
                Keys.wk_palette,
            ):
                default = VIEW_DEFAULT_INDEX if key in (Keys.gh_view, Keys.waka_view) else 0
                self.set_setting(key, default, reload_settings=False)
            self.set_setting(Keys.prefs_customized, False, reload_settings=True)
        except Exception as exc:
            log_once(self, "appearance-reset", str(exc))
            self._toast(t("appearance_reset_err"), error=True)
            return
        self.refresh_config()
        my_id = user_id or self._current_user_id()
        if my_id > 0:
            self.prefs_lookup.remove(my_id)
            self.store.remember_binding(my_id, prefs="")
        run_on_ui_thread(self._refresh_style)
        self._toast(t("appearance_reset"), error=False)

    def _apply_waka_slot(self, dialog_id: int, waka_id: str) -> None:
        with self._state_lock:
            self.waka_pending.setdefault(waka_id, set()).add(dialog_id)
            stats = self._waka_stats.get(waka_id)
        if stats is None:
            stats = self.store.waka_data(waka_id)
            if stats is not None:
                with self._state_lock:
                    self._waka_stats[waka_id] = stats
        if stats is None:
            self.request_waka(waka_id)
            return
        self.push_waka(dialog_id, waka_id, stats)
        if not self.store.is_waka_fresh(stats):
            self.request_waka(waka_id)

    def push_waka(self, dialog_id: int, waka_id: str, stats: dict) -> None:
        if not self._alive:
            return
        try:
            total_hours = float(stats.get("total_seconds", 0.0)) / 3600.0
            daily_hours = float(stats.get("daily_average", 0.0)) / 3600.0
            username = clean_display_name(stats.get("username")).lstrip("@")
            display_name = clean_display_name(stats.get("display_name"))
            header_label = username or display_name
        except Exception as exc:
            log_once(self, "waka-push", str(exc))
            return
        total_range = str(stats.get("total_range") or "last_year")
        total_key = _WAKA_TOTAL_KEYS.get(total_range, "waka_total")
        total_text = t(total_key, _fmt_hours(total_hours))
        daily_text = t("waka_daily", _fmt_hours(daily_hours))
        langs = langs_string(stats.get("languages") or [])

        cols = 0
        levels = ""
        start = ""
        palette = self._palette_spec("wk")
        heatmap = stats.get("heatmap")
        if isinstance(heatmap, dict) and heatmap.get("cells") and heatmap.get("start"):
            try:
                levels = self._levels_grid(heatmap)
                cols = int(heatmap.get("cols", 0))
                start = str(heatmap.get("start", "") or "")
            except Exception as exc:
                log_once(self, "waka-grid", str(exc))
                cols, levels, start = 0, "", ""

        dex_bridge.set_wakatime(
            dialog_id,
            header_label,
            total_text,
            daily_text,
            langs,
            cols,
            levels,
            start,
            palette,
            self.config.waka_view,
            waka_id,
            display_name,
        )

    def request_waka(self, waka_id: str) -> None:
        waka_id = clean_waka_id(waka_id)
        if not waka_id:
            log_once(self, "waka-fetch", "skip invalid id")
            return
        if not self._alive:
            return
        with self._state_lock:
            if waka_id in self.waka_stats_inflight:
                return
            if time.time() - self._waka_failed.get(waka_id, 0.0) < FAIL_BACKOFF:
                return
            self.waka_stats_inflight.add(waka_id)
        generation = self._generation

        def work() -> None:
            stats = None
            try:
                stats = fetch_wakatime_stats(waka_id)
            except WakatimeProfileError:
                log_once(self, "waka-fetch", "profile is not public")
                run_on_ui_thread(lambda: self._toast(t("waka_err_profile"), error=True))
            except Exception as exc:
                log_event(self, "waka-fetch", f"FAILED: {type(exc).__name__} {exc}")
            finally:
                with self._state_lock:
                    self.waka_stats_inflight.discard(waka_id)
                    if stats is not None:
                        self._waka_stats[waka_id] = stats
                        self._waka_failed.pop(waka_id, None)
                    else:
                        self._waka_failed[waka_id] = time.time()
            if stats is not None and self._generation_ok(generation):
                self.store.remember_waka(waka_id, stats)
                run_on_ui_thread(lambda: self.on_waka_fetched(waka_id, generation))

        threading.Thread(target=work, daemon=True).start()

    def on_waka_fetched(self, waka_id: str, generation: int) -> None:
        if not self._generation_ok(generation):
            return
        with self._state_lock:
            stats = self._waka_stats.get(waka_id)
            dialog_ids = [did for did in self.waka_pending.get(waka_id, ()) if did]
        if stats is None:
            return
        for dialog_id in dialog_ids:
            self.push_waka(dialog_id, waka_id, stats)

    def _set_bound(self, login: str) -> None:
        try:
            current = str(self.get_setting(Keys.bound_login, "") or "")
            if current != login:
                self.set_setting(Keys.bound_login, login, reload_settings=True)
        except Exception as exc:
            log_event(self, "bound", f"set failed {exc!r}")

    def open_tos(self, *_args: Any, **_kwargs: Any) -> None:
        show_tos(self)

    def accept_tos(self) -> None:
        self.set_setting(Keys.tos_accepted, True, reload_settings=True)
        self.refresh_config()
        self._dismiss_tos_dialog()
        if self._alive:
            self._activate()
            if not self._has_local_profile():
                generation = self._generation
                threading.Thread(target=self._sync_existing_profile, args=(generation,), daemon=True).start()

    def _dismiss_tos_dialog(self) -> None:
        dialog = self._tos_dialog
        self._tos_dialog = None
        if dialog is not None:
            try:
                dialog.dismiss()
            except Exception:
                pass

    def _profile_setting_changed(self) -> None:
        try:
            self.set_setting(Keys.prefs_customized, True, reload_settings=False)
        except Exception as exc:
            log_once(self, "prefs-flag", str(exc))
        self.refresh_config()
        run_on_ui_thread(self._refresh_style)
        self._schedule_prefs_sync()

    def _selector_changed(self, key: str, index: Any, size: int) -> None:
        if isinstance(index, int) and not isinstance(index, bool) and 0 <= index < size:
            try:
                if self.get_setting(key, None) != index:
                    self.set_setting(key, index, reload_settings=False)
            except Exception as exc:
                log_once(self, f"set-{key}", str(exc))
        self._profile_setting_changed()

    def gh_view_changed(self, index: Any = None) -> None:
        self._selector_changed(Keys.gh_view, index, len(VIEW_MODES))

    def waka_view_changed(self, index: Any = None) -> None:
        self._selector_changed(Keys.waka_view, index, len(VIEW_MODES))

    def card_order_changed(self, index: Any = None) -> None:
        self._selector_changed(Keys.card_order, index, len(CARD_ORDERS))

    def waka_display_changed(self, index: Any = None) -> None:
        self._selector_changed(Keys.waka_display, index, len(WAKA_DISPLAY_MODES))

    def has_premium(self) -> bool:
        try:
            get_cfg = getattr(client_utils, "get_user_config", None)
            cfg = get_cfg(self._active_account) if callable(get_cfg) and self._active_account is not None else None
            if cfg is None and callable(get_cfg):
                try:
                    cfg = get_cfg()
                except TypeError:
                    pass
            if cfg is None:
                get_client = getattr(client_utils, "get_client", None)
                if callable(get_client):
                    cfg = get_client(self._current_account()).get_user_config()
            if cfg is None:
                cfg_cls = find_class("org.telegram.messenger.UserConfig")
                if cfg_cls is not None:
                    cfg = cfg_cls.getInstance(int(self._current_account()))
            get_user = getattr(cfg, "getCurrentUser", None) if cfg is not None else None
            user = get_user() if callable(get_user) else None
            if user is not None:
                premium = getattr(user, "premium", None)
                if premium is not None:
                    return bool(premium)
                user_object = find_class("org.telegram.messenger.UserObject")
                if user_object is not None:
                    return bool(user_object.isPremium(user))
        except Exception as exc:
            log_once(self, "premium", str(exc))
        return False

    def gh_palette_changed(self, index: Any = None) -> None:
        self._selector_changed(Keys.gh_palette, index, len(palette_modes(self)))

    def wk_palette_changed(self, index: Any = None) -> None:
        self._selector_changed(Keys.wk_palette, index, len(palette_modes(self)))

    def _set_waka_bound(self, waka_id: str) -> None:
        try:
            current = str(self.get_setting(Keys.waka_bound, "") or "")
            if current != waka_id:
                self.set_setting(Keys.waka_bound, waka_id, reload_settings=True)
        except Exception as exc:
            log_event(self, "waka-bound", f"set failed {exc!r}")

    def link_wakatime(self, *_args: Any, **_kwargs: Any) -> None:
        try:
            self._start_link("wakatime")
        except Exception as exc:
            log_event(self, "waka-link", f"crash {type(exc).__name__}")
            self._toast(t("waka_err_generic"), error=True)

    def unlink_wakatime(self, *_args: Any, **_kwargs: Any) -> None:
        context = self._binding_context()
        threading.Thread(target=self._unlink_waka_worker, args=(context,), daemon=True).start()

    def _unlink_waka_worker(self, context: tuple[int, int, int] | None = None) -> None:
        self._unlink_binding_worker("wakatime", self._binding_context() if context is None else context)

    def _waka_error(self, kind: str, value: str = "") -> str:
        reason = value if kind == "err" else kind
        known = {
            "ratelimit": t("link_err_ratelimit"),
            "already": t("link_err_already"),
            "wakatime": t("waka_err_net"),
            "disabled": t("link_err_disabled"),
            "expired": t("auth_err_expired"),
            "denied": t("auth_err_denied"),
            "busy": t("auth_err_busy"),
            "github": t("link_err_github_net"),
            "db": t("auth_err_generic"),
            "provider": t("auth_err_generic"),
            "invalid_response": t("auth_err_generic"),
        }
        return known.get(reason, t("waka_err_generic"))

    def link_github(self, *_args: Any, **_kwargs: Any) -> None:
        try:
            self._start_link("github")
        except Exception as exc:
            log_event(self, "link", f"crash {exc!r}")
            self._toast(t("link_err_generic"), error=True)

    def _start_link(self, provider: str) -> None:
        if not bool(self.get_setting(Keys.tos_accepted, False)):
            self._toast(t("link_err_tos"), error=True)
            run_on_ui_thread(self.open_tos)
            return
        if self._link_stop is not None:
            stale = time.time() - getattr(self, "_link_started", 0.0) > LINK_POLL_TIMEOUT + 60
            if not stale:
                self._toast(t("link_pending"), error=False)
                return
            self._stop_link()
        stop = threading.Event()
        self._link_stop = stop
        self._link_started = time.time()
        self._toast(t("link_started"), error=False)
        context = self._binding_context()
        threading.Thread(target=self._link_worker, args=(stop, provider, context), daemon=True).start()

    def _set_pending_link(self, pending: PendingLink | None, url: bytearray | None = None) -> None:
        # Queued browser actions may still reference this buffer after the rows disappear.
        if self._link_url is not None and self._link_url is not url:
            self._link_url[:] = bytes(len(self._link_url))
            self._link_url.clear()
        self._link_url = url
        if self.pending_link == pending:
            return
        self.pending_link = pending
        if not self._alive:
            return
        try:
            controller = find_class("com.exteragram.messenger.plugins.PluginsController")
            if controller is not None:
                controller.getInstance().loadPluginSettings(__id__)
        except Exception as exc:
            log_once(self, "link-settings", str(exc))

    def _stop_link(self) -> None:
        if self._link_stop is not None:
            self._link_stop.set()
            self._link_stop = None
        self._set_pending_link(None)

    def _show_link_actions(self, stop: threading.Event, provider: str, context: tuple[int, int, int], url: bytearray | None = None) -> None:
        if not self._link_context_ok(stop, context):
            return

        deadline = getattr(self, "_link_started", time.time()) + LINK_POLL_TIMEOUT

        def can_reopen() -> bool:
            return self._link_context_ok(stop, context) and time.time() < deadline

        def reopen(*_args: Any, **_kwargs: Any) -> None:
            if can_reopen() and self._link_url:
                self._open_url(self._link_url, guard=can_reopen)

        def cancel(*_args: Any, **_kwargs: Any) -> None:
            if not self._link_context_ok(stop, context):
                return
            # Retire the polling worker and its queued UI callbacks before sending cancel.
            cancel_stop = threading.Event()
            self._link_stop = cancel_stop
            stop.set()
            self._set_pending_link(PendingLink(provider))
            threading.Thread(target=self._link_worker, args=(cancel_stop, provider, context, True), daemon=True).start()

        self._set_pending_link(PendingLink(provider, reopen if url else None, cancel), url)

    def check_bindings(self, *_args: Any, **_kwargs: Any) -> None:
        context = self._binding_context()
        threading.Thread(target=self._check_bindings_worker, args=(context,), daemon=True).start()

    def _check_bindings_worker(self, context: tuple[int, int, int] | None = None) -> None:
        context = self._binding_context() if context is None else context
        if not self._binding_context_ok(context):
            return
        if not bool(self.get_setting(Keys.tos_accepted, self.config.tos_accepted)):
            self._toast(t("link_err_tos"), error=True)
            return
        try:
            answer = self._ask_for_account(f"u - {_nonce()}", context[1])
        except Exception as exc:
            if self._binding_context_ok(context):
                log_event(self, "check", f"failed {type(exc).__name__}")
                run_on_ui_thread(lambda: self._apply_bindings_check(context, "err network"))
            return
        if not self._binding_context_ok(context):
            return
        run_on_ui_thread(lambda: self._apply_bindings_check(context, answer))

    def _apply_bindings_check(self, context: tuple[int, int, int], answer: str) -> None:
        if not self._binding_context_ok(context):
            return
        my_id = context[2]
        kind, value, _ = parse_answer(answer)
        if kind == "pending":
            self._toast(t("link_pending"), error=False)
            return
        bound = bool(str(self.get_setting(Keys.bound_login, "") or "").strip())
        waka_bound = bool(str(self.get_setting(Keys.waka_bound, "") or "").strip())
        messages: list[str] = []
        has_error = False
        info = parse_info(answer) if kind == "info" else None
        if bound or (info is not None and clean_login(info[0])):
            text, err = self._apply_gh_check(my_id, kind, value, answer)
            messages.append(text)
            has_error = has_error or err
        if waka_bound or (info is not None and clean_waka_id(info[1])):
            text, err = self._apply_wk_check(my_id, kind, value, answer)
            messages.append(text)
            has_error = has_error or err
        if not messages:
            messages.append(t("link_check_none") if kind in ("none", "info") else self._link_error(kind, value))
            has_error = True
        self._toast(" · ".join(messages), error=has_error)

    def _apply_gh_check(self, my_id: int, kind: str, value: str, answer: str) -> tuple[str, bool]:
        if kind == "info":
            info = parse_info(answer)
            login = clean_login(info[0]) if info is not None else ""
            if login:
                self.lookup.clear()
                self.refresh_config()
                self._set_bound(login)
                self.store.remember_binding(my_id, gh=login)
                run_on_ui_thread(self._rerender)
                return t("link_ok", login), False
        reason = value if kind == "err" else "none"
        if reason in ("none", "expired", "mismatch", "deleted"):
            self._set_bound("")
        return self._link_error("err", reason), True

    def _apply_wk_check(self, my_id: int, kind: str, value: str, answer: str) -> tuple[str, bool]:
        if kind == "info":
            info = parse_info(answer)
            waka_id = clean_waka_id(info[1]) if info is not None else ""
            if waka_id:
                self.waka_lookup.clear()
                self._set_waka_bound(waka_id)
                self.refresh_config()
                self.waka_lookup.put(my_id, waka_id)
                self.store.remember_binding(my_id, wk=waka_id)
                run_on_ui_thread(self._rerender)
                return t("waka_linked"), False
        if kind in ("none", "info") or (kind == "err" and value == "none"):
            self.waka_lookup.clear()
            self._set_waka_bound("")
            self.refresh_config()
            run_on_ui_thread(lambda did=my_id: dex_bridge.clear_wakatime(did))
            run_on_ui_thread(self._rerender)
            return t("waka_none"), True
        return self._waka_error(kind, value), True

    def unlink_github(self, *_args: Any, **_kwargs: Any) -> None:
        context = self._binding_context()
        threading.Thread(target=self._unlink_worker, args=(context,), daemon=True).start()

    def _binding_context(self) -> tuple[int, int, int]:
        account = self._active_account
        if account is None:
            account = self._current_account()
        user_id = self._active_user_id or self._safe_current_user_id(account)
        return self._generation, account, user_id

    def _binding_context_ok(self, context: tuple[int, int, int]) -> bool:
        generation, account, user_id = context
        if not self._generation_ok(generation) or user_id <= 0:
            return False
        if self._active_account is not None and self._active_account != account:
            return False
        if self._active_user_id and self._active_user_id != user_id:
            return False
        return account == self._current_account() and user_id == self._safe_current_user_id(account)

    def _link_worker(self, stop: threading.Event, provider: str, context: tuple[int, int, int], cancel: bool = False) -> None:
        try:
            if cancel:
                self._cancel_link(stop, provider, context)
            else:
                self._link_flow(stop, provider, context)
        except Exception as exc:
            if self._link_context_ok(stop, context):
                log_event(self, f"{provider}-link", f"failed {type(exc).__name__}")
                self._link_finish(stop, context, t("auth_err_generic"), error=True)
        finally:
            if self._link_stop is stop and not self._link_context_ok(stop, context):

                def clear_stale() -> None:
                    if self._link_stop is stop:
                        self._link_stop = None
                        self._set_pending_link(None)

                run_on_ui_thread(clear_stale)

    def _link_context_ok(self, stop: threading.Event, context: tuple[int, int, int]) -> bool:
        return self._link_stop is stop and not stop.is_set() and self._binding_context_ok(context)

    @staticmethod
    def _authorization_url_ok(provider: str, url: str) -> bool:
        if any(char.isspace() or ord(char) < 32 or ord(char) == 127 for char in url) or "\\" in url:
            return False
        expected = ("github.com", "/login/oauth/authorize") if provider == "github" else ("wakatime.com", "/oauth/authorize")
        try:
            parts = urlsplit(url)
        except ValueError:
            return False
        return parts.scheme == "https" and (parts.netloc, parts.path) == expected and not parts.fragment

    def _apply_waka_link(self, user_id: int, waka_id: str) -> None:
        self.waka_lookup.clear()
        self._set_waka_bound(waka_id)
        self.refresh_config()
        if user_id > 0:
            self.waka_lookup.put(user_id, waka_id)
            self.store.remember_binding(user_id, wk=waka_id)
            self._waka_stats.pop(waka_id, None)
        run_on_ui_thread(self._rerender)

    def _link_flow(self, stop: threading.Event, provider: str, context: tuple[int, int, int]) -> None:
        _, account, _ = context
        if not self._link_context_ok(stop, context):
            return
        try:
            command = "l" if provider == "github" else "w"
            answer = self._ask_for_account(f"{command} {_nonce()}", account)
        except Exception as exc:
            if not self._link_context_ok(stop, context):
                return
            log_event(self, f"{provider}-link", f"ask failed {type(exc).__name__}")
            self._link_finish(stop, context, t("link_err_net"), error=True)
            return
        kind, value, _ = parse_answer(answer)
        if not self._link_context_ok(stop, context):
            return
        if kind == "auth":
            if answer != f"auth {value}" or not self._authorization_url_ok(provider, value):
                self._link_finish(stop, context, self._provider_error(provider, "err", "invalid_response"), error=True)
                return
            url = bytearray(value, "utf-8")
            del answer, value
            run_on_ui_thread(lambda: self._show_link_actions(stop, provider, context, url))
            self._open_url(url, guard=lambda: self._link_context_ok(stop, context))
        else:
            self._link_finish(stop, context, self._provider_error(provider, kind, value), error=True)
            return

        self._poll_link(stop, provider, context)

    def _cancel_link(self, stop: threading.Event, provider: str, context: tuple[int, int, int]) -> None:
        if not self._link_context_ok(stop, context):
            return
        command = "c" if provider == "github" else "cw"
        try:
            answer = self._ask_for_account(f"{command} {_nonce()}", context[1])
        except Exception as exc:
            log_event(self, f"{provider}-cancel", f"failed {type(exc).__name__}")
            answer = ""
        if not self._link_context_ok(stop, context):
            return
        if answer == "cancelled":
            self._link_finish(stop, context, t("link_cancelled"), error=False)
            return
        if parse_answer(answer)[0] == "info":
            self._finish_link_info(stop, provider, context, answer)
            return

        def retry() -> None:
            if self._link_context_ok(stop, context):
                self._show_link_actions(stop, provider, context)
                self._toast(t("link_cancel_failed"), error=True)

        run_on_ui_thread(retry)
        self._poll_link(stop, provider, context)

    def _poll_link(self, stop: threading.Event, provider: str, context: tuple[int, int, int]) -> None:
        account = context[1]
        deadline = getattr(self, "_link_started", time.time()) + LINK_POLL_TIMEOUT
        while self._link_context_ok(stop, context) and time.time() < deadline:
            if stop.wait(LINK_POLL_INTERVAL):
                return
            if not self._link_context_ok(stop, context):
                return
            try:
                answer = self._ask_for_account(f"u - {_nonce()}", account)
            except Exception as exc:
                if not self._link_context_ok(stop, context):
                    return
                log_once(self, "link-poll", str(exc))
                continue
            kind, value, _ = parse_answer(answer)
            if not self._link_context_ok(stop, context):
                return
            if kind == "pending":
                continue
            if kind == "err" and value == "ratelimit":
                if stop.wait(LINK_POLL_INTERVAL):
                    return
                continue
            if kind == "info":
                self._finish_link_info(stop, provider, context, answer)
                return
            if kind == "none":
                self._link_finish(stop, context, t("link_err_none"), error=True)
                return
            self._link_finish(stop, context, self._provider_error(provider, kind, value), error=True)
            return
        self._link_finish(stop, context, t("link_err_timeout"), error=True)

    def _finish_link_info(self, stop: threading.Event, provider: str, context: tuple[int, int, int], answer: str) -> None:
        info = parse_info(answer)
        if provider == "github":
            login = clean_login(info[0]) if info is not None else ""
            if not login:
                self._link_finish(stop, context, t("link_err_login"), error=True)
                return
            self._link_finish(stop, context, t("link_ok", login), error=False, login=login)
        else:
            waka_id = clean_waka_id(info[1]) if info is not None else ""
            if not waka_id:
                self._link_finish(stop, context, t("auth_err_generic"), error=True)
                return
            self._link_finish(stop, context, t("waka_linked"), error=False, waka_id=waka_id)

    def _provider_error(self, provider: str, kind: str, value: str = "") -> str:
        if provider == "github":
            return self._link_error(kind, value)
        return self._waka_error(kind, value)

    def _unlink_worker(self, context: tuple[int, int, int] | None = None) -> None:
        self._unlink_binding_worker("github", self._binding_context() if context is None else context)

    def _unlink_binding_worker(self, provider: str, context: tuple[int, int, int]) -> None:
        if not self._binding_context_ok(context):
            return
        try:
            command = "d" if provider == "github" else "dw"
            answer = self._ask_for_account(f"{command} {_nonce()}", context[1])
        except Exception as exc:
            if self._binding_context_ok(context):
                log_event(self, f"{provider}-unlink", f"failed {type(exc).__name__}")
                self._binding_notice(context, t("link_err_net"), error=True)
            return
        if not self._binding_context_ok(context):
            return
        run_on_ui_thread(lambda: self._apply_unlink_result(provider, context, answer))

    def _binding_notice(self, context: tuple[int, int, int], message: str, error: bool = False) -> None:
        def go() -> None:
            if self._binding_context_ok(context):
                self._toast(message, error)

        run_on_ui_thread(go)

    def _apply_unlink_result(self, provider: str, context: tuple[int, int, int], answer: str) -> None:
        if not self._binding_context_ok(context):
            return
        user_id = context[2]
        kind, value, _ = parse_answer(answer)
        if provider == "wakatime":
            self.waka_lookup.clear()
            if kind == "deleted" or (kind == "err" and value == "none"):
                self._set_waka_bound("")
                self.refresh_config()
                dex_bridge.clear_wakatime(user_id)
                self._toast(t("waka_unlinked") if kind == "deleted" else t("waka_none"), error=kind != "deleted")
            else:
                self._toast(self._waka_error(kind, value), error=True)
        else:
            self.lookup.clear()
            if kind == "deleted":
                self._set_bound("")
                self.refresh_config()
                dex_bridge.clear_heatmap(user_id)
                self._toast(t("unlink_ok"), error=False)
            elif kind == "err":
                self._toast(self._link_error(kind, value), error=True)
            else:
                self._toast(t("unlink_none"), error=True)
        self._rerender()

    def _link_error(self, kind: str, value: str = "") -> str:
        reason = value if kind == "err" else kind
        known = {
            "disabled": t("link_err_disabled"),
            "taken": t("link_err_taken"),
            "already": t("link_err_already"),
            "expired": t("link_err_expired"),
            "none": t("link_err_none"),
            "ratelimit": t("link_err_ratelimit"),
            "github": t("link_err_github_net"),
            "wakatime": t("waka_err_net"),
            "login": t("link_err_login"),
            "denied": t("auth_err_denied"),
            "busy": t("auth_err_busy"),
            "db": t("auth_err_generic"),
            "provider": t("auth_err_generic"),
            "invalid_response": t("auth_err_generic"),
        }
        return known.get(reason, t("link_err_generic"))

    def _link_finish(
        self,
        stop: threading.Event,
        context: tuple[int, int, int],
        message: str,
        error: bool = True,
        *,
        login: str = "",
        waka_id: str = "",
    ) -> None:
        def go() -> None:
            if not self._link_context_ok(stop, context):
                return
            user_id = context[2]
            if login:
                self.lookup.clear()
                self._set_bound(login)
                self.lookup.put(user_id, login)
                self.store.remember_binding(user_id, gh=login)
                self.refresh_config()
            if waka_id:
                self._apply_waka_link(user_id, waka_id)
            if login:
                self._rerender()
            self._link_stop = None
            self._set_pending_link(None)
            self._toast(message, error)

        run_on_ui_thread(go)

    def _toast(self, message: str, error: bool = False) -> None:
        if not self._alive:
            return
        show = BulletinHelper.show_error if error else BulletinHelper.show_info
        run_on_ui_thread(lambda: show(message))

    def _ui_context(self) -> Any:
        try:
            fragment = get_last_fragment()
            activity = fragment.getParentActivity() if fragment is not None else None
            if activity is not None:
                return activity
        except Exception as exc:
            log_once(self, "ui-context", str(exc))
        try:
            loader = find_class("org.telegram.messenger.ApplicationLoader")
            return loader.applicationContext if loader is not None else None
        except Exception as exc:
            log_once(self, "app-context", str(exc))
            return None

    def _copy_text(self, value: str) -> None:
        def go() -> None:
            try:
                context = self._ui_context()
                if context is None:
                    return
                context_class = find_class("android.content.Context")
                clip_class = find_class("android.content.ClipData")
                if context_class is None or clip_class is None:
                    return
                clipboard = context.getSystemService(context_class.CLIPBOARD_SERVICE)
                clipboard.setPrimaryClip(clip_class.newPlainText("heatmap", str(value)))
            except Exception as exc:
                log_once(self, "copy-text", str(exc))

        run_on_ui_thread(go)

    def _open_url(self, url: str | bytearray, *, guard: Callable[[], bool] | None = None) -> None:
        def go() -> None:
            if not url or (guard is not None and not guard()):
                return
            target = url.decode("utf-8") if isinstance(url, bytearray) else url
            try:
                intent_class = find_class("android.content.Intent")
                uri_class = find_class("android.net.Uri")
                context = self._ui_context()
                if intent_class is not None and uri_class is not None and context is not None:
                    intent = intent_class(intent_class.ACTION_VIEW)
                    intent.setData(uri_class.parse(target))
                    intent.setFlags(0x10000000)
                    context.startActivity(intent)
                    return
            except Exception as exc:
                log_once(self, "open-intent", type(exc).__name__)
            try:
                context = self._ui_context()
                if context is not None:
                    Browser.openUrl(context, target)
            except Exception as exc:
                log_once(self, "open-url", type(exc).__name__)

        run_on_ui_thread(go)

    def on_plugin_load(self) -> None:
        self._generation += 1
        self._alive = True
        self._activated = False
        self._tos_dialog = None
        self._active_account = self._current_account()
        self._active_user_id = self._safe_current_user_id(self._active_account)
        self._load_account_profile(self._active_user_id)
        self.refresh_config()
        if self.config.tos_accepted:
            self._activate()
            if self._active_user_id > 0:
                generation = self._generation
                threading.Thread(
                    target=self._sync_account_profile,
                    args=(generation, self._active_account, self._active_user_id),
                    daemon=True,
                ).start()
            return
        if self._has_local_profile():
            self.set_setting(Keys.tos_accepted, True, reload_settings=True)
            self.refresh_config()
            self._activate()
            return
        generation = self._generation
        run_on_ui_thread(lambda: self._present_tos(generation))

    def _activate(self) -> None:
        if not self._alive or not self.config.tos_accepted or self._activated:
            return
        self._activated = True
        dex_bridge.load(self)
        self.register_hooks()
        self._apply_appearance()
        dex_bridge.set_edit_listener(self._make_edit_listener())
        self._push_service_icons()
        try:
            fragment = get_last_fragment()
            if fragment is not None and str(fragment.getClass().getName()).endswith("ProfileActivity"):
                self.handle_profile(fragment)
        except Exception:
            pass

    def _push_service_icons(self) -> None:
        if not dex_bridge.is_loaded():
            return
        log_event(self, "icons", describe_res_layout())
        for name, asset_name in (("github", "svg/gh.svg"), ("wakatime", "svg/wt.svg")):
            try:
                bitmap = load_svg_bitmap(asset_name)
                if bitmap is None:
                    log_event(self, "icons", f"{asset_name}: no bitmap")
                    continue
                dex_bridge.set_service_icon(name, bitmap)
                log_event(self, "icons", f"{name} pushed")
            except Exception as exc:
                log_event(self, "icons", f"{name} FAILED: {exc!r}")

    def _has_local_profile(self) -> bool:
        return bool(clean_login(str(self.get_setting(Keys.bound_login, "") or "")))

    @staticmethod
    def _account_setting_keys() -> tuple[str, ...]:
        return (
            Keys.bound_login,
            Keys.waka_bound,
            Keys.gh_view,
            Keys.waka_view,
            Keys.card_order,
            Keys.waka_display,
            Keys.prefs_customized,
            Keys.gh_palette,
            Keys.wk_palette,
        )

    def _current_account(self) -> int:
        try:
            get_selected = getattr(client_utils, "get_selected_account", None)
            if callable(get_selected):
                return int(get_selected())
        except Exception as exc:
            log_once(self, "account-id", str(exc))
        return 0

    def _safe_current_user_id(self, account: int | None = None) -> int:
        try:
            return int(self._current_user_id(account) or 0)
        except TypeError:
            try:
                return int(self._current_user_id() or 0)
            except Exception:
                return 0
        except Exception:
            return 0

    def _account_profiles(self) -> dict[str, dict[str, Any]]:
        raw = self.get_setting(Keys.account_profiles, {})
        if not isinstance(raw, dict):
            return {}
        return {str(user_id): dict(values) for user_id, values in raw.items() if isinstance(values, dict) and str(user_id).isdigit()}

    def _save_account_profile(self, user_id: int | None = None) -> None:
        active_user_id = int(getattr(self, "_active_user_id", 0) or 0)
        user_id = active_user_id if user_id is None else int(user_id or 0)
        if user_id <= 0:
            return
        profiles = self._account_profiles()
        profiles[str(user_id)] = {key: self.get_setting(key, None) for key in self._account_setting_keys()}
        self.set_setting(Keys.account_profiles, profiles, reload_settings=False)

    def _reset_visible_account_profile(self) -> None:
        defaults = {
            Keys.bound_login: "",
            Keys.waka_bound: "",
            Keys.gh_view: VIEW_DEFAULT_INDEX,
            Keys.waka_view: VIEW_DEFAULT_INDEX,
            Keys.card_order: 0,
            Keys.waka_display: 0,
            Keys.prefs_customized: False,
            Keys.gh_palette: 0,
            Keys.wk_palette: 0,
        }
        for key, value in defaults.items():
            self.set_setting(key, value, reload_settings=False)

    def _load_account_profile(self, user_id: int) -> None:
        if user_id <= 0:
            return
        profiles = self._account_profiles()
        profile = profiles.get(str(user_id))
        if profile is None:
            self._save_account_profile(user_id)
            return
        for key in self._account_setting_keys():
            if key in profile:
                self.set_setting(key, profile[key], reload_settings=False)

    def _apply_remote_account_config(
        self,
        login: str | None,
        waka_id: str | None,
        prefs_spec: str | None,
    ) -> None:
        self._reset_visible_account_profile()
        if login:
            self.set_setting(Keys.bound_login, clean_login(login), reload_settings=False)
        if waka_id:
            self.set_setting(Keys.waka_bound, clean_waka_id(waka_id), reload_settings=False)
        parsed = parse_prefs(prefs_spec or "")
        for key, modes, setting_key in (
            ("card_order", CARD_ORDERS, Keys.card_order),
            ("waka_display", WAKA_DISPLAY_MODES, Keys.waka_display),
            ("gh_view", VIEW_MODES, Keys.gh_view),
            ("waka_view", VIEW_MODES, Keys.waka_view),
            ("gh_palette", PALETTES, Keys.gh_palette),
            ("wk_palette", PALETTES, Keys.wk_palette),
        ):
            if key in parsed:
                self.set_setting(setting_key, modes.index(parsed[key]), reload_settings=False)
        self.set_setting(Keys.prefs_customized, bool(parsed), reload_settings=False)
        self.refresh_config()
        self._save_account_profile()
        self._refresh_style()

    def _apply_remote_account_config_if_current(
        self,
        generation: int,
        account: int,
        user_id: int,
        login: str | None,
        waka_id: str | None,
        prefs_spec: str | None,
    ) -> None:
        if not self._generation_ok(generation):
            return
        if self._active_account != account or self._active_user_id != user_id:
            return
        if account != self._current_account() or user_id != self._safe_current_user_id(account):
            return
        self._apply_remote_account_config(login, waka_id, prefs_spec)

    def _ask_for_account(self, query: str, account: int | None = None) -> str:
        if account is None:
            return ask(self.config.bot, query)
        try:
            return ask(self.config.bot, query, account=account)
        except TypeError as exc:
            if "account" not in str(exc).lower() and "keyword" not in str(exc).lower():
                raise
            return ask(self.config.bot, query)

    def _sync_account_profile(self, generation: int, account: int, user_id: int) -> None:
        if not self._generation_ok(generation) or user_id <= 0:
            return
        try:
            answer = self._ask_for_account(f"u - {_nonce()}", account)
        except Exception as exc:
            log_once(self, "account-profile", str(exc))
            return
        if not self._generation_ok(generation):
            return
        if account != self._current_account() or user_id != self._safe_current_user_id(account):
            return
        kind = parse_answer(answer)[0]
        if kind == "none":
            self.lookup.put(user_id, None)
            self.waka_lookup.put(user_id, None)
            self.prefs_lookup.put(user_id, None)
            self.store.remember_binding(user_id, gh="", wk="", prefs="")
            run_on_ui_thread(
                lambda: self._apply_remote_account_config_if_current(
                    generation,
                    account,
                    user_id,
                    None,
                    None,
                    None,
                )
            )
            return
        info = parse_info(answer)
        if kind != "info" or info is None:
            return
        login = clean_login(info[0]) or None
        waka_id = clean_waka_id(info[1]) or None
        prefs = info[2] or None
        self.store.remember_binding(user_id, gh=login, wk=waka_id, prefs=prefs)
        run_on_ui_thread(
            lambda: self._apply_remote_account_config_if_current(
                generation,
                account,
                user_id,
                login,
                waka_id,
                prefs,
            )
        )

    def prepare_account_switch(self, new_account: int) -> None:
        if not self._alive or new_account == self._active_account or new_account == self._switch_prepared_for:
            return
        self._switch_prepared_for = new_account
        self._save_account_profile()
        self._cancel_prefs_sync(flush=True)

    def handle_account_switch(self, account: int) -> None:
        if not self._alive or account == self._active_account or account < 0:
            return
        self._stop_link()
        self._stop_autorefresh()
        with self._state_lock:
            self.inflight.clear()
            self.pending.clear()
            self.info_inflight.clear()
            self.lookup.clear()
            self.waka_lookup.clear()
            self.prefs_lookup.clear()
            self._usernames.clear()
            self._accounts.clear()
        self._generation += 1
        self._active_account = int(account)
        self._active_user_id = self._safe_current_user_id(account)
        self._switch_prepared_for = None
        self._reset_visible_account_profile()
        self._load_account_profile(self._active_user_id)
        self.refresh_config()
        self._apply_appearance()
        self._rerender()
        if self._active_user_id > 0:
            generation = self._generation
            threading.Thread(
                target=self._sync_account_profile,
                args=(generation, self._active_account, self._active_user_id),
                daemon=True,
            ).start()

    def _current_user_id(self, account: int | None = None) -> int:
        if account is None:
            account = self._current_account()
        try:
            get_client = getattr(client_utils, "get_client", None)
            if callable(get_client):
                user_config = get_client(int(account)).get_user_config()
            else:
                get_cfg = getattr(client_utils, "get_user_config", None)
                if not callable(get_cfg):
                    return 0
                try:
                    user_config = get_cfg(int(account))
                except TypeError:
                    user_config = get_cfg()
            if user_config is not None:
                return int(user_config.getClientUserId() or 0)
        except Exception as exc:
            log_once(self, "self-uid", str(exc))
        return 0

    def _sync_existing_profile(self, generation: int) -> None:
        if not self._generation_ok(generation) or not self.config.tos_accepted:
            return
        account = self._active_account
        if account is None:
            account = self._current_account()
        my_id = self._active_user_id or self._safe_current_user_id(account)
        found_login = ""
        found_waka = ""
        found_prefs = ""
        found_info = False
        if my_id > 0:
            try:
                answer = self._ask_for_account(f"u - {_nonce()}", account)
                if parse_answer(answer)[0] == "info":
                    found_info = True
                    info = parse_info(answer)
                    if info is not None:
                        found_login = clean_login(info[0])
                        found_waka = clean_waka_id(info[1])
                        if not bool(self.get_setting(Keys.prefs_customized, False)) and info[2]:
                            found_prefs = info[2]
            except Exception as exc:
                log_once(self, "tos-profile-check", str(exc))
        if not self._generation_ok(generation) or account != self._current_account() or my_id != self._safe_current_user_id(account) or not found_info:
            return
        run_on_ui_thread(lambda: self._apply_synced_profile(my_id, found_login, found_waka, found_prefs, generation))

    def _apply_synced_profile(
        self,
        my_id: int,
        login: str,
        waka_id: str,
        prefs_spec: str,
        generation: int,
    ) -> None:
        if not self._generation_ok(generation):
            return
        self.store.remember_binding(my_id, gh=login, wk=waka_id, prefs=prefs_spec or None)
        self._apply_remote_account_config(login or None, waka_id or None, prefs_spec or None)
        if login:
            self.lookup.put(my_id, login)
        if waka_id:
            self.waka_lookup.put(my_id, waka_id)
        if not prefs_spec:
            self.prefs_lookup.remove(my_id)
        self._save_account_profile(my_id)

    def _present_tos(self, generation: int, attempt: int = 0) -> None:
        if not self._generation_ok(generation) or self.config.tos_accepted:
            return
        if show_tos(self):
            return
        if attempt < 15:
            run_on_ui_thread(lambda: self._present_tos(generation, attempt + 1), delay=400)

    def on_plugin_unload(self) -> None:
        self._alive = False
        self._activated = False
        self._generation += 1
        self._cancel_prefs_sync(flush=False)
        self._stop_autorefresh()
        with self._prefs_sync_lock:
            self._prefs_sync_seq += 1
        self._stop_link()
        self._dismiss_tos_dialog()
        dex_bridge.unload()
        self.store.clear_memory()
        with self._state_lock:
            self.inflight.clear()
            self.pending.clear()
            self.waka_lookup.clear()
            self.info_inflight.clear()
            self.prefs_lookup.clear()
            self.waka_stats_inflight.clear()
            self.waka_pending.clear()
            self._waka_stats.clear()
            self._gh_failed.clear()
            self._waka_failed.clear()
            self._usernames.clear()
            self._accounts.clear()

    def create_settings(self) -> list[Any]:
        return get_settings_list(self)

    def register_hooks(self) -> None:
        register_account_switch(self)
        register_profile_heatmap(self)
        register_settings_header(self, __id__, __name__, __icon__, t("description"))

    def handle_profile(self, activity: Any, account: int | None = None) -> None:
        if activity is None or not self._alive or not self.config.tos_accepted:
            return
        try:
            is_settings = getattr(activity, "isSettings", None)
            if callable(is_settings) and is_settings():
                return
        except Exception:
            pass
        try:
            dialog_id = int(activity.getDialogId())
        except Exception:
            return
        if dialog_id <= 0:
            return

        activity_account = account
        try:
            if activity_account is None:
                activity_account = int(activity.getCurrentAccount())
        except Exception:
            activity_account = None

        user = self._dialog_user(activity, dialog_id, activity_account)
        if not is_user_profile(dialog_id, user):
            return

        username = getattr(user, "username", "") or ""
        with self._state_lock:
            self._last_username = username
            self.last_dialog_id = dialog_id
            self._usernames[dialog_id] = username
            self._accounts[dialog_id] = activity_account
        self._apply_profile(dialog_id, username, account=activity_account, make_current=True)

    def _apply_profile(self, dialog_id: int, username: str, account: int | None = None, make_current: bool = True) -> None:
        if not self._alive:
            return
        self._ensure_profile_info(dialog_id, account=account)
        login = self.lookup.get(dialog_id)
        if login is None:
            dex_bridge.clear_heatmap(dialog_id)
        elif isinstance(login, str) and login:
            login = clean_login(login)
            if login:
                self._apply_github_slot(dialog_id, login, make_current)
        waka_id = self.waka_lookup.get(dialog_id)
        if isinstance(waka_id, str) and waka_id:
            waka_id = clean_waka_id(waka_id)
            if waka_id:
                self._apply_waka_slot(dialog_id, waka_id)

    def _apply_github_slot(self, dialog_id: int, login: str, make_current: bool) -> None:
        if login is None:
            dex_bridge.clear_heatmap(dialog_id)
            return
        if not isinstance(login, str) or not login:
            return
        login = clean_login(login)
        if not login:
            return

        with self._state_lock:
            if make_current:
                self.last_dialog_id = dialog_id
            self.pending.setdefault(login, set()).add(dialog_id)
        if make_current:
            self._start_autorefresh(dialog_id, login)

        data = self.store.github_data(login)
        if data is None:
            self.request(login)
            return
        self.push(dialog_id, login, data)
        if not self.store.is_github_fresh(data):
            self.request(login)

    def _dialog_user(self, activity: Any, dialog_id: int, account: int | None = None) -> Any:
        if account is None:
            try:
                account = int(activity.getCurrentAccount())
            except Exception:
                account = 0
        try:
            controller = find_class("org.telegram.messenger.MessagesController")
            if controller is None:
                return None
            return controller.getInstance(account).getUser(dialog_id)
        except Exception as exc:
            log_once(self, "getUser", str(exc))
            return None

    @staticmethod
    def _levels_grid(data: dict) -> str:
        cols = max(1, int(data["cols"]))
        cells = [NO_DAY] * (cols * ROWS)
        for col, row, level in data["cells"]:
            index = row * cols + col
            if 0 <= index < len(cells):
                cells[index] = str(level)
        return "".join(cells)

    def push(self, dialog_id: int, login: str, data: dict) -> None:
        if not self._alive:
            return
        login = clean_login(login)
        if not login:
            log_once(self, "push", "skip invalid login")
            return
        try:
            levels = self._levels_grid(data)
        except Exception as exc:
            log_once(self, "levels", str(exc))
            return
        cols = int(data.get("cols", 0))
        total = int(data.get("total", -1))
        caption = ""
        if total >= 0:
            forms = (t("contrib_one"), t("contrib_few"), t("contrib_many"))
            caption = t("heatmap_caption", total, forms[plural_index(total, get_system_language())])
        palette = self._palette_spec("gh")
        start = str(data.get("start", "") or "")
        display_name = clean_display_name(data.get("display_name"))
        dex_bridge.set_heatmap(dialog_id, login, cols, levels, total, palette, caption, start, self.config.gh_view, display_name)

    def request(self, login: str) -> None:
        login = clean_login(login)
        if not login:
            log_once(self, "fetch", "skip invalid login")
            return
        if not self._alive:
            return
        with self._state_lock:
            if login in self.inflight:
                return
            if time.time() - self._gh_failed.get(login, 0.0) < FAIL_BACKOFF:
                return
            self.inflight.add(login)
        generation = self._generation

        def work() -> None:
            started = time.time()
            data = None
            try:
                data = fetch_contributions(login)
            except Exception as exc:
                log_event(self, "fetch", f"FAILED after {int((time.time() - started) * 1000)}ms: {type(exc).__name__}")
            finally:
                with self._state_lock:
                    self.inflight.discard(login)
                    if data is not None:
                        self._gh_failed.pop(login, None)
                    else:
                        self._gh_failed[login] = time.time()
            if not self._generation_ok(generation):
                return
            if data is not None:
                self.store.remember_github(login, data)
            run_on_ui_thread(lambda: self.on_fetched(login, data, generation))

        threading.Thread(target=work, daemon=True).start()

    def on_fetched(self, login: str, data: dict | None, generation: int) -> None:
        if not self._generation_ok(generation):
            return
        if data is None:
            return
        with self._state_lock:
            dialog_ids = [did for did in self.pending.get(login, ()) if did]
        for dialog_id in dialog_ids:
            self.push(dialog_id, login, data)

    def _start_autorefresh(self, dialog_id: int, login: str) -> None:
        with self._refresh_lock:
            if self._refresh_stop is not None and self._refresh_login == login and self._refresh_dialog == dialog_id:
                return
            if self._refresh_stop is not None:
                self._refresh_stop.set()
            stop = threading.Event()
            self._refresh_stop = stop
            self._refresh_login = login
            self._refresh_dialog = dialog_id

        def loop() -> None:
            while not stop.wait(REFRESH_INTERVAL):
                run_on_ui_thread(lambda: self._refresh_tick(dialog_id, login, stop))

        threading.Thread(target=loop, daemon=True).start()

    def _stop_autorefresh(self) -> None:
        with self._refresh_lock:
            stop = self._refresh_stop
            self._refresh_stop = None
            self._refresh_login = None
            self._refresh_dialog = 0
        if stop is not None:
            stop.set()

    def _refresh_tick(self, dialog_id: int, login: str, stop: threading.Event) -> None:
        if stop.is_set() or not self._alive:
            return
        try:
            fragment = get_last_fragment()
        except Exception:
            fragment = None
        same_profile = False
        if fragment is not None:
            try:
                same_profile = str(fragment.getClass().getName()).endswith("ProfileActivity") and int(fragment.getDialogId()) == dialog_id
            except Exception:
                same_profile = False
        if not same_profile:
            self._stop_autorefresh()
            return
        data = self.store.github_data(login)
        age = time.time() - float((data or {}).get("ts", 0))
        if data is not None and age < REFRESH_INTERVAL:
            return
        self.request(login)

    def force_refresh(self, target_id: int = 0, *_args: Any, **_kwargs: Any) -> None:
        if not self._alive or not self.config.tos_accepted:
            return
        my_id = self._current_user_id()
        if target_id > 0:
            targets = {target_id}
        else:
            with self._state_lock:
                targets = {self.last_dialog_id}
            if my_id > 0:
                targets.add(my_id)
        if my_id > 0 and my_id in targets:
            bound = clean_login(str(self.get_setting(Keys.bound_login, "") or ""))
            if bound:
                self.store.invalidate(bound)
                with self._state_lock:
                    self._gh_failed.pop(bound, None)
            waka = clean_waka_id(str(self.get_setting(Keys.waka_bound, "") or ""))
            if waka:
                with self._state_lock:
                    self._waka_stats.pop(waka, None)
                    self._waka_failed.pop(waka, None)
                self.store.invalidate_waka(waka)
        targets.discard(0)
        for dialog_id in targets:
            login = self.lookup.get(dialog_id)
            if isinstance(login, str) and login:
                self.store.invalidate(login)
                with self._state_lock:
                    self._gh_failed.pop(login, None)
            waka_id = clean_waka_id(self.waka_lookup.get(dialog_id) or "")
            if waka_id:
                with self._state_lock:
                    self._waka_stats.pop(waka_id, None)
                    self._waka_failed.pop(waka_id, None)
                self.store.invalidate_waka(waka_id)
            self.lookup.remove(dialog_id)
            self.waka_lookup.remove(dialog_id)
            self.prefs_lookup.remove(dialog_id)
            self.store.invalidate_binding(dialog_id)
        self._toast(t("refresh_started"), error=False)
        for dialog_id in targets:
            with self._state_lock:
                is_current = dialog_id == self.last_dialog_id
                uname = self._usernames.get(dialog_id)
                acc = self._accounts.get(dialog_id)
            if is_current:
                run_on_ui_thread(self._rerender)
            elif uname is not None:
                run_on_ui_thread(lambda did=dialog_id, u=uname, a=acc: self._apply_profile(did, u, account=a, make_current=False))

    def clear_cache(self, *_args: Any, **_kwargs: Any) -> None:
        try:
            removed = self.store.clear()
        except Exception as exc:
            log_event(self, "cache", f"store clear failed {exc!r}")
            removed = 0
        try:
            self.lookup.clear()
            self.waka_lookup.clear()
            self.prefs_lookup.clear()
            with self._state_lock:
                self.info_inflight.clear()
                self._waka_stats.clear()
                self._gh_failed.clear()
                self._waka_failed.clear()
        except Exception as exc:
            log_event(self, "cache", f"lookup clear failed {exc!r}")
        try:
            with self._state_lock:
                self.pending.clear()
                self.waka_pending.clear()
        except Exception as exc:
            log_event(self, "cache", f"pending clear failed {exc!r}")
        self._toast(t("cache_cleared", removed), error=False)

        def refresh() -> None:
            with self._state_lock:
                dialog_id = self.last_dialog_id
            if dialog_id:
                try:
                    dex_bridge.clear_heatmap(dialog_id)
                    dex_bridge.clear_wakatime(dialog_id)
                except Exception as exc:
                    log_once(self, "cache-clear-row", str(exc))
            self._rerender()

        run_on_ui_thread(refresh)
