from typing import Any

from ui.settings import Divider, Header, Selector, Text

from ..methods import t
from ..utils.dex_utils import CARD_ORDERS, PALETTES, VIEW_MODES, WAKA_DISPLAY_MODES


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
    view_order = "view_order"
    gh_palette = "gh_palette"
    wk_palette = "wk_palette"
    palette_order = "palette_order"
    legacy_palette = "palette"

    # Алиасы для поиска настроек и копирования диплинка долгим тапом.
    page_bindings = "heatmap_bindings"
    page_appearance = "heatmap_appearance"
    action_check = "heatmap_check"
    action_refresh = "heatmap_refresh"
    action_tos = "heatmap_tos"
    action_cache = "heatmap_cache"
    action_reset = "heatmap_reset"
    link_github = "heatmap_link_github"
    unlink_github = "heatmap_unlink_github"
    link_wakatime = "heatmap_link_wakatime"
    unlink_wakatime = "heatmap_unlink_wakatime"


def _service_section(
    title: str,
    link_row: Any,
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
        rows.append(link_row)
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
                waka_username = str(waka_info.get("username") or "").strip().lstrip("@")
                waka_name = str(waka_info.get("display_name") or "").strip()
                waka_display = f"@{waka_username}" if waka_username else waka_name
            except Exception:
                waka_display = ""
    if "profile_ok" in waka_info:
        waka_ok = bool(waka_info["profile_ok"])
    else:
        # Старый кеш без флага: heatmap был только при открытом профиле.
        waka_ok = bool(waka_info.get("heatmap"))

    rows: list[Any] = []
    rows.extend(
        _service_section(
            title=t("section_github"),
            link_row=Text(text=t("link_action"), icon="msg_link2", link_alias=Keys.link_github, accent=True, on_click=plugin.link_github),
            bound_display=f"@{bound}" if bound else "",
            is_bound=bool(bound),
            on_unlink=getattr(plugin, "unlink_github", None),
            unlink_alias=Keys.unlink_github,
        )
    )
    # OAuth-подсказка нужна только пока привязки нет; про профиль — пока он не в порядке.
    waka_hints: list[str] = []
    if not waka_bound:
        waka_hints = [t("waka_key_hint"), t("waka_public_hint")]
    elif not waka_ok:
        waka_hints = [t("waka_public_hint")]
    # WakaTime: OAuth-токен вводится один раз и сразу уходит боту, локально не хранится.
    rows.extend(
        _service_section(
            title=t("section_wakatime"),
            link_row=Text(
                text=t("link_action"),
                icon="msg_link2",
                link_alias=Keys.link_wakatime,
                accent=True,
                on_click=plugin.prompt_wakatime,
            ),
            bound_display=waka_display,
            is_bound=bool(waka_bound),
            on_unlink=getattr(plugin, "unlink_wakatime", None),
            unlink_alias=Keys.unlink_wakatime,
            hints=tuple(waka_hints),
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


def _setting_index(plugin: Any, key: str, size: int) -> int:
    try:
        idx = int(plugin.get_setting(key, 0) or 0)
    except (TypeError, ValueError):
        idx = 0
    return idx if 0 <= idx < size else 0


def _palette_modes(plugin: Any) -> tuple[str, ...]:
    # «Из профиля» — только для Telegram Premium: без него peer-цвета нет.
    has_premium = getattr(plugin, "has_premium", None)
    if callable(has_premium) and has_premium():
        return PALETTES
    return tuple(mode for mode in PALETTES if mode != "profile")


def get_appearance_settings(plugin: Any) -> list[Any]:
    # Оформление есть только у привязанных сервисов: нет привязки — нет настроек.
    bound = bool(str(plugin.get_setting(Keys.bound_login, "") or "").strip())
    waka_bound = bool(str(plugin.get_setting(Keys.waka_bound, "") or "").strip())
    waka_heatmap_on = _read_setting_mode(plugin, Keys.waka_display, WAKA_DISPLAY_MODES) != "stats"
    view_default = _legacy_view_default(plugin)
    rows: list[Any] = []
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
                link_alias=Keys.gh_view,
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
                link_alias=Keys.waka_view,
            )
        )
    palette_modes = _palette_modes(plugin)
    palette_items = [t(f"palette_{mode}") for mode in palette_modes]
    if bound:
        rows.append(
            Selector(
                key=Keys.gh_palette,
                text=t("palette_gh_label"),
                default=_setting_index(plugin, Keys.gh_palette, len(palette_modes)),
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
                default=_setting_index(plugin, Keys.wk_palette, len(palette_modes)),
                items=palette_items,
                on_change=plugin.wk_palette_changed,
                link_alias=Keys.wk_palette,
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


def get_settings_list(plugin: Any) -> list[Any]:
    bound = bool(str(plugin.get_setting(Keys.bound_login, "") or "").strip())
    waka_bound = bool(str(plugin.get_setting(Keys.waka_bound, "") or "").strip())
    rows: list[Any] = [
        Text(
            text=t("settings_bindings"),
            icon="msg_contacts",
            link_alias=Keys.page_bindings,
            create_sub_fragment=lambda: get_bindings_settings(plugin),
        ),
        Text(
            text=t("settings_appearance"),
            icon="msg_media",
            link_alias=Keys.page_appearance,
            create_sub_fragment=lambda: get_appearance_settings(plugin),
        ),
        Divider(),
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
                text=t("refresh_action"),
                icon="msg_retry",
                link_alias=Keys.action_refresh,
                accent=True,
                on_click=plugin.force_refresh,
            ),
            Divider(),
            Text(text=t("tos_open"), icon="msg_log", link_alias=Keys.action_tos, on_click=plugin.open_tos),
            Text(text=t("clear_cache"), icon="msg_delete", link_alias=Keys.action_cache, on_click=plugin.clear_cache, red=True),
        ]
    )
    return rows
