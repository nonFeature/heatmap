from typing import Any

from ui.settings import Divider, Selector, Text

from ..methods import t
from ..utils.dex_utils import VIEW_MODES


class Keys:
    bound_login = "bound_login"
    tos_accepted = "tos_accepted"
    view_mode = "view_mode"


def get_settings_list(plugin: Any) -> list[Any]:
    bound = str(plugin.get_setting(Keys.bound_login, "") or "").strip().lstrip("@")
    rows: list[Any] = []

    if bound:
        rows.append(Text(text=t("status_linked", bound)))
    else:
        rows.append(Text(text=t("link_action"), accent=True, on_click=plugin.link_github))

    rows.append(Text(text=t("link_check"), accent=True, on_click=plugin.check_link))
    if bound:
        rows.append(Text(text=t("unlink_action"), red=True, on_click=plugin.unlink_github))
    rows.append(
        Selector(
            key=Keys.view_mode,
            text=t("view_label"),
            default=0,
            items=[t(f"view_{mode}") for mode in VIEW_MODES],
            on_change=plugin.view_mode_changed,
        ),
    )
    rows.append(Divider())
    rows.append(Text(text=t("tos_open"), on_click=plugin.open_tos))
    rows.append(Divider())
    rows.append(Text(text=t("clear_cache"), on_click=plugin.clear_cache))
    return rows
