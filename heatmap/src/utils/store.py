import hashlib
import json
import os
import threading
import time

from file_utils import get_cache_dir

from .github import clean_login

CACHE_TTL = 3 * 3600
MAX_STALE = 14 * 86400


class HeatmapStore:
    def __init__(self) -> None:
        self._data: dict[str, dict] = {}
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

    @staticmethod
    def is_fresh(data: dict) -> bool:
        return (int(time.time()) - int(data.get("ts", 0))) <= CACHE_TTL

    def clear_memory(self) -> None:
        with self._lock:
            self._data.clear()

    def clear(self) -> int:
        with self._lock:
            self._data.clear()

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

    def _load_disk(self, login: str) -> dict | None:
        path = ""
        try:
            path = self._path(login)
            with open(path, encoding="utf-8") as handle:
                data = json.load(handle)
        except Exception:
            return None
        if not isinstance(data, dict) or not data.get("cells") or not data.get("start"):
            return None
        if int(time.time()) - int(data.get("ts", 0)) > MAX_STALE:
            try:
                os.remove(path)
            except Exception:
                pass
            return None
        return data

    def _save_disk(self, login: str, data: dict) -> None:
        tmp_path = ""
        try:
            path = self._path(login)
            sanitized = {k: v for k, v in data.items() if k != "login"}
            tmp_path = f"{path}.{threading.get_ident()}.tmp"
            with open(tmp_path, "w", encoding="utf-8") as handle:
                json.dump(sanitized, handle)
            os.replace(tmp_path, path)
        except Exception:
            if tmp_path:
                try:
                    os.remove(tmp_path)
                except Exception:
                    pass
