import re
import time
from typing import Any

import requests

WAKATIME_STATS_URL = "https://wakatime.com/api/v1/users/{user_id}/stats"
WAKATIME_USER_URL = "https://wakatime.com/api/v1/users/{user_id}"
HTTP_TIMEOUT = 10

# Диапазоны пробуются от широкого к узкому: публичный профиль WakaTime
# разрешает только свой диапазон, остальные отдают 400.
WAKATIME_RANGES = ("last_year", "all_time", "last_6_months", "last_30_days", "last_7_days")


class WakatimeProfileError(RuntimeError):
    """Публичный профиль WakaTime закрыт (или UUID не существует)."""

# Публичный UUID WakaTime (то, что хранит бот; сам API-ключ нигде не сохраняется).
_WAKA_ID_RE = re.compile(r"^[0-9a-fA-F]{32}$")
_DASHED_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")

_SESSION: requests.Session | None = None


def _session() -> requests.Session:
    global _SESSION
    if _SESSION is None:
        _SESSION = requests.Session()
    return _SESSION


def clean_waka_id(value: Any) -> str:
    """UUID без дефисов или с ними; всё остальное — мусор."""
    text = str(value or "").strip().lower()
    if _WAKA_ID_RE.fullmatch(text):
        return text
    if _DASHED_RE.fullmatch(text):
        return text.replace("-", "")
    return ""


def dashed_waka_id(value: Any) -> str:
    """UUID в дефисном виде для запросов к API: WakaTime не принимает UUID
    без дефисов и отвечает 404 «Not found.» (проверено на живом API)."""
    waka_id = clean_waka_id(value)
    if not waka_id:
        return ""
    return f"{waka_id[:8]}-{waka_id[8:12]}-{waka_id[12:16]}-{waka_id[16:20]}-{waka_id[20:]}"


def http_get_json(url: str, timeout: int = HTTP_TIMEOUT) -> dict:
    response = _session().get(url, headers={"Accept": "application/json"}, timeout=timeout)
    if response.status_code != 200:
        raise RuntimeError(f"HTTP {response.status_code}")
    return response.json()


def parse_stats(payload: dict) -> dict | None:
    data = payload.get("data") if isinstance(payload, dict) else None
    if not isinstance(data, dict):
        return None
    total = float(data.get("total_seconds") or 0.0)
    daily = float(data.get("daily_average") or 0.0)
    langs = []
    for item in data.get("languages") or []:
        if not isinstance(item, dict):
            continue
        name = str(item.get("name") or "").strip()
        if not name:
            continue
        try:
            percent = round(float(item.get("percent") or 0.0))
        except (TypeError, ValueError):
            percent = 0
        color = str(item.get("color") or "").strip() or "#888888"
        if not color.startswith("#"):
            color = "#" + color
        langs.append({"name": name, "percent": percent, "color": color})
        if len(langs) >= 4:
            break
    if total <= 0 and not langs:
        return None
    return {
        "total_seconds": total,
        "daily_average": daily,
        "languages": langs,
        "is_up_to_date": bool(data.get("is_up_to_date", True)),
        "ts": int(time.time()),
    }


def fetch_wakatime_user(user_id: str) -> str:
    """Ник публичного профиля: для надписи и ссылки на wakatime.com/@<ник>."""
    api_id = dashed_waka_id(user_id)
    if not api_id:
        raise RuntimeError("invalid wakatime id")
    payload = http_get_json(WAKATIME_USER_URL.format(user_id=api_id))
    data = payload.get("data") if isinstance(payload, dict) else None
    if not isinstance(data, dict):
        return ""
    return str(data.get("username") or "").strip()


def fetch_wakatime_stats(user_id: str) -> dict:
    """Статистика публичного профиля WakaTime.

    Публичный профиль отдаёт только разрешённый им диапазон (запрос чужого
    диапазона — 400), а закрытый профиль — 404: тогда WakatimeProfileError.
    """
    api_id = dashed_waka_id(user_id)
    if not api_id:
        raise RuntimeError("invalid wakatime id")
    last_exc: Exception | None = None
    for rng in WAKATIME_RANGES:
        try:
            payload = http_get_json(WAKATIME_STATS_URL.format(user_id=api_id) + "/" + rng)
        except RuntimeError as exc:
            text = str(exc)
            if "HTTP 404" in text:
                raise WakatimeProfileError("wakatime profile is not public") from None
            last_exc = exc
            continue  # 400: диапазон не разрешён профилем — пробуем следующий
        data = parse_stats(payload)
        if data is None:
            last_exc = RuntimeError("empty wakatime stats")
            continue
        try:
            data["username"] = fetch_wakatime_user(api_id)
        except Exception:
            data["username"] = ""
        return data
    raise last_exc or RuntimeError("empty wakatime stats")


def langs_string(langs: list[dict]) -> str:
    """«Kotlin 42%|#438a63;Python 31%|#3572A5» — контракт WakatimeRowView."""
    parts = []
    for item in langs:
        name = str(item.get("name") or "").strip()
        if not name:
            continue
        parts.append(f"{name} {int(item.get('percent', 0))}%|{item.get('color', '#888888')}")
    return ";".join(parts)
