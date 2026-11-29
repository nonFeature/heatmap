from typing import Any

from ui.settings import Divider, Input, Selector, Text

from ..methods import t
from ..utils.dex_utils import CARD_ORDERS, LABELS_MODES, SHAPES, VIEW_MODES


class Keys:
    bound_login = "bound_login"
    tos_accepted = "tos_accepted"
    view_mode = "view_mode"
    card_order = "card_order"
    shape = "shape"
    labels = "labels"
    waka_bound = "waka_bound"
    waka_key = "waka_key"


def get_settings_list(plugin: Any) -> list[Any]:
    bound = str(plugin.get_setting(Keys.bound_login, "") or "").strip().lstrip("@")
    waka_bound = str(plugin.get_setting(Keys.waka_bound, "") or "").strip()
    rows: list[Any] = []

    if bound:
        rows.append(Text(text=t("status_linked", bound)))
    else:
        rows.append(Text(text=t("link_action"), accent=True, on_click=plugin.link_github))

    rows.append(Text(text=t("link_check"), accent=True, on_click=plugin.check_link))
    if bound:
        rows.append(Text(text=t("unlink_action"), red=True, on_click=plugin.unlink_github))

    # WakaTime: ключ вводится один раз и сразу уходит боту (write-only), локально не хранится.
    if waka_bound:
        rows.append(Text(text=t("waka_status_linked")))
        rows.append(Text(text=t("waka_unlink_action"), red=True, on_click=plugin.unlink_wakatime))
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

    rows.append(
        Selector(
            key=Keys.view_mode,
            text=t("view_label"),
            default=0,
            items=[t(f"view_{mode}") for mode in VIEW_MODES],
            on_change=plugin.view_mode_changed,
        ),
    )
    rows.append(
        Selector(
            key=Keys.card_order,
            text=t("card_order_label"),
            default=0,
            items=[t(f"order_{mode}") for mode in CARD_ORDERS],
            on_change=plugin.card_order_changed,
        ),
    )
    rows.append(
        Selector(
            key=Keys.shape,
            text=t("shape_label"),
            default=0,
            items=[t(f"shape_{mode}") for mode in SHAPES],
            on_change=plugin.shape_changed,
        ),
    )
    rows.append(
        Selector(
            key=Keys.labels,
            text=t("labels_label"),
            default=0,
            items=[t(f"labels_{mode}") for mode in LABELS_MODES],
            on_change=plugin.labels_changed,
        ),
    )
    rows.append(Divider())
    rows.append(Text(text=t("tos_open"), on_click=plugin.open_tos))
    rows.append(Divider())
    rows.append(Text(text=t("clear_cache"), on_click=plugin.clear_cache))
    return rows
