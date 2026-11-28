import datetime
import re
import time
from typing import Any

import requests

GITHUB_CONTRIBUTIONS_URL = "https://github.com/users/{login}/contributions"
USER_AGENT = "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/124.0 Mobile Safari/537.36"
HTTP_TIMEOUT = 10

_LOGIN_RE = re.compile(r"^[A-Za-z0-9](?:[A-Za-z0-9-]{0,37}[A-Za-z0-9])?$")
_CELL_RE = re.compile(r"<td\b[^>]*data-date=\"(\d{4}-\d{2}-\d{2})\"[^>]*>", re.I)
_LEVEL_RE = re.compile(r"data-level=\"([0-4])\"")
_TOTAL_RE = re.compile(r"([\d,]+)\s+contributions?\s+in\s+the\s+last\s+year", re.I)


def clean_login(value: Any) -> str:
    login = str(value or "").strip().lstrip("@")
    return login if _LOGIN_RE.fullmatch(login) else ""


_SESSION: requests.Session | None = None


def _session() -> requests.Session:
    global _SESSION
    if _SESSION is None:
        _SESSION = requests.Session()
    return _SESSION


def http_get(url: str, timeout: int = HTTP_TIMEOUT) -> str:
    response = _session().get(url, headers={"User-Agent": USER_AGENT, "Accept": "text/html"}, timeout=timeout)
    if response.status_code != 200:
        raise RuntimeError(f"HTTP {response.status_code}")
    return response.text


def parse_contributions(html: str) -> dict | None:
    if not html:
        return None

    days = []
    for match in _CELL_RE.finditer(html):
        level = _LEVEL_RE.search(match.group(0))
        if level is not None:
            days.append((match.group(1), int(level.group(1))))
    if not days:
        return None

    first = min(datetime.date.fromisoformat(date_s) for date_s, _ in days)
    first -= datetime.timedelta(days=(first.weekday() + 1) % 7)

    cells = []
    max_col = 0
    for date_s, level in days:
        moment = datetime.date.fromisoformat(date_s)
        col = (moment - first).days // 7
        cells.append([col, (moment.weekday() + 1) % 7, level])
        max_col = max(max_col, col)

    total = _TOTAL_RE.search(html)
    return {
        "cells": cells,
        "cols": max_col + 1,
        "start": first.isoformat(),
        "total": int(total.group(1).replace(",", "")) if total else -1,
    }


def fetch_contributions(login: str) -> dict:
    login = clean_login(login)
    if not login:
        raise RuntimeError("invalid github login")
    data = parse_contributions(http_get(GITHUB_CONTRIBUTIONS_URL.format(login=login)))
    if data is None:
        raise RuntimeError("no calendar cells in response")
    data["login"] = login
    data["ts"] = int(time.time())
    return data
