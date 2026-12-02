import json
from pathlib import Path

from hook_utils import find_class

_DEFAULT_LANG = "en"
_SUPPORTED_LANGS = ("ru", "en")

_LocaleController = None
_Locale = None
_CATALOG: dict[str, dict[str, str]] = {}


def _normalize_lang(code: str) -> str:
    return (code or "").lower().replace("_", "-").split("-", 1)[0]


def get_system_language() -> str:
    global _LocaleController, _Locale

    try:
        if _LocaleController is None:
            _LocaleController = find_class("org.telegram.messenger.LocaleController")
        if _LocaleController:
            info = _LocaleController.getInstance().getCurrentLocaleInfo()
            if info:
                code = _normalize_lang(str(info.getLangCode()))
                if code in _SUPPORTED_LANGS:
                    return code
    except Exception:
        pass

    try:
        if _Locale is None:
            _Locale = find_class("java.util.Locale")
        if _Locale:
            code = _normalize_lang(str(_Locale.getDefault().getLanguage()))
            if code in _SUPPORTED_LANGS:
                return code
    except Exception:
        pass

    return _DEFAULT_LANG


def _load_catalog(lang: str) -> dict[str, str]:
    cached = _CATALOG.get(lang)
    if cached is not None:
        return cached

    locales_dir = Path(__file__).resolve().parents[1] / "locales"
    path = locales_dir / f"strings_{lang}.json"
    if not path.is_file():
        path = locales_dir / f"strings_{_DEFAULT_LANG}.json"
    if path.is_file():
        try:
            raw = path.read_text(encoding="utf-8")
            # Строки с # — комментарии к секциям, json.loads их не понимает.
            clean = "\n".join(line for line in raw.splitlines() if not line.lstrip().startswith("#"))
            data = json.loads(clean)
            if isinstance(data, dict):
                loaded = {str(k): str(v) for k, v in data.items()}
                _CATALOG[lang] = loaded
                return loaded
        except Exception:
            pass
    _CATALOG[lang] = {}
    return {}


def t(key: str, *args) -> str:
    try:
        from elyx import strings as _elyx_strings

        val = _elyx_strings.get(key)
        if val is not None and str(val) != key:
            text = str(val)
            return text.format(*args) if args else text
    except Exception:
        pass

    lang = get_system_language()
    result = _load_catalog(lang).get(key)
    if result is None and lang != _DEFAULT_LANG:
        result = _load_catalog(_DEFAULT_LANG).get(key)
    if result is None:
        return f"MISSING: {key}"
    return result.format(*args) if args else result
