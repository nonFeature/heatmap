from collections.abc import Callable
from typing import Any, NamedTuple

from ui.settings import Divider, Header, Selector

from ..methods import t
from ..utils.dex_utils import CARD_ORDERS, PALETTES, VIEW_MODES, WAKA_DISPLAY_MODES
from ..utils.github import clean_display_name
from .settings_icons import Text


class Keys:
    bound_login = "bound_login"
    tos_accepted = "tos_accepted"
    gh_view = "gh_view_v2"
    waka_view = "waka_view_v2"
    card_order = "card_order"
    waka_display = "waka_display"
    prefs_customized = "prefs_customized"
    waka_bound = "waka_bound"
    gh_palette = "gh_palette"
    wk_palette = "wk_palette"
    account_profiles = "account_profiles_v1"

    page_bindings = "heatmap_bindings"
    page_appearance = "heatmap_appearance"
    page_sources = "heatmap_sources"
    source_plugin = "heatmap_source_plugin"
    source_bot = "heatmap_source_bot"
    source_worker = "heatmap_source_worker"
    action_check = "heatmap_check"
    action_tos = "heatmap_tos"
    action_cache = "heatmap_cache"
    action_reset = "heatmap_reset"
    link_github = "heatmap_link_github"
    reopen_github = "heatmap_reopen_github"
    cancel_github = "heatmap_cancel_github"
    unlink_github = "heatmap_unlink_github"
    link_wakatime = "heatmap_link_wakatime"
    reopen_wakatime = "heatmap_reopen_wakatime"
    cancel_wakatime = "heatmap_cancel_wakatime"
    unlink_wakatime = "heatmap_unlink_wakatime"


class PendingLink(NamedTuple):
    provider: str
    reopen: Callable[..., None] | None = None
    cancel: Callable[..., None] | None = None


def _link_rows(plugin: Any, provider: str) -> list[Any]:
    pending = getattr(plugin, "pending_link", None)
    github = provider == "github"
    if pending and pending.provider == provider:
        if pending.cancel is None:
            return [Text(text=t("link_cancelling"), icon="msg_cancel")]
        cancel_alias = Keys.cancel_github if github else Keys.cancel_wakatime
        rows = []
        if pending.reopen is not None:
            reopen_alias = Keys.reopen_github if github else Keys.reopen_wakatime
            rows.append(Text(text=t("link_reopen"), icon="msg_link2", link_alias=reopen_alias, accent=True, on_click=pending.reopen))
        rows.append(Text(text=t("link_cancel"), icon="msg_cancel", link_alias=cancel_alias, red=True, on_click=pending.cancel))
        return rows
    link_alias, on_link = (Keys.link_github, plugin.link_github) if github else (Keys.link_wakatime, plugin.link_wakatime)
    return [Text(text=t("link_action"), icon="msg_link2", link_alias=link_alias, accent=True, on_click=on_link)]


def _service_section(
    title: str,
    link_rows: list[Any],
    bound_display: str,
    is_bound: bool,
    on_unlink: Any,
    unlink_alias: str,
    hints: tuple[str, ...] = (),
) -> list[Any]:
    rows: list[Any] = [Header(text=title)]
    if is_bound:
        rows.append(Text(text=bound_display or t("status_linked"), icon="msg_text_check"))
        rows.append(Text(text=t("unlink_action"), icon="msg_delete", link_alias=unlink_alias, red=True, on_click=on_unlink))
    else:
        rows.extend(link_rows)
    for hint in hints:
        rows.append(Divider(text=hint))
    if not hints:
        rows.append(Divider())
    return rows


def get_bindings_settings(plugin: Any) -> list[Any]:
    bound = str(plugin.get_setting(Keys.bound_login, "") or "").strip().lstrip("@")
    waka_bound = str(plugin.get_setting(Keys.waka_bound, "") or "").strip()
    waka_info: dict[str, Any] = {}
    waka_display = ""
    if waka_bound:
        store = getattr(plugin, "store", None)
        if store is not None:
            try:
                waka_info = store.waka_data(waka_bound) or {}
                waka_username = clean_display_name(waka_info.get("username")).lstrip("@")
                waka_name = clean_display_name(waka_info.get("display_name"))
                waka_display = waka_username or waka_name
            except Exception:
                waka_display = ""
    waka_ok = bool(waka_info.get("profile_ok"))

    rows: list[Any] = []
    rows.extend(
        _service_section(
            title=t("section_github"),
            link_rows=_link_rows(plugin, "github") if not bound else [],
            bound_display=bound,
            is_bound=bool(bound),
            on_unlink=getattr(plugin, "unlink_github", None),
            unlink_alias=Keys.unlink_github,
        )
    )
    waka_hints: list[str] = []
    if not waka_bound:
        waka_hints = [t("waka_link_hint"), t("waka_public_hint")]
    elif not waka_ok:
        waka_hints = [t("waka_public_hint")]
    rows.extend(
        _service_section(
            title=t("section_wakatime"),
            link_rows=_link_rows(plugin, "wakatime") if not waka_bound else [],
            bound_display=waka_display,
            is_bound=bool(waka_bound),
            on_unlink=getattr(plugin, "unlink_wakatime", None),
            unlink_alias=Keys.unlink_wakatime,
            hints=tuple(waka_hints),
        )
    )
    return rows


def _setting_index(plugin: Any, key: str, size: int) -> int:
    try:
        idx = int(plugin.get_setting(key, 0) or 0)
    except (TypeError, ValueError):
        idx = 0
    return idx if 0 <= idx < size else 0


def palette_modes(plugin: Any) -> tuple[str, ...]:
    has_premium = getattr(plugin, "has_premium", None)
    if callable(has_premium) and has_premium():
        return PALETTES
    return tuple(mode for mode in PALETTES if mode != "profile")


def get_appearance_settings(plugin: Any) -> list[Any]:
    bound = bool(str(plugin.get_setting(Keys.bound_login, "") or "").strip())
    waka_bound = bool(str(plugin.get_setting(Keys.waka_bound, "") or "").strip())
    waka_heatmap_on = WAKA_DISPLAY_MODES[_setting_index(plugin, Keys.waka_display, len(WAKA_DISPLAY_MODES))] != "stats"
    rows: list[Any] = []
    if not bound and not waka_bound:
        rows.append(Text(text=t("appearance_needs_link")))
        return rows
    if bound:
        rows.append(
            Selector(
                key=Keys.gh_view,
                text=t("gh_view_label"),
                default=1,
                items=[t(f"view_{mode}") for mode in VIEW_MODES],
                on_change=plugin.gh_view_changed,
                link_alias=Keys.gh_view,
            )
        )
    if waka_bound and waka_heatmap_on:
        rows.append(
            Selector(
                key=Keys.waka_view,
                text=t("waka_view_label"),
                default=1,
                items=[t(f"view_{mode}") for mode in VIEW_MODES],
                on_change=plugin.waka_view_changed,
                link_alias=Keys.waka_view,
            )
        )
    if rows:
        rows.append(Divider())
    modes = palette_modes(plugin)
    palette_items = [t(f"palette_{mode}") for mode in modes]
    if bound:
        rows.append(
            Selector(
                key=Keys.gh_palette,
                text=t("palette_gh_label"),
                default=_setting_index(plugin, Keys.gh_palette, len(modes)),
                items=palette_items,
                on_change=plugin.gh_palette_changed,
                link_alias=Keys.gh_palette,
            )
        )
    if waka_bound and waka_heatmap_on:
        rows.append(
            Selector(
                key=Keys.wk_palette,
                text=t("palette_wk_label"),
                default=_setting_index(plugin, Keys.wk_palette, len(modes)),
                items=palette_items,
                on_change=plugin.wk_palette_changed,
                link_alias=Keys.wk_palette,
            )
        )
    if rows and waka_bound:
        rows.append(Divider())
    if bound and waka_bound:
        rows.append(
            Selector(
                key=Keys.card_order,
                text=t("card_order_label"),
                default=0,
                items=[t(f"order_{mode}") for mode in CARD_ORDERS],
                on_change=plugin.card_order_changed,
                link_alias=Keys.card_order,
            )
        )
    if waka_bound:
        rows.append(
            Selector(
                key=Keys.waka_display,
                text=t("waka_display_label"),
                default=0,
                items=[t(f"waka_display_{mode}") for mode in WAKA_DISPLAY_MODES],
                on_change=plugin.waka_display_changed,
                link_alias=Keys.waka_display,
            )
        )
    if bool(plugin.get_setting(Keys.prefs_customized, False)):
        rows.append(Divider())
        rows.append(
            Text(
                text=t("edit_reset"),
                icon="msg_delete",
                link_alias=Keys.action_reset,
                red=True,
                on_click=plugin.reset_appearance,
            )
        )
    return rows


def get_sources_settings(plugin: Any) -> list[Any]:
    return [
        Text(
            text=t("source_plugin"),
            icon="msg_plugins",
            link_alias=Keys.source_plugin,
            on_click=lambda _view, **_kwargs: plugin._open_card_url("https://github.com/nonFeature/heatmap"),
        ),
        Text(
            text=t("source_bot"),
            icon="msg_bot",
            link_alias=Keys.source_bot,
            on_click=lambda _view, **_kwargs: plugin._open_card_url("https://github.com/nonFeature/heatbot"),
        ),
        Text(
            text=t("source_worker"),
            icon="asset:svg/cw.svg",
            link_alias=Keys.source_worker,
            on_click=lambda _view, **_kwargs: plugin._open_card_url("https://github.com/nonFeature/heatbot-worker"),
        ),
    ]


def get_settings_list(plugin: Any) -> list[Any]:
    bound = bool(str(plugin.get_setting(Keys.bound_login, "") or "").strip())
    waka_bound = bool(str(plugin.get_setting(Keys.waka_bound, "") or "").strip())
    rows: list[Any] = [
        Header(text=t("settings_header")),
        Text(
            text=t("settings_bindings"),
            icon="msg_contacts",
            link_alias=Keys.page_bindings,
            create_sub_fragment=lambda: get_bindings_settings(plugin),
        ),
        Text(
            text=t("settings_appearance"),
            icon="msg_theme",
            link_alias=Keys.page_appearance,
            create_sub_fragment=lambda: get_appearance_settings(plugin),
        ),
        Divider(),
        Header(text=t("other_header")),
    ]
    if bound or waka_bound:
        rows.append(
            Text(
                text=t("link_check"),
                icon="msg_text_check",
                link_alias=Keys.action_check,
                accent=True,
                on_click=plugin.check_bindings,
            )
        )
    rows.extend(
        [
            Text(
                text=t("settings_sources"),
                icon="asset:svg/gh.svg",
                link_alias=Keys.page_sources,
                create_sub_fragment=lambda: get_sources_settings(plugin),
            ),
            Text(text=t("tos_open"), icon="msg_log", link_alias=Keys.action_tos, on_click=plugin.open_tos),
            Text(text=t("clear_cache"), icon="msg_delete", link_alias=Keys.action_cache, on_click=plugin.clear_cache, red=True),
        ]
    )
    return rows
