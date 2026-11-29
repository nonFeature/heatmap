import threading
import time
from typing import Any

import client_utils
from android_utils import run_on_ui_thread
from base_plugin import BasePlugin
from client_utils import get_last_fragment
from hook_utils import find_class
from org.telegram.messenger.browser import Browser
from ui.alert import AlertDialogBuilder
from ui.bulletin import BulletinHelper

from .features.profile_heatmap import register_profile_heatmap
from .methods import get_system_language, t
from .ui.settings import Keys, get_settings_list
from .ui.tos import show_tos
from .utils.dex_utils import CARD_ORDERS, LABELS_MODES, SHAPES, VIEW_AUTO, VIEW_MODES, dex_bridge
from .utils.github import clean_login, fetch_contributions
from .utils.inline import INLINE_BOT, Cache, ask, parse_answer
from .utils.log_utils import log_event, log_once
from .utils.palette import accent_colors, argb
from .utils.plural import plural_index
from .utils.store import HeatmapStore
from .utils.wakatime import WakatimeProfileError, clean_waka_id, fetch_wakatime_stats, langs_string

REFRESH_INTERVAL = 600
ROWS = 7
NO_DAY = "."
LINK_POLL_INTERVAL = 5.0
LINK_POLL_TIMEOUT = 15 * 60
WAKA_TTL = 30 * 60

__id__ = "heatmap"
__name__ = "Heatmap"
try:
    from elyx import metainfo as _metainfo

    __version__ = str(_metainfo.get("version", "0.11"))
    __icon__ = str(_metainfo.get("icon", "nonPlugins/4"))
except Exception:
    __version__ = "0.11"
    __icon__ = "nonPlugins/4"


def _nonce() -> str:
    return str(int(time.time() * 1000))


def _fmt_hours(value: float) -> str:
    """Часы для карточки WakaTime: «1 234», «12», «3,5» — без лишних знаков."""
    if value >= 100:
        return f"{round(value):,d}".replace(",", " ")
    if value >= 10:
        return str(round(value))
    return f"{round(value, 1):.1f}".replace(".", ",")


def is_user_profile(dialog_id: int, user: Any) -> bool:
    if dialog_id <= 0 or user is None:
        return False
    return not bool(getattr(user, "bot", False))


class HeatmapConfig:
    __slots__ = ("bot", "card_order", "labels", "shape", "tos_accepted", "view_mode")

    def __init__(self) -> None:
        self.bot: str = INLINE_BOT
        self.tos_accepted: bool = False
        self.view_mode: str = VIEW_AUTO
        self.card_order: str = CARD_ORDERS[0]
        self.shape: str = SHAPES[0]
        self.labels: str = LABELS_MODES[0]


class GitHubHeatmapPlugin(BasePlugin):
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
        self.lookup_inflight: set[int] = set()
        self.waka_lookup = Cache()
        self.waka_inflight: set[int] = set()
        self._waka_stats: dict[str, dict] = {}
        self.waka_stats_inflight: set[str] = set()
        self.waka_pending: dict[str, set[int]] = {}
        self._link_stop: threading.Event | None = None
        self._code_dialog: Any = None
        self._tos_dialog: Any = None
        self._last_username: str | None = None
        self._usernames: dict[int, str] = {}
        self._accounts: dict[int, int | None] = {}
        self._generation = 0
        self._alive = False
        self._activated = False

    def refresh_config(self) -> None:
        self.config.bot = INLINE_BOT
        self.config.tos_accepted = bool(self.get_setting(Keys.tos_accepted, False))
        try:
            index = int(self.get_setting(Keys.view_mode, 0) or 0)
        except (TypeError, ValueError):
            index = 0
        if not 0 <= index < len(VIEW_MODES):
            index = 0
        self.config.view_mode = VIEW_MODES[index]
        for attr, modes, key in (
            ("card_order", CARD_ORDERS, Keys.card_order),
            ("shape", SHAPES, Keys.shape),
            ("labels", LABELS_MODES, Keys.labels),
        ):
            try:
                index = int(self.get_setting(key, 0) or 0)
            except (TypeError, ValueError):
                index = 0
            if not 0 <= index < len(modes):
                index = 0
            setattr(self.config, attr, modes[index])

    def _rerender(self) -> None:
        if not self._alive:
            return
        with self._state_lock:
            dialog_id = self.last_dialog_id
            username = self._last_username
            account = self._accounts.get(dialog_id)
        if dialog_id and username is not None:
            self._apply_profile(dialog_id, username, account=account, make_current=True)

    def _apply_view_mode(self) -> None:
        if not self._alive:
            return
        dex_bridge.set_view_mode(self.config.view_mode)
        self._rerender()

    def _apply_appearance(self) -> None:
        """Порядок карточек и внешний вид хитмапы — глобально, для всех диалогов."""
        if not self._alive:
            return
        dex_bridge.set_card_order(self.config.card_order)
        dex_bridge.set_appearance(self.config.shape, self.config.labels)

    def _apply_appearance_rerender(self) -> None:
        self._apply_appearance()
        self._rerender()

    def _make_edit_listener(self) -> Any:
        """java.lang.Runnable для Kotlin: зажатие карточки открывает редактор вида."""
        try:
            from java import dynamic_proxy
            from java.lang import Runnable

            plugin = self

            @dynamic_proxy(Runnable)
            class _EditRunnable:
                def run(self) -> None:
                    plugin._show_edit_dialog()

            return _EditRunnable()
        except Exception as exc:
            log_once(self, "edit-listener", str(exc))
            return None

    def _show_edit_dialog(self) -> None:
        def go() -> None:
            try:
                context = self._ui_context()
                if context is None:
                    return
                builder = AlertDialogBuilder(context)
                builder.set_title(t("edit_title"))
                builder.set_message(t("edit_message"))

                def open_order(dialog: Any, _which: int = 0) -> None:
                    dialog.dismiss()
                    self._option_dialog(
                        t("edit_order"),
                        [(t("order_github_first"), 0), (t("order_wakatime_first"), 1)],
                        Keys.card_order,
                    )

                def open_shape(dialog: Any, _which: int = 0) -> None:
                    dialog.dismiss()
                    self._option_dialog(
                        t("edit_shape"),
                        [(t("shape_round"), 0), (t("shape_square"), 1)],
                        Keys.shape,
                    )

                def open_labels(dialog: Any, _which: int = 0) -> None:
                    dialog.dismiss()
                    self._option_dialog(
                        t("edit_labels"),
                        [(t("labels_full"), 0), (t("labels_months"), 1), (t("labels_none"), 2)],
                        Keys.labels,
                    )

                builder.set_positive_button(t("edit_order"), open_order)
                builder.set_neutral_button(t("edit_shape"), open_shape)
                builder.set_negative_button(t("edit_labels"), open_labels)
                builder.set_cancelable(True)
                builder.show()
            except Exception as exc:
                log_event(self, "edit", f"dialog failed {exc!r}")

        run_on_ui_thread(go)

    def _option_dialog(self, title: str, options: list, key: str) -> None:
        """Диалог выбора варианта: кнопки positive/neutral/negative в порядке списка."""

        def go() -> None:
            try:
                context = self._ui_context()
                if context is None:
                    return
                builder = AlertDialogBuilder(context)
                builder.set_title(title)

                def make(index: int):
                    def chosen(dialog: Any, _which: int = 0) -> None:
                        dialog.dismiss()
                        self._edit_apply(key, index)

                    return chosen

                setters = (
                    builder.set_positive_button,
                    builder.set_neutral_button,
                    builder.set_negative_button,
                )
                for setter, (label, index) in zip(setters, options, strict=False):
                    setter(label, make(index))
                builder.set_cancelable(True)
                builder.show()
            except Exception as exc:
                log_event(self, "edit", f"dialog failed {exc!r}")

        run_on_ui_thread(go)

    def _edit_apply(self, key: str, index: int) -> None:
        try:
            self.set_setting(key, index, reload_settings=False)
        except Exception as exc:
            log_once(self, "edit-apply", str(exc))
            return
        self.refresh_config()
        self._apply_appearance_rerender()

    def _is_alive(self, generation: int) -> bool:
        return self._alive and generation == self._generation

    def _ensure_lookup(self, dialog_id: int, account: int | None = None) -> None:
        if not self._alive or not self.config.tos_accepted or dialog_id <= 0:
            return
        if self.lookup.get(dialog_id) is not False:
            return
        with self._state_lock:
            if dialog_id in self.lookup_inflight:
                return
            self.lookup_inflight.add(dialog_id)
            if account is None:
                account = self._accounts.get(dialog_id)
        generation = self._generation

        def work() -> None:
            login: str | None = None
            try:
                kind, value, _ = parse_answer(ask(self.config.bot, f"u {dialog_id} {_nonce()}", account=account))
                if kind == "login":
                    login = clean_login(value) or None
                    if login is None:
                        log_once(self, "inline-lookup", "bad login")
                elif kind == "err":
                    log_once(self, "inline-lookup", f"err={value}")
            except Exception as exc:
                log_once(self, "inline-lookup", str(exc))
            else:
                if self._is_alive(generation):
                    self.lookup.put(dialog_id, login)
                else:
                    login = None
            finally:
                with self._state_lock:
                    self.lookup_inflight.discard(dialog_id)
            if login and self._is_alive(generation):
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

    def _ensure_waka_lookup(self, dialog_id: int, account: int | None = None) -> None:
        if not self._alive or not self.config.tos_accepted or dialog_id <= 0:
            return
        if self.waka_lookup.get(dialog_id) is not False:
            return
        # Свой профиль: известный из настроек UUID экономит запрос боту.
        if dialog_id == self._current_user_id():
            bound = clean_waka_id(str(self.get_setting(Keys.waka_bound, "") or ""))
            if bound:
                self.waka_lookup.put(dialog_id, bound)
                return
        with self._state_lock:
            if dialog_id in self.waka_inflight:
                return
            self.waka_inflight.add(dialog_id)
            if account is None:
                account = self._accounts.get(dialog_id)
        generation = self._generation

        def work() -> None:
            waka_id: str | None = None
            try:
                kind, value, _ = parse_answer(ask(self.config.bot, f"u-wk {dialog_id} {_nonce()}", account=account))
                if kind == "wakatime":
                    waka_id = clean_waka_id(value) or None
                    if waka_id is None:
                        log_once(self, "waka-lookup", "bad uuid")
                elif kind == "err":
                    if value != "none":
                        log_once(self, "waka-lookup", f"err={value}")
                else:
                    log_once(self, "waka-lookup", f"kind={kind}")
            except Exception as exc:
                log_once(self, "waka-lookup", str(exc))
            else:
                if self._is_alive(generation):
                    self.waka_lookup.put(dialog_id, waka_id)
                else:
                    waka_id = None
            finally:
                with self._state_lock:
                    self.waka_inflight.discard(dialog_id)
            if waka_id and self._is_alive(generation):
                run_on_ui_thread(self._rerender)

        threading.Thread(target=work, daemon=True).start()

    def _apply_waka_slot(self, dialog_id: int, waka_id: str) -> None:
        with self._state_lock:
            self.waka_pending.setdefault(waka_id, set()).add(dialog_id)
            stats = self._waka_stats.get(waka_id)
        if stats is None:
            self.request_waka(waka_id)
            return
        self.push_waka(dialog_id, waka_id, stats)
        if int(time.time()) - int(stats.get("ts", 0) or 0) > WAKA_TTL:
            self.request_waka(waka_id)

    def push_waka(self, dialog_id: int, waka_id: str, stats: dict) -> None:
        if not self._alive:
            return
        try:
            total_hours = float(stats.get("total_seconds", 0.0)) / 3600.0
            daily_hours = float(stats.get("daily_average", 0.0)) / 3600.0
            username = str(stats.get("username") or "")
        except Exception as exc:
            log_once(self, "waka-push", str(exc))
            return
        total_text = t("waka_total", _fmt_hours(total_hours))
        daily_text = t("waka_daily", _fmt_hours(daily_hours))
        langs = langs_string(stats.get("languages") or [])
        dex_bridge.set_wakatime(dialog_id, username, total_text, daily_text, langs)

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
            if stats is not None and self._is_alive(generation):
                run_on_ui_thread(lambda: self.on_waka_fetched(waka_id, generation))

        threading.Thread(target=work, daemon=True).start()

    def on_waka_fetched(self, waka_id: str, generation: int) -> None:
        if not self._is_alive(generation):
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

    def decline_tos(self) -> None:
        self._alive = False
        self._generation += 1
        self._dismiss_tos_dialog()
        self._delete_self()

    def _dismiss_tos_dialog(self) -> None:
        dialog = self._tos_dialog
        self._tos_dialog = None
        if dialog is not None:
            try:
                dialog.dismiss()
            except Exception:
                pass

    def _delete_self(self) -> None:
        plugin_id = str(getattr(self, "id", "") or "heatmap")
        try:
            controller_cls = find_class("com.exteragram.messenger.plugins.PluginsController")
            controller = controller_cls.getInstance() if controller_cls is not None else None
            if controller is not None:
                controller.deletePlugin(plugin_id, None)
                return
        except Exception as exc:
            log_event(self, "tos", f"deletePlugin failed: {exc!r}")
        try:
            controller_cls = find_class("com.exteragram.messenger.plugins.PluginsController")
            controller = controller_cls.getInstance() if controller_cls is not None else None
            if controller is not None:
                controller.setPluginEnabled(plugin_id, False, None)
        except Exception as exc:
            log_once(self, "tos-disable", str(exc))

    def view_mode_changed(self, index: Any) -> None:
        self.refresh_config()
        run_on_ui_thread(self._apply_view_mode)

    def card_order_changed(self, index: Any) -> None:
        self.refresh_config()
        run_on_ui_thread(self._apply_appearance_rerender)

    def shape_changed(self, index: Any) -> None:
        self.refresh_config()
        run_on_ui_thread(self._apply_appearance_rerender)

    def labels_changed(self, index: Any) -> None:
        self.refresh_config()
        run_on_ui_thread(self._apply_appearance_rerender)

    def link_wakatime(self, *_args: Any, **_kwargs: Any) -> None:
        try:
            self._link_wakatime()
        except Exception as exc:
            log_event(self, "waka-link", f"crash {exc!r}")
            self._toast(t("waka_err_generic"), error=True)

    def _link_wakatime(self) -> None:
        if not bool(self.get_setting(Keys.tos_accepted, False)):
            self._toast(t("link_err_tos"), error=True)
            run_on_ui_thread(self.open_tos)
            return
        api_key = str(self.get_setting(Keys.waka_key, "") or "").strip()
        if not api_key:
            self._toast(t("waka_err_key"), error=True)
            return
        threading.Thread(target=self._link_waka_worker, args=(api_key,), daemon=True).start()

    def _link_waka_worker(self, api_key: str) -> None:
        generation = self._generation
        try:
            answer = ask(self.config.bot, f"l-wk {api_key} {_nonce()}")
        except Exception as exc:
            log_event(self, "waka-link", f"ask failed {exc!r}")
            self._toast(f"{t('link_err_net')} ({exc})", error=True)
            return
        kind, value, _ = parse_answer(answer)
        if not self._is_alive(generation):
            return
        if kind == "wakatime":
            waka_id = clean_waka_id(value)
            if not waka_id:
                self._toast(t("waka_err_generic"), error=True)
                return
            self.waka_lookup.clear()
            try:
                self.set_setting(Keys.waka_key, "", reload_settings=False)
            except Exception as exc:
                log_once(self, "waka-key-wipe", str(exc))
            self.set_setting(Keys.waka_bound, waka_id, reload_settings=False)
            self.refresh_config()
            my_id = self._current_user_id()
            if my_id > 0:
                self.waka_lookup.put(my_id, waka_id)
                self._waka_stats.pop(waka_id, None)
            run_on_ui_thread(self._rerender)
            self._toast(t("waka_linked"), error=False)
            return
        self._toast(self._waka_error(kind, value), error=True)

    def unlink_wakatime(self, *_args: Any, **_kwargs: Any) -> None:
        threading.Thread(target=self._unlink_waka_worker, daemon=True).start()

    def _unlink_waka_worker(self) -> None:
        generation = self._generation
        try:
            answer = ask(self.config.bot, f"d-wk {_nonce()}")
        except Exception as exc:
            log_event(self, "waka-unlink", f"ask failed {exc!r}")
            self._toast(f"{t('link_err_net')} ({exc})", error=True)
            return
        kind, value, _ = parse_answer(answer)
        if not self._is_alive(generation):
            return
        self.waka_lookup.clear()
        if kind == "deleted":
            try:
                self.set_setting(Keys.waka_bound, "", reload_settings=False)
            except Exception as exc:
                log_once(self, "waka-bound-wipe", str(exc))
            self.refresh_config()
            my_id = self._current_user_id()
            if my_id > 0:
                run_on_ui_thread(lambda did=my_id: dex_bridge.clear_wakatime(did))
            self._toast(t("waka_unlinked"), error=False)
        elif kind == "err" and value == "none":
            self._toast(t("waka_none"), error=True)
        elif kind == "err":
            self._toast(self._waka_error(kind, value), error=True)
        else:
            self._toast(t("waka_err_generic"), error=True)
        run_on_ui_thread(self._rerender)

    def _waka_error(self, kind: str, value: str = "") -> str:
        reason = value if kind == "err" else kind
        known = {
            "token": t("waka_err_token"),
            "key": t("waka_err_key"),
            "ratelimit": t("link_err_ratelimit"),
            "wakatime": t("waka_err_net"),
            "disabled": t("link_err_disabled"),
            "db": t("waka_err_generic"),
        }
        return known.get(reason, t("waka_err_generic"))

    def link_github(self, *_args: Any, **_kwargs: Any) -> None:
        try:
            self._link_github()
        except Exception as exc:
            log_event(self, "link", f"crash {exc!r}")
            self._toast(t("link_err_generic"), error=True)

    def _link_github(self) -> None:
        if not bool(self.get_setting(Keys.tos_accepted, False)):
            self._toast(t("link_err_tos"), error=True)
            run_on_ui_thread(self.open_tos)
            return
        if self._link_stop is not None:
            stale = time.time() - getattr(self, "_link_started", 0.0) > LINK_POLL_TIMEOUT + 60
            if not stale:
                self._toast(t("link_pending"), error=False)
                return
            self._link_stop = None
        stop = threading.Event()
        self._link_stop = stop
        self._link_started = time.time()
        self._toast(t("link_started"), error=False)
        threading.Thread(target=self._link_worker, args=(stop,), daemon=True).start()

    def check_link(self, *_args: Any, **_kwargs: Any) -> None:
        threading.Thread(target=self._check_worker, daemon=True).start()

    def _check_worker(self) -> None:
        generation = self._generation
        try:
            answer = ask(self.config.bot, f"c {_nonce()}")
        except Exception as exc:
            log_event(self, "check", f"failed {exc!r}")
            self._toast(f"{t('link_err_net')} ({exc})", error=True)
            return
        kind, value, _ = parse_answer(answer)
        if not self._is_alive(generation):
            return
        if kind == "login":
            login = clean_login(value)
            if not login:
                self._toast(t("link_err_login"), error=True)
                return
            self.lookup.clear()
            self.refresh_config()
            self._set_bound(login)
            self._dismiss_code_dialog()
            run_on_ui_thread(self._rerender)
            self._toast(t("link_ok", login), error=False)
            return
        if kind == "pending":
            self._toast(t("link_pending_min", value) if value.isdigit() else t("link_pending"), error=False)
            return
        reason = value if kind == "err" else kind
        if reason in ("none", "expired", "mismatch", "deleted"):
            self._set_bound("")
        self._toast(self._link_error(kind, value), error=True)

    def unlink_github(self, *_args: Any, **_kwargs: Any) -> None:
        threading.Thread(target=self._unlink_worker, daemon=True).start()

    def _link_worker(self, stop: threading.Event) -> None:
        try:
            self._link_worker_inner(stop)
        finally:
            if self._link_stop is stop:
                self._link_stop = None

    def _link_worker_inner(self, stop: threading.Event) -> None:
        generation = self._generation
        try:
            answer = ask(self.config.bot, f"l {_nonce()}")
        except Exception as exc:
            log_event(self, "link", f"ask failed: {exc!r}")
            self._link_finish(f"{t('link_err_net')} ({exc})", error=True)
            return
        kind, value, extra = parse_answer(answer)
        if not self._is_alive(generation):
            return
        if kind != "code":
            self._link_finish(self._link_error(kind, value), error=True)
            return

        self._copy_code(value)
        self._show_code(value, extra or "https://github.com/login/device")

        polls = 0
        deadline = time.time() + LINK_POLL_TIMEOUT
        while not stop.is_set() and self._is_alive(generation) and time.time() < deadline:
            if stop.wait(LINK_POLL_INTERVAL):
                break
            try:
                answer = ask(self.config.bot, f"c {_nonce()}")
            except Exception as exc:
                log_once(self, "link-poll", str(exc))
                continue
            kind, value, _ = parse_answer(answer)
            polls += 1
            if not self._is_alive(generation):
                return
            if kind == "pending":
                if value == "slow":
                    # GitHub просит реже: пропускаем лишний такт, иначе он бесконечно отвечает slow_down.
                    if stop.wait(LINK_POLL_INTERVAL * 2):
                        break
                    continue
                continue
            if kind == "login":
                login = clean_login(value)
                if not login:
                    self._link_finish(t("link_err_login"), error=True)
                    return
                self.lookup.clear()
                self.refresh_config()
                self._set_bound(login)
                run_on_ui_thread(self._rerender)
                self._link_finish(t("link_ok", login), error=False)
                return
            self._link_finish(self._link_error(kind, value), error=True)
            return
        self._link_finish(t("link_err_timeout"), error=True)

    def _unlink_worker(self) -> None:
        generation = self._generation
        try:
            answer = ask(self.config.bot, f"d {_nonce()}")
        except Exception as exc:
            log_event(self, "unlink", f"ask failed {exc!r}")
            self._toast(f"{t('link_err_net')} ({exc})", error=True)
            return
        kind, value, _ = parse_answer(answer)
        if not self._is_alive(generation):
            return
        self.lookup.clear()
        if kind == "deleted":
            self.refresh_config()
            self._set_bound("")
            my_id = self._current_user_id()
            if my_id > 0:
                run_on_ui_thread(lambda did=my_id: dex_bridge.clear_heatmap(did))
            self._toast(t("unlink_ok"), error=False)
        elif kind == "err":
            self._toast(self._link_error(kind, value), error=True)
        else:
            self._toast(t("unlink_none"), error=True)
        run_on_ui_thread(self._rerender)

    def _link_error(self, kind: str, value: str = "") -> str:
        reason = value if kind == "err" else kind
        known = {
            "disabled": t("link_err_disabled"),
            "taken": t("link_err_taken"),
            "already": t("link_err_already"),
            "mismatch": t("link_err_mismatch"),
            "expired": t("link_err_expired"),
            "none": t("link_err_none"),
            "ratelimit": t("link_err_ratelimit"),
            "device": t("link_err_device"),
            "github": t("link_err_github_net"),
            "login": t("link_err_login"),
        }
        return known.get(reason, t("link_err_generic"))

    def _link_finish(self, message: str, error: bool = True) -> None:
        self._link_stop = None
        self._dismiss_code_dialog()
        if not self._alive:
            return
        self._toast(message, error)

    def _dismiss_code_dialog(self) -> None:
        def go() -> None:
            dialog = self._code_dialog
            self._code_dialog = None
            if dialog is not None:
                try:
                    dialog.dismiss()
                except Exception:
                    pass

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

    def _show_code(self, code: str, url: str) -> None:
        def go() -> None:
            try:
                fragment = get_last_fragment()
                activity = fragment.getParentActivity() if fragment is not None else None
                if activity is None:
                    return
                previous = self._code_dialog
                self._code_dialog = None
                if previous is not None:
                    try:
                        previous.dismiss()
                    except Exception:
                        pass
                builder = AlertDialogBuilder(activity)
                builder.set_title(t("link_code_title"))
                builder.set_message(code + "\n\n" + t("link_code_hint"))

                def open_page(dialog: Any, _which: int = 0) -> None:
                    self._open_url(url)
                    dialog.dismiss()

                def close_page(dialog: Any, _which: int = 0) -> None:
                    dialog.dismiss()

                builder.set_positive_button(t("link_open"), open_page)
                builder.set_negative_button(t("tos_close"), close_page)
                self._code_dialog = builder.show()
            except Exception as exc:
                log_event(self, "link", f"code dialog failed {exc!r}")

        run_on_ui_thread(go)

    def _copy_code(self, code: str) -> None:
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
                clipboard.setPrimaryClip(clip_class.newPlainText("gh_heatmap", str(code)))
            except Exception as exc:
                log_once(self, "copy-code", str(exc))

        run_on_ui_thread(go)

    def _open_url(self, url: str) -> None:
        def go() -> None:
            try:
                intent_class = find_class("android.content.Intent")
                uri_class = find_class("android.net.Uri")
                context = self._ui_context()
                if intent_class is not None and uri_class is not None and context is not None:
                    intent = intent_class(intent_class.ACTION_VIEW)
                    intent.setData(uri_class.parse(url))
                    intent.setFlags(0x10000000)
                    context.startActivity(intent)
                    return
            except Exception as exc:
                log_once(self, "open-intent", str(exc))
            try:
                context = self._ui_context()
                if context is not None:
                    Browser.openUrl(context, url)
            except Exception as exc:
                log_once(self, "open-url", str(exc))

        run_on_ui_thread(go)

    def on_plugin_load(self) -> None:
        self._generation += 1
        self._alive = True
        self._activated = False
        self._tos_dialog = None
        self.refresh_config()
        if self.config.tos_accepted:
            self._activate()
            return
        if self._has_local_profile():
            self.set_setting(Keys.tos_accepted, True, reload_settings=True)
            self.refresh_config()
            self._activate()
            return
        generation = self._generation
        run_on_ui_thread(lambda: self._present_tos_when_ready(generation))

    def _activate(self) -> None:
        if not self._alive or not self.config.tos_accepted or self._activated:
            return
        self._activated = True
        dex_bridge.load(self)
        self.register_hooks()
        dex_bridge.set_card_order(self.config.card_order)
        dex_bridge.set_appearance(self.config.shape, self.config.labels)
        dex_bridge.set_edit_listener(self._make_edit_listener())
        try:
            fragment = get_last_fragment()
            if fragment is not None and str(fragment.getClass().getName()).endswith("ProfileActivity"):
                self.handle_profile(fragment)
        except Exception:
            pass

    def _has_local_profile(self) -> bool:
        return bool(clean_login(str(self.get_setting(Keys.bound_login, "") or "")))

    def _current_user_id(self) -> int:
        try:
            get_cfg = getattr(client_utils, "get_user_config", None)
            if get_cfg is not None:
                user_config = get_cfg()
                if user_config is not None:
                    return int(user_config.getClientUserId() or 0)
        except Exception as exc:
            log_once(self, "self-uid", str(exc))
        try:
            cfg_cls = find_class("org.telegram.messenger.UserConfig")
            if cfg_cls is not None:
                user_config = cfg_cls.getInstance(int(getattr(cfg_cls, "selectedAccount", 0) or 0))
                if user_config is not None:
                    return int(user_config.getClientUserId() or 0)
        except Exception as exc:
            log_once(self, "self-uid-fallback", str(exc))
        return 0

    def _sync_existing_profile(self, generation: int) -> None:
        if not self._is_alive(generation) or not self.config.tos_accepted:
            return
        my_id = self._current_user_id()
        found_login = ""
        if my_id > 0:
            try:
                kind, value, _ = parse_answer(ask(self.config.bot, f"u {my_id} {_nonce()}"))
                if kind == "login":
                    found_login = clean_login(value)
            except Exception as exc:
                log_once(self, "tos-profile-check", str(exc))
        if not self._is_alive(generation) or not found_login:
            return
        run_on_ui_thread(lambda: self._apply_synced_profile(my_id, found_login, generation))

    def _apply_synced_profile(self, my_id: int, login: str, generation: int) -> None:
        if not self._is_alive(generation):
            return
        self.lookup.put(my_id, login)
        self._set_bound(login)
        self._rerender()

    def _present_tos_when_ready(self, generation: int, attempt: int = 0) -> None:
        if not self._is_alive(generation) or self.config.tos_accepted:
            return
        if show_tos(self):
            return
        if attempt < 15:
            run_on_ui_thread(lambda: self._present_tos_when_ready(generation, attempt + 1), delay=400)

    def on_plugin_unload(self) -> None:
        self._alive = False
        self._activated = False
        self._generation += 1
        self._stop_autorefresh()
        if self._link_stop is not None:
            self._link_stop.set()
            self._link_stop = None
        self._dismiss_code_dialog()
        self._dismiss_tos_dialog()
        dex_bridge.unload()
        self.store.clear_memory()
        with self._state_lock:
            self.inflight.clear()
            self.pending.clear()
            self.lookup_inflight.clear()
            self.waka_lookup.clear()
            self.waka_inflight.clear()
            self.waka_stats_inflight.clear()
            self.waka_pending.clear()
            self._waka_stats.clear()
            self._usernames.clear()
            self._accounts.clear()

    def create_settings(self) -> list[Any]:
        return get_settings_list(self)

    def register_hooks(self) -> None:
        register_profile_heatmap(self)

    def handle_profile(self, activity: Any) -> None:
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

        account: int | None = None
        try:
            account = int(activity.getCurrentAccount())
        except Exception:
            account = None

        user = self._user(activity, dialog_id, account)
        if not is_user_profile(dialog_id, user):
            return

        username = getattr(user, "username", "") or ""
        with self._state_lock:
            self._last_username = username
            self.last_dialog_id = dialog_id
            self._usernames[dialog_id] = username
            self._accounts[dialog_id] = account
        self._apply_profile(dialog_id, username, account=account, make_current=True)

    def _apply_profile(self, dialog_id: int, username: str, account: int | None = None, make_current: bool = True) -> None:
        if not self._alive:
            return
        self._ensure_lookup(dialog_id, account=account)
        login = self.lookup.get(dialog_id)
        if login is None:
            dex_bridge.clear_heatmap(dialog_id)
        elif isinstance(login, str) and login:
            login = clean_login(login)
            if login:
                self._apply_github_slot(dialog_id, login, make_current)
        # WakaTime-карточка независима от GitHub: пустой login не должен глушить вторую карточку.
        self._ensure_waka_lookup(dialog_id, account=account)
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

        data = self.store.data(login)
        if data is None:
            self.request(login)
            return
        self.push(dialog_id, login, data)
        if not self.store.is_fresh(data):
            self.request(login)

    def _user(self, activity: Any, dialog_id: int, account: int | None = None) -> Any:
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
    def levels_string(data: dict) -> str:
        # Tail days of the current week stay NO_DAY so future squares are omitted.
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
            levels = self.levels_string(data)
        except Exception as exc:
            log_once(self, "levels", str(exc))
            return
        cols = int(data.get("cols", 0))
        total = int(data.get("total", -1))
        caption = ""
        if total >= 0:
            forms = (t("contrib_one"), t("contrib_few"), t("contrib_many"))
            caption = t("heatmap_caption", total, forms[plural_index(total, get_system_language())])
        palette = ",".join("#{:02x}{:02x}{:02x}".format(*color) for color in self.theme_palette())
        start = str(data.get("start", "") or "")
        dex_bridge.set_heatmap(dialog_id, login, cols, levels, total, palette, caption, start, self.config.view_mode)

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
            if not self._is_alive(generation):
                return
            if data is not None:
                self.store.remember(login, data)
            run_on_ui_thread(lambda: self.on_fetched(login, data, generation))

        threading.Thread(target=work, daemon=True).start()

    def on_fetched(self, login: str, data: dict | None, generation: int) -> None:
        if not self._is_alive(generation):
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
        data = self.store.data(login)
        age = time.time() - float((data or {}).get("ts", 0))
        if data is not None and age < REFRESH_INTERVAL:
            return
        self.request(login)

    def theme_palette(self) -> list[tuple[int, int, int]]:
        try:
            theme = find_class("org.telegram.ui.ActionBar.Theme")
            if theme is None:
                return []
            background = argb(theme.getColor(theme.key_windowBackgroundWhite))
            foreground = argb(theme.getColor(theme.key_windowBackgroundWhiteBlackText))
            accent = argb(theme.getColor(theme.key_featuredStickers_addButton))
        except Exception as exc:
            log_once(self, "palette", str(exc))
            return []
        return accent_colors(background, foreground, accent)

    def clear_cache(self, *_args: Any, **_kwargs: Any) -> None:
        try:
            removed = self.store.clear()
        except Exception as exc:
            log_event(self, "cache", f"store clear failed {exc!r}")
            removed = 0
        try:
            self.lookup.clear()
            with self._state_lock:
                self.lookup_inflight.clear()
        except Exception as exc:
            log_event(self, "cache", f"lookup clear failed {exc!r}")
        try:
            with self._state_lock:
                self.pending.clear()
        except Exception as exc:
            log_event(self, "cache", f"pending clear failed {exc!r}")
        self._toast(t("cache_cleared", removed), error=False)

        def refresh() -> None:
            with self._state_lock:
                dialog_id = self.last_dialog_id
            if dialog_id:
                try:
                    dex_bridge.clear_heatmap(dialog_id)
                except Exception as exc:
                    log_once(self, "cache-clear-row", str(exc))
            self._rerender()

        run_on_ui_thread(refresh)
