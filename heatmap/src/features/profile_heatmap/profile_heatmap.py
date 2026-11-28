from typing import Any

from base_plugin import MethodHook
from hook_utils import find_class

from ...utils.log_utils import log_event, log_once


class ProfileHeatmapHook(MethodHook):
    def __init__(self, plugin: Any) -> None:
        self.plugin = plugin

    def after_hooked_method(self, param: Any) -> None:
        try:
            self.plugin.handle_profile(param.thisObject)
        except Exception as exc:
            log_once(self.plugin, "hook", str(exc))


def register_profile_heatmap(plugin: Any) -> None:
    try:
        profile_class = find_class("org.telegram.ui.ProfileActivity")
        if profile_class is None:
            log_event(plugin, "hook", "ProfileActivity not found")
            return
        plugin.hook_all_methods(profile_class, "updateProfileData", ProfileHeatmapHook(plugin))
    except Exception as exc:
        log_event(plugin, "hook", f"register failed: {exc}")
