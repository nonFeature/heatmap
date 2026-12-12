import weakref
from typing import Any

import client_utils
from base_plugin import MethodHook
from hook_utils import find_class, get_private_field

from ..utils.log_utils import log_once
from .settings_icons import apply_asset_icons


def _set_header_icon(image_view: Any, icon_spec: str) -> None:
    if not icon_spec or "/" not in icon_spec:
        return
    try:
        pack_name, sticker_index_str = icon_spec.rsplit("/", 1)
        sticker_index = int(sticker_index_str.strip())
        try:
            from java import jint
        except Exception:
            jint = int

        media_controller = find_class("org.telegram.messenger.MediaDataController")
        theme = find_class("org.telegram.ui.ActionBar.Theme")
        get_selected = getattr(client_utils, "get_selected_account", None)
        account = int(get_selected()) if callable(get_selected) else 0
        if not media_controller:
            return
        controller = media_controller.getInstance(account)
        if not controller:
            return

        loaded = False
        try:
            controller.setPlaceholderImageByIndex(image_view, pack_name, jint(sticker_index), "108_108")
            loaded = True
        except Exception:
            try:
                controller.setPlaceholderImageByIndex(image_view, pack_name, sticker_index, "108_108")
                loaded = True
            except Exception:
                pass

        if not loaded:
            sticker_set = controller.getStickerSetByName(pack_name) or controller.getStickerSetByEmojiOrName(pack_name)
            if sticker_set and sticker_set.documents and sticker_set.documents.size() > 0:
                index = min(sticker_index, sticker_set.documents.size() - 1)
                document = sticker_set.documents.get(index)
                if document:
                    image_location = find_class("org.telegram.messenger.ImageLocation")
                    document_object = find_class("org.telegram.messenger.DocumentObject")
                    thumb = document_object.getSvgThumb(document, theme.key_windowBackgroundWhiteGrayIcon, 0.2) if document_object and theme else None
                    if image_location:
                        image_view.setImage(
                            image_location.getForDocument(document),
                            "108_108",
                            thumb,
                            0,
                            document,
                        )
        try:
            image_view.invalidate()
        except Exception:
            pass
    except Exception:
        pass


def _create_header(context: Any, name: str, icon_spec: str, description: str) -> Any:
    try:
        frame_layout = find_class("android.widget.FrameLayout")
        if frame_layout is None:
            return None
        container = frame_layout(context)

        theme = find_class("org.telegram.ui.ActionBar.Theme")
        android_utilities = find_class("org.telegram.messenger.AndroidUtilities")
        layout_helper = find_class("org.telegram.ui.Components.LayoutHelper")
        gravity = find_class("android.view.Gravity")

        backup_image_view = find_class("org.telegram.ui.Components.BackupImageView")
        if theme is None or android_utilities is None or layout_helper is None or gravity is None or backup_image_view is None:
            return None
        image_view = backup_image_view(context)
        radius = android_utilities.dp(16)
        image_view.setRoundRadius(radius)
        try:
            receiver = image_view.getImageReceiver()
            if receiver:
                receiver.setAutoRepeat(1)
                receiver.setRoundRadius(radius)
        except Exception:
            pass
        _set_header_icon(image_view, icon_spec)
        try:
            image_view.setRoundRadius(radius)
        except Exception:
            pass
        try:
            gradient_drawable = find_class("android.graphics.drawable.GradientDrawable")
            if gradient_drawable is not None:
                shape = gradient_drawable()
                shape.setShape(gradient_drawable.RECTANGLE)
                shape.setCornerRadius(float(radius))
                image_view.setBackground(shape)
                image_view.setClipToOutline(True)
        except Exception:
            pass
        container.addView(image_view, layout_helper.createFrame(108, 108, gravity.CENTER | gravity.TOP, 0, 20, 0, 0))

        text_view = find_class("android.widget.TextView")
        typed_value = find_class("android.util.TypedValue")
        if text_view is None or typed_value is None:
            return None

        title = text_view(context)
        title.setTextColor(theme.getColor(theme.key_windowBackgroundWhiteBlackText))
        title.setTypeface(android_utilities.getTypeface(android_utilities.TYPEFACE_ROBOTO_MEDIUM))
        title.setTextSize(typed_value.COMPLEX_UNIT_DIP, 22)
        title.setText(name)
        title.setSingleLine(True)
        title.setGravity(gravity.CENTER)
        container.addView(title, layout_helper.createFrame(-2, -2, gravity.CENTER | gravity.TOP, 50, 145, 50, 0))

        subtitle = text_view(context)
        subtitle.setTextColor(theme.getColor(theme.key_windowBackgroundWhiteGrayText))
        subtitle.setTextSize(typed_value.COMPLEX_UNIT_DIP, 14)
        subtitle.setText(description)
        subtitle.setGravity(gravity.CENTER)
        container.addView(subtitle, layout_helper.createFrame(-2, -2, gravity.CENTER | gravity.TOP, 60, 180, 60, 27))

        return container
    except Exception:
        return None


class _SettingsHeaderHook(MethodHook):
    def __init__(self, plugin: Any, plugin_id: str, name: str, icon_spec: str, description: str) -> None:
        self._plugin_ref = weakref.ref(plugin)
        self._plugin_id = plugin_id
        self._name = name
        self._icon = icon_spec
        self._description = description

    def after_hooked_method(self, param: Any) -> None:
        plugin = self._plugin_ref()
        try:
            if plugin is None:
                return
            activity = param.thisObject
            items = param.args[0]
            if not items or items.size() == 0:
                return
            plugin_obj = get_private_field(activity, "plugin")
            if not plugin_obj or str(plugin_obj.getId()) != self._plugin_id:
                return
            apply_asset_icons(items, plugin)
            if get_private_field(activity, "createSubFragmentCallback") is not None:
                return
            header = _create_header(activity.getContext(), self._name, self._icon, self._description)
            if not header:
                return
            from com.exteragram.messenger.plugins.models import HeaderSetting
            from org.telegram.ui.Components import UItem

            item = UItem.asCustom(header)
            item.settingItem = HeaderSetting("heatmap_header")
            try:
                item.setTransparent(True)
            except Exception:
                pass
            items.add(0, item)
            items.add(1, UItem.asShadow())
        except Exception as exc:
            if plugin is not None:
                log_once(plugin, "settings-header", str(exc))


def register_settings_header(plugin: Any, plugin_id: str, name: str, icon_spec: str, description: str) -> None:
    settings_activity = find_class("com.exteragram.messenger.plugins.ui.PluginSettingsActivity")
    if not settings_activity:
        return
    try:
        method = settings_activity.getClass().getDeclaredMethod(
            "fillItems",
            find_class("java.util.ArrayList"),
            find_class("org.telegram.ui.Components.UniversalAdapter"),
        )
        method.setAccessible(True)
        plugin.hook_method(method, _SettingsHeaderHook(plugin, plugin_id, name, icon_spec, description))
    except Exception as exc:
        log_once(plugin, "settings-header", f"register failed: {exc}")
