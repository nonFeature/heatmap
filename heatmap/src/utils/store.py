import hashlib
import json
import os
import threading
import time
from typing import Any

from file_utils import get_cache_dir

from .github import clean_login
from .wakatime import clean_waka_id

CACHE_TTL = 3 * 3600
WAKA_CACHE_TTL = 3 * 3600
MAX_STALE = 14 * 86400
BINDINGS_FILE = "bindings.json"
BINDINGS_MAX = 500

# Поле remember_binding не трогаем.
_KEEP = object()


class HeatmapStore:
    def __init__(self) -> None:
        self._data: dict[str, dict] = {}
        self._waka_data: dict[str, dict] = {}
        self._bindings: dict[str, dict] | None = None
        self._lock = threading.Lock()
        self._dir = os.path.join(get_cache_dir(), "gh_heatmap")

    def data(self, login: str) -> dict | None:
        with self._lock:
            cached = self._data.get(login)
        if cached is not None:
            return cached
        loaded = self._load_disk(login)
        if loaded is not None:
            with self._lock:
                self._data[login] = loaded
        return loaded

    def remember(self, login: str, data: dict) -> None:
        with self._lock:
            self._data[login] = data
        self._save_disk(login, data)

    def waka_data(self, waka_id: str) -> dict | None:
        waka_id = clean_waka_id(waka_id)
        if not waka_id:
            return None
        with self._lock:
            cached = self._waka_data.get(waka_id)
        if cached is not None:
            return cached
        loaded = self._load_waka_disk(waka_id)
        if loaded is not None:
            with self._lock:
                self._waka_data[waka_id] = loaded
        return loaded

    def remember_waka(self, waka_id: str, data: dict) -> None:
        waka_id = clean_waka_id(waka_id)
        if not waka_id:
            return
        with self._lock:
            self._waka_data[waka_id] = data
        self._save_waka_disk(waka_id, data)

    @staticmethod
    def is_fresh(data: dict) -> bool:
        return (int(time.time()) - int(data.get("ts", 0))) <= CACHE_TTL

    @staticmethod
    def is_waka_fresh(data: dict) -> bool:
        if not data.get("total_range"):
            return False
        return (int(time.time()) - int(data.get("ts", 0))) <= WAKA_CACHE_TTL

    def clear_memory(self) -> None:
        with self._lock:
            self._data.clear()
            self._waka_data.clear()
            self._bindings = None

    def clear(self) -> int:
        with self._lock:
            self._data.clear()
            self._waka_data.clear()
            self._bindings = None

        removed = 0
        try:
            for name in os.listdir(self._dir):
                if name.endswith(".json"):
                    try:
                        os.remove(os.path.join(self._dir, name))
                        removed += 1
                    except Exception:
                        pass
                elif name.endswith(".tmp"):
                    try:
                        os.remove(os.path.join(self._dir, name))
                    except Exception:
                        pass
        except Exception:
            pass
        return removed

    def _path(self, login: str) -> str:
        login = clean_login(login)
        if not login:
            raise ValueError("invalid login")
        if not os.path.isdir(self._dir):
            os.makedirs(self._dir, exist_ok=True)
        digest = hashlib.sha256(login.lower().encode("utf-8")).hexdigest()[:24]
        return os.path.join(self._dir, f"{digest}.json")

    def _waka_path(self, waka_id: str) -> str:
        waka_id = clean_waka_id(waka_id)
        if not waka_id:
            raise ValueError("invalid wakatime id")
        if not os.path.isdir(self._dir):
            os.makedirs(self._dir, exist_ok=True)
        digest = hashlib.sha256(waka_id.encode("utf-8")).hexdigest()[:24]
        return os.path.join(self._dir, f"wk_{digest}.json")

    def _read_json(self, path: str) -> dict | None:
        try:
            with open(path, encoding="utf-8") as handle:
                data = json.load(handle)
        except Exception:
            return None
        if not isinstance(data, dict):
            return None
        if int(time.time()) - int(data.get("ts", 0)) > MAX_STALE:
            try:
                os.remove(path)
            except Exception:
                pass
            return None
        return data

    def _write_json(self, path: str, payload: dict) -> None:
        tmp_path = ""
        try:
            tmp_path = f"{path}.{threading.get_ident()}.tmp"
            with open(tmp_path, "w", encoding="utf-8") as handle:
                json.dump(payload, handle)
            os.replace(tmp_path, path)
        except Exception:
            if tmp_path:
                try:
                    os.remove(tmp_path)
                except Exception:
                    pass

    def _load_disk(self, login: str) -> dict | None:
        try:
            path = self._path(login)
        except Exception:
            return None
        data = self._read_json(path)
        if data is None or not data.get("cells") or not data.get("start"):
            return None
        return data

    def _save_disk(self, login: str, data: dict) -> None:
        try:
            path = self._path(login)
        except Exception:
            return
        self._write_json(path, {k: v for k, v in data.items() if k != "login"})

    def _load_waka_disk(self, waka_id: str) -> dict | None:
        try:
            path = self._waka_path(waka_id)
        except Exception:
            return None
        data = self._read_json(path)
        if data is None:
            return None
        if "total_seconds" not in data and not data.get("heatmap"):
            return None
        return data

    def _save_waka_disk(self, waka_id: str, data: dict) -> None:
        try:
            path = self._waka_path(waka_id)
        except Exception:
            return
        self._write_json(path, dict(data))

    # --- Кеш привязок: tg_id -> github-логин / wakatime uuid / prefs. ---

    def bindings(self) -> dict[str, dict]:
        """Вся карта привязок (лениво читается с диска один раз)."""
        with self._lock:
            if self._bindings is not None:
                return self._bindings
        items: dict[str, dict] = {}
        path = os.path.join(self._dir, BINDINGS_FILE)
        try:
            with open(path, encoding="utf-8") as handle:
                raw = json.load(handle)
            if isinstance(raw, dict) and isinstance(raw.get("items"), dict):
                items = {str(k): v for k, v in raw["items"].items() if isinstance(v, dict)}
        except Exception:
            items = {}
        cutoff = int(time.time()) - MAX_STALE
        fresh: dict[str, dict] = {}
        for key, entry in items.items():
            try:
                stamp = max(
                    int(entry.get("gh_ts", 0) or 0),
                    int(entry.get("wk_ts", 0) or 0),
                    int(entry.get("prefs_ts", 0) or 0),
                )
            except Exception:
                continue
            if stamp > cutoff:
                fresh[key] = entry
        with self._lock:
            self._bindings = fresh
        return fresh

    def binding(self, dialog_id: int) -> dict | None:
        """Запись вида {"gh": str, "gh_ts": int, "wk": ..., "prefs": ...} или None."""
        try:
            return self.bindings().get(str(int(dialog_id)))
        except Exception:
            return None

    def remember_binding(self, dialog_id: int, *, gh: Any = _KEEP, wk: Any = _KEEP, prefs: Any = _KEEP) -> None:
        try:
            key = str(int(dialog_id))
        except Exception:
            return
        try:
            items = self.bindings()
            entry = dict(items.get(key) or {})
            now = int(time.time())
            for name, value in (("gh", gh), ("wk", wk), ("prefs", prefs)):
                if value is _KEEP:
                    continue
                entry[name] = str(value) if value else ""
                entry[name + "_ts"] = now
            items[key] = entry
            if len(items) > BINDINGS_MAX:
                ordered = sorted(
                    items,
                    key=lambda k: max(
                        int(items[k].get("gh_ts", 0) or 0),
                        int(items[k].get("wk_ts", 0) or 0),
                        int(items[k].get("prefs_ts", 0) or 0),
                    ),
                )
                for stale_key in ordered[: len(items) - BINDINGS_MAX]:
                    items.pop(stale_key, None)
            if not os.path.isdir(self._dir):
                os.makedirs(self._dir, exist_ok=True)
            self._write_json(os.path.join(self._dir, BINDINGS_FILE), {"ts": now, "items": items})
        except Exception:
            pass

    # --- Инвалидация для force-обновления: данные помечаются протухшими, ---

    def _mark_stale(self, data: dict, ttl: int) -> dict:
        # Не 0, а «чуть старше TTL»: ts=0 старше MAX_STALE и был бы выкинут как мусор,
        # а так запись показывается, пока идёт повторный запрос.
        data["ts"] = int(time.time()) - ttl - 60
        return data

    def invalidate(self, login: str) -> None:
        """GitHub-данные логина больше не свежие: старое показываем, пока идёт запрос."""
        login = clean_login(login)
        if not login:
            return
        data = self.data(login)
        if data is None:
            return
        with self._lock:
            self._data[login] = self._mark_stale(dict(data), CACHE_TTL)
        self._save_disk(login, self._data[login])

    def invalidate_waka(self, waka_id: str) -> None:
        waka_id = clean_waka_id(waka_id)
        if not waka_id:
            return
        data = self.waka_data(waka_id)
        if data is None:
            return
        with self._lock:
            self._waka_data[waka_id] = self._mark_stale(dict(data), WAKA_CACHE_TTL)
        self._save_waka_disk(waka_id, self._waka_data[waka_id])

    def invalidate_binding(self, dialog_id: int) -> None:
        """Сбросить метки времени привязки: следующее чтение уйдёт к боту."""
        try:
            items = self.bindings()
            entry = items.get(str(int(dialog_id)))
        except Exception:
            return
        if not entry:
            return
        for stamp_key in ("gh_ts", "wk_ts", "prefs_ts"):
            entry.pop(stamp_key, None)
        try:
            if not os.path.isdir(self._dir):
                os.makedirs(self._dir, exist_ok=True)
            self._write_json(
                os.path.join(self._dir, BINDINGS_FILE),
                {"ts": int(time.time()), "items": items},
            )
        except Exception:
            pass
