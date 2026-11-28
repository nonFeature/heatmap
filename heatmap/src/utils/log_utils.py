import time
from typing import Any

_seen: set[str] = set()


def stamp() -> str:
    now = time.time()
    return time.strftime("%H:%M:%S", time.localtime(now)) + f".{int((now % 1) * 1000):03d}"


def log_event(plugin: Any, tag: str, message: str) -> None:
    try:
        plugin.log(f"{stamp()} [{tag}] {message}")
    except Exception:
        pass


def log_once(plugin: Any, tag: str, message: str) -> None:
    key = f"{tag}: {str(message)[:160]}"
    if key in _seen:
        return
    _seen.add(key)
    log_event(plugin, tag, message)
