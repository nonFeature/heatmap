from typing import Any

from ui.settings import Divider, Header, Input, Selector, Text

from ..methods import t
from ..utils.dex_utils import CARD_ORDERS, VIEW_MODES, WAKA_DISPLAY_MODES


class Keys:
    bound_login = "bound_login"
    tos_accepted = "tos_accepted"
    view_mode = "view_mode"
    gh_view = "gh_view"
    waka_view = "waka_view"
    card_order = "card_order"
    waka_display = "waka_display"
    prefs_customized = "prefs_customized"
    waka_bound = "waka_bound"
    waka_key = "waka_key"


def _service_section(
    title: str,
    link_row: Any,
    bound_display: str,
    is_bound: bool,
    on_unlink: Any,
    hint: str | None = None,
) -> list[Any]:
    rows: list[Any] = [Header(text=title)]
    if is_bound:
        rows.append(Text(text=bound_display or t("status_linked"), icon="msg_text_check"))
    else:
        rows.append(link_row)
    if is_bound:
        rows.append(Text(text=t("unlink_action"), red=True, on_click=on_unlink))
    rows.append(Divider(text=hint) if hint else Divider())
    return rows


def get_bindings_settings(plugin: Any) -> list[Any]:
    bound = str(plugin.get_setting(Keys.bound_login, "") or "").strip().lstrip("@")
    waka_bound = str(plugin.get_setting(Keys.waka_bound, "") or "").strip()
    waka_display = ""
    if waka_bound:
        store = getattr(plugin, "store", None)
        if store is not None:
            try:
                waka_info = store.waka_data(waka_bound) or {}
                waka_username = str(waka_info.get("username") or "").strip().lstrip("@")
                waka_name = str(waka_info.get("display_name") or "").strip()
                waka_display = f"@{waka_username}" if waka_username else waka_name
            except Exception:
                waka_display = ""

    rows: list[Any] = []
    rows.extend(
        _service_section(
            title=t("section_github"),
            link_row=Text(text=t("link_action"), accent=True, on_click=plugin.link_github),
            bound_display=f"@{bound}" if bound else "",
            is_bound=bool(bound),
            on_unlink=getattr(plugin, "unlink_github", None),
        )
    )
    # WakaTime: OAuth-токен вводится один раз и сразу уходит боту, локально не хранится.
    rows.extend(
        _service_section(
            title=t("section_wakatime"),
            link_row=Input(
                key=Keys.waka_key,
                text=t("link_action"),
                default="",
                subtext=t("waka_key_hint"),
                on_change=plugin.link_wakatime,
            ),
            bound_display=waka_display,
            is_bound=bool(waka_bound),
            on_unlink=getattr(plugin, "unlink_wakatime", None),
            hint=t("waka_public_hint") if waka_bound else t("waka_unbound_hint"),
        )
    )
    return rows


def _read_setting_mode(plugin: Any, key: str, modes: tuple[str, ...]) -> str:
    try:
        idx = int(plugin.get_setting(key, 0) or 0)
    except (TypeError, ValueError):
        idx = 0
    return modes[idx] if 0 <= idx < len(modes) else modes[0]


def _legacy_view_default(plugin: Any) -> int:
    try:
        idx = int(plugin.get_setting(Keys.view_mode, 0) or 0)
    except (TypeError, ValueError):
        idx = 0
    return idx if 0 <= idx < len(VIEW_MODES) else 0


def get_appearance_settings(plugin: Any) -> list[Any]:
    # Оформление есть только у привязанных сервисов: нет привязки — нет настроек.
    bound = bool(str(plugin.get_setting(Keys.bound_login, "") or "").strip())
    waka_bound = bool(str(plugin.get_setting(Keys.waka_bound, "") or "").strip())
    waka_heatmap_on = _read_setting_mode(plugin, Keys.waka_display, WAKA_DISPLAY_MODES) != "stats"
    view_default = _legacy_view_default(plugin)
    rows: list[Any] = [Header(text=t("section_profile_style"))]
    if not bound and not waka_bound:
        rows.append(Text(text=t("appearance_needs_link")))
        return rows
    if bound:
        rows.append(
            Selector(
                key=Keys.gh_view,
                text=t("gh_view_label"),
                default=view_default,
                items=[t(f"view_{mode}") for mode in VIEW_MODES],
                on_change=plugin.gh_view_changed,
            )
        )
    if waka_bound and waka_heatmap_on:
        rows.append(
            Selector(
                key=Keys.waka_view,
                text=t("waka_view_label"),
                default=view_default,
                items=[t(f"view_{mode}") for mode in VIEW_MODES],
                on_change=plugin.waka_view_changed,
            )
        )
    if bound and waka_bound:
        rows.append(
            Selector(
                key=Keys.card_order,
                text=t("card_order_label"),
                default=0,
                items=[t(f"order_{mode}") for mode in CARD_ORDERS],
                on_change=plugin.card_order_changed,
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
            )
        )
    if bool(plugin.get_setting(Keys.prefs_customized, False)):
        rows.append(Divider())
        rows.append(Text(text=t("edit_reset"), red=True, on_click=plugin.reset_appearance))
    rows.append(Divider(text=t("section_profile_sync_hint")))
    return rows


def get_settings_list(plugin: Any) -> list[Any]:
    bound = bool(str(plugin.get_setting(Keys.bound_login, "") or "").strip())
    waka_bound = bool(str(plugin.get_setting(Keys.waka_bound, "") or "").strip())
    rows: list[Any] = [
        Text(text=t("settings_bindings"), create_sub_fragment=lambda: get_bindings_settings(plugin)),
        Text(text=t("settings_appearance"), create_sub_fragment=lambda: get_appearance_settings(plugin)),
        Divider(),
    ]
    if bound or waka_bound:
        rows.append(Text(text=t("link_check"), accent=True, on_click=plugin.check_bindings))
    rows.extend(
        [
            Text(text=t("refresh_action"), accent=True, on_click=plugin.force_refresh),
            Text(text=t("tos_open"), on_click=plugin.open_tos),
            Text(text=t("clear_cache"), on_click=plugin.clear_cache),
        ]
    )
    return rows
