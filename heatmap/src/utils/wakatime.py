import datetime
import re
import time
from typing import Any

import requests

WAKATIME_STATS_URL = "https://wakatime.com/api/v1/users/{user_id}/stats"
WAKATIME_ALL_TIME_URL = "https://wakatime.com/api/v1/users/{user_id}/all_time_since_today"
WAKATIME_USER_URL = "https://wakatime.com/api/v1/users/{user_id}"
WAKATIME_DAYS_URL = "https://wakatime.com/api/v1/users/{user_id}/insights/days/public"
HTTP_TIMEOUT = 10

# Сначала пробуем всё время, затем разрешённый профилем диапазон и более узкие окна:
# публичный профиль WakaTime может отдавать 400 на неразрешённый диапазон в /stats.
WAKATIME_RANGES = ("all_time", "last_year", "last_6_months", "last_30_days", "last_7_days")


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
    """UUID WakaTime в каноничном дефисном виде (так его понимают и API, и сайт);
    всё остальное — мусор."""
    text = str(value or "").strip().lower()
    if _DASHED_RE.fullmatch(text):
        return text
    if _WAKA_ID_RE.fullmatch(text):
        return f"{text[:8]}-{text[8:12]}-{text[12:16]}-{text[16:20]}-{text[20:]}"
    return ""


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


def parse_days(payload: dict) -> dict | None:
    """Разбирает /insights/days/public в сетку уровня 0..5: 0 — пусто, 1..5 — активность."""
    data = payload.get("data") if isinstance(payload, dict) else None
    if not isinstance(data, dict):
        return None
    raw_days = data.get("days")
    if not isinstance(raw_days, list) or not raw_days:
        return None

    parsed: list[tuple[datetime.date, float]] = []
    for item in raw_days:
        if not isinstance(item, dict):
            continue
        date_s = str(item.get("date") or "").strip()
        if not date_s:
            continue
        try:
            moment = datetime.date.fromisoformat(date_s)
        except ValueError:
            continue
        try:
            total = max(0.0, float(item.get("total") or 0.0))
        except (TypeError, ValueError):
            total = 0.0
        parsed.append((moment, total))

    if not parsed:
        return None

    first = min(moment for moment, _ in parsed)
    first -= datetime.timedelta(days=(first.weekday() + 1) % 7)

    positives = sorted(total for _, total in parsed if total > 0.0)
    if positives:
        n = len(positives)
        q1 = positives[int((n - 1) * 0.20)]
        q2 = positives[int((n - 1) * 0.40)]
        q3 = positives[int((n - 1) * 0.60)]
        q4 = positives[int((n - 1) * 0.80)]
    else:
        q1 = q2 = q3 = q4 = 0.0

    cells: list[list[int]] = []
    max_col = 0
    total_seconds = 0.0
    for moment, total in parsed:
        total_seconds += total
        if total <= 0.0:
            level = 0
        elif total <= q1:
            level = 1
        elif total <= q2:
            level = 2
        elif total <= q3:
            level = 3
        elif total <= q4:
            level = 4
        else:
            level = 5
        col = (moment - first).days // 7
        cells.append([col, (moment.weekday() + 1) % 7, level])
        max_col = max(max_col, col)

    return {
        "cells": cells,
        "cols": max_col + 1,
        "start": first.isoformat(),
        "total_seconds": total_seconds,
        "days_count": len(parsed),
    }


def fetch_wakatime_profile(user_id: str) -> dict[str, Any]:
    """Метаданные публичного профиля: ник, имя, разрешённый диапазон и флаг share_last_year_days."""
    api_id = clean_waka_id(user_id)
    if not api_id:
        raise RuntimeError("invalid wakatime id")
    payload = http_get_json(WAKATIME_USER_URL.format(user_id=api_id))
    data = payload.get("data") if isinstance(payload, dict) else None
    if not isinstance(data, dict):
        return {"username": "", "display_name": "", "range": "", "share_days": True}
    share_days = data.get("share_last_year_days")
    username = str(data.get("username") or "").strip().lstrip("@")
    display_name = str(data.get("display_name") or data.get("full_name") or "").strip()
    if display_name.lower() == "anonymous user":
        display_name = ""
    return {
        "username": username,
        "display_name": display_name,
        "range": str(data.get("public_profile_time_range") or "").strip(),
        "share_days": True if share_days is None else bool(share_days),
    }


def fetch_wakatime_user(user_id: str) -> str:
    """Ник публичного профиля: для надписи и ссылки на wakatime.com/@<ник>."""
    return str(fetch_wakatime_profile(user_id).get("username") or "")


def fetch_wakatime_days(user_id: str) -> dict | None:
    """Календарная активность за год (/insights/days/public). При закрытии возвращает None."""
    api_id = clean_waka_id(user_id)
    if not api_id:
        return None
    try:
        payload = http_get_json(WAKATIME_DAYS_URL.format(user_id=api_id))
    except Exception:
        return None
    return parse_days(payload)


def fetch_wakatime_all_time(user_id: str) -> float | None:
    """Суммарные секунды за всё время (/all_time_since_today), если доступны публично."""
    api_id = clean_waka_id(user_id)
    if not api_id:
        return None
    try:
        payload = http_get_json(WAKATIME_ALL_TIME_URL.format(user_id=api_id))
    except Exception:
        return None
    data = payload.get("data") if isinstance(payload, dict) else None
    if not isinstance(data, dict):
        return None
    try:
        total = float(data.get("total_seconds") or 0.0)
    except (TypeError, ValueError):
        return None
    return total if total > 0.0 else None


def fetch_wakatime_stats(user_id: str) -> dict:
    """Статистика и календарная хитмапа публичного профиля WakaTime.

    Сначала пытается получить статистику за всё время (`all_time`), при 400
    откатывается к разрешённому профилем диапазону и добирает `total_seconds`
    через `/all_time_since_today` при доступности. Закрытый профиль (404) -> WakatimeProfileError.
    """
    api_id = clean_waka_id(user_id)
    if not api_id:
        raise RuntimeError("invalid wakatime id")

    username = ""
    display_name = ""
    preferred_range = ""
    share_days = True
    try:
        profile = fetch_wakatime_profile(api_id)
        username = str(profile.get("username") or "")
        display_name = str(profile.get("display_name") or "")
        preferred_range = str(profile.get("range") or "")
        share_days = bool(profile.get("share_days", True))
    except RuntimeError as exc:
        if "HTTP 404" in str(exc):
            raise WakatimeProfileError("wakatime profile is not public") from None
    except Exception:
        pass

    ranges: list[str] = ["all_time"]
    if preferred_range and preferred_range not in ranges:
        ranges.append(preferred_range)
    for rng in WAKATIME_RANGES:
        if rng not in ranges:
            ranges.append(rng)

    stats: dict | None = None
    last_exc: Exception | None = None
    for rng in ranges:
        try:
            payload = http_get_json(WAKATIME_STATS_URL.format(user_id=api_id) + "/" + rng)
        except RuntimeError as exc:
            text = str(exc)
            if "HTTP 404" in text:
                raise WakatimeProfileError("wakatime profile is not public") from None
            last_exc = exc
            continue  # 400: диапазон не разрешён профилем — пробуем следующий
        parsed = parse_stats(payload)
        if parsed is None:
            last_exc = RuntimeError("empty wakatime stats")
            continue
        parsed["range"] = rng
        parsed["total_range"] = rng
        stats = parsed
        break

    heatmap = fetch_wakatime_days(api_id) if share_days else None
    if stats is None:
        if heatmap is None:
            raise last_exc or RuntimeError("empty wakatime stats")
        days_count = max(1, int(heatmap.get("days_count") or 365))
        total_sec = float(heatmap.get("total_seconds") or 0.0)
        stats = {
            "total_seconds": total_sec,
            "daily_average": total_sec / days_count,
            "languages": [],
            "is_up_to_date": True,
            "range": "last_year",
            "total_range": "last_year",
            "ts": int(time.time()),
        }

    if stats.get("total_range") != "all_time":
        all_time_total = fetch_wakatime_all_time(api_id)
        if all_time_total is not None and all_time_total > 0.0:
            stats["total_seconds"] = all_time_total
            stats["total_range"] = "all_time"

    stats["username"] = username
    if display_name:
        stats["display_name"] = display_name
    if heatmap is not None:
        stats["heatmap"] = heatmap
    stats["profile_ok"] = bool(share_days)
    return stats


def langs_string(langs: list[dict]) -> str:
    """«Kotlin 42%|#438a63;Python 31%|#3572A5» — контракт WakatimeRowView."""
    parts = []
    for item in langs:
        name = str(item.get("name") or "").strip()
        if not name:
            continue
        parts.append(f"{name} {int(item.get('percent', 0))}%|{item.get('color', '#888888')}")
    return ";".join(parts)
