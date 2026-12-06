import weakref
from typing import Any

from base_plugin import MethodHook
from hook_utils import find_class

from ..utils.log_utils import log_event, log_once


class AccountSwitchHook(MethodHook):
    def __init__(self, plugin: Any) -> None:
        self._plugin_ref = weakref.ref(plugin)

    def before_hooked_method(self, param: Any) -> None:
        try:
            plugin = self._plugin_ref()
            if plugin is None or not param.args:
                return
            plugin.prepare_account_switch(int(param.args[0]))
        except Exception as exc:
            plugin = self._plugin_ref()
            if plugin is not None:
                log_once(plugin, "account-switch-before", str(exc))

    def after_hooked_method(self, param: Any) -> None:
        try:
            plugin = self._plugin_ref()
            if plugin is None or not param.args:
                return
            plugin.handle_account_switch(int(param.args[0]))
        except Exception as exc:
            plugin = self._plugin_ref()
            if plugin is not None:
                log_once(plugin, "account-switch-after", str(exc))


def register_account_switch(plugin: Any) -> None:
    try:
        launch_activity = find_class("org.telegram.ui.LaunchActivity")
        if launch_activity is None:
            log_event(plugin, "account", "LaunchActivity not found")
            return
        plugin.hook_all_methods(launch_activity, "switchToAccount", AccountSwitchHook(plugin))
    except Exception as exc:
        log_event(plugin, "account", f"register failed: {exc}")
