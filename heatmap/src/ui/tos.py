from typing import Any

from client_utils import get_last_fragment
from ui.alert import AlertDialogBuilder

from ..methods import t
from .settings import Keys


def _is_dialog_showing(dialog_builder: Any) -> bool:
    if dialog_builder is None:
        return False
    try:
        inner = dialog_builder.get_dialog()
        return bool(inner is not None and inner.isShowing())
    except Exception:
        return False


def show_tos(plugin: Any) -> bool:
    if _is_dialog_showing(getattr(plugin, "_tos_dialog", None)):
        return True
    fragment = get_last_fragment()
    activity = fragment.getParentActivity() if fragment is not None else None
    if activity is None:
        return False
    accepted = bool(plugin.get_setting(Keys.tos_accepted, False))
    builder = AlertDialogBuilder(activity)

    def close(dialog: Any, _which: int = 0) -> None:
        dialog.dismiss()

    def accept(dialog: Any, _which: int = 0) -> None:
        dialog.dismiss()
        plugin.accept_tos()

    def decline(dialog: Any, _which: int = 0) -> None:
        dialog.dismiss()
        plugin.decline_tos()

    def on_dismiss(_dialog: Any = None) -> None:
        if getattr(plugin, "_tos_dialog", None) is builder:
            plugin._tos_dialog = None

    builder.set_title(t("tos_header"))
    builder.set_message(t("tos_text"))
    if accepted:
        builder.set_positive_button(t("tos_close"), close)
    else:
        builder.set_positive_button(t("tos_accept"), accept)
        builder.set_negative_button(t("tos_decline"), decline)
        builder.make_button_red(AlertDialogBuilder.BUTTON_NEGATIVE)
    builder.set_on_dismiss_listener(on_dismiss)
    builder.show()
    plugin._tos_dialog = builder
    if not accepted:
        # Пока соглашение не принято, закрыть окно тапом мимо или кнопкой «Назад» нельзя.
        builder.set_cancelable(False)
        builder.set_canceled_on_touch_outside(False)
    return True
