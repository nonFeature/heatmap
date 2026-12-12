from typing import Any

from hook_utils import find_class
from ui.settings import Text as _Text

from ..utils.log_utils import log_once

__all__ = ["Text", "apply_asset_icons", "load_asset_icon"]

_asset_icons: dict[str, str] = {}


def _validate_asset_path(path: str) -> None:
    if (
        not path
        or any(char in path for char in "\\:?#")
        or any(ord(char) < 32 for char in path)
        or any(part in ("", ".", "..") for part in path.split("/"))
        or not path.lower().endswith((".svg", ".png", ".webp"))
    ):
        raise ValueError(f"Invalid settings asset icon path: {path!r}")


def Text(*args: Any, **kwargs: Any) -> _Text:
    row = _Text(*args, **kwargs)
    icon = getattr(row, "icon", None)
    alias = getattr(row, "link_alias", None)
    if isinstance(icon, str) and icon.startswith("asset:"):
        path = icon.removeprefix("asset:")
        _validate_asset_path(path)
        if not isinstance(alias, str) or not alias.strip():
            raise ValueError("Asset icons require an explicit nonempty link_alias")
        _asset_icons[alias] = path
        row.icon = "msg_media"
    elif isinstance(alias, str):
        _asset_icons.pop(alias, None)
    return row


def load_asset_icon(asset_path: str) -> Any:
    _validate_asset_path(asset_path)
    from elyx import assets

    Bitmap: Any = find_class("android.graphics.Bitmap")
    BitmapDrawable: Any = find_class("android.graphics.drawable.BitmapDrawable")
    AndroidUtilities: Any = find_class("org.telegram.messenger.AndroidUtilities")
    ApplicationLoader: Any = find_class("org.telegram.messenger.ApplicationLoader")
    Theme: Any = find_class("org.telegram.ui.ActionBar.Theme")
    PorterDuff: Any = find_class("android.graphics.PorterDuff")

    if asset_path.lower().endswith(".svg"):
        # Elyx's SvgHelper skips gradient fills; keep the original bytes for AndroidSVG.
        SVG: Any = find_class("com.caverock.androidsvg.SVG")
        ByteArrayInputStream: Any = find_class("java.io.ByteArrayInputStream")
        Canvas: Any = find_class("android.graphics.Canvas")
        stream = ByteArrayInputStream(assets.get(asset_path).content_bytes())
        try:
            document = SVG.getFromInputStream(stream)
        finally:
            stream.close()
        size = AndroidUtilities.dp(24)
        bitmap = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888)
        document.setDocumentWidth(float(size))
        document.setDocumentHeight(float(size))
        document.renderToCanvas(Canvas(bitmap))
    else:
        source = assets.get(asset_path).to_drawable()
        size = AndroidUtilities.dp(24)
        bitmap = Bitmap.createScaledBitmap(source.getBitmap(), size, size, True)
    drawable = BitmapDrawable(ApplicationLoader.applicationContext.getResources(), bitmap)
    drawable.setColorFilter(Theme.getColor(Theme.key_windowBackgroundWhiteGrayIcon), PorterDuff.Mode.SRC_IN)
    return drawable


def _asset_icon_binding(drawable: Any, previous: Any, plugin: Any) -> Any:
    from java import dynamic_proxy

    callback: Any = find_class("org.telegram.messenger.Utilities$Callback")
    callback_proxy: Any = dynamic_proxy(callback)

    class AssetIconBinding(callback_proxy):
        def run(self, view: Any) -> None:
            if previous is not None:
                previous.run(view)
            try:
                # Keep TextCell's resource-icon layout; its Drawable overload uses different insets.
                view.getImageView().setImageDrawable(drawable)
            except Exception as exc:
                log_once(plugin, "settings-asset-icon", str(exc))

    return AssetIconBinding()


def apply_asset_icons(items: Any, plugin: Any) -> None:
    for index in range(items.size()):
        try:
            item = items.get(index)
            setting = getattr(item, "settingItem", None)
            if setting is None:
                continue
            path = _asset_icons.get(str(setting.getLinkAlias() or ""))
            if path is not None:
                drawable = load_asset_icon(path)
                if drawable is None:
                    raise ValueError(f"Asset icon returned no drawable: {path}")
                item.bind = _asset_icon_binding(drawable, getattr(item, "bind", None), plugin)
        except Exception as exc:
            log_once(plugin, "settings-asset-icon", str(exc))
