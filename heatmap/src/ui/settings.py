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


def get_bindings_settings(plugin: Any) -> list[Any]:
    bound = str(plugin.get_setting(Keys.bound_login, "") or "").strip().lstrip("@")
    waka_bound = str(plugin.get_setting(Keys.waka_bound, "") or "").strip()
    rows: list[Any] = [Header(text=t("section_github"))]

    if bound:
        rows.append(Text(text=t("status_linked", bound)))
    else:
        rows.append(Text(text=t("link_action"), accent=True, on_click=plugin.link_github))

    rows.append(Text(text=t("link_check"), accent=True, on_click=plugin.check_link))
    if bound:
        rows.append(Text(text=t("unlink_action"), red=True, on_click=plugin.unlink_github))

    rows.append(Divider())
    rows.append(Header(text=t("section_wakatime")))

    # WakaTime: OAuth-токен вводится один раз и сразу уходит боту, локально не хранится.
    if waka_bound:
        rows.append(Text(text=t("waka_status_linked")))
    else:
        rows.append(
            Input(
                key=Keys.waka_key,
                text=t("waka_key_label"),
                default="",
                subtext=t("waka_key_hint"),
                on_change=plugin.link_wakatime,
            )
        )
    rows.append(Text(text=t("waka_check"), accent=True, on_click=plugin.check_wakatime))
    if waka_bound:
        rows.append(Text(text=t("waka_unlink_action"), red=True, on_click=plugin.unlink_wakatime))
    rows.append(Divider(text=t("waka_public_hint")))
    return rows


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
    if waka_bound:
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
    rows.append(Divider(text=t("section_profile_sync_hint")))
    rows.append(Text(text=t("sync_prefs_now"), accent=True, on_click=plugin.sync_prefs_now))
    return rows


def get_settings_list(plugin: Any) -> list[Any]:
    return [
        Text(text=t("settings_bindings"), create_sub_fragment=lambda: get_bindings_settings(plugin)),
        Text(text=t("settings_appearance"), create_sub_fragment=lambda: get_appearance_settings(plugin)),
        Divider(),
        Text(text=t("refresh_action"), accent=True, on_click=plugin.force_refresh),
        Text(text=t("tos_open"), on_click=plugin.open_tos),
        Text(text=t("clear_cache"), on_click=plugin.clear_cache),
    ]
