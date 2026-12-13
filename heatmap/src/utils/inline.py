import threading
import time
import traceback
from typing import Any

import client_utils
from org.telegram.tgnet import TLRPC

INLINE_BOT = "nonHeatbot"
INLINE_TIMEOUT = 10.0
RESOLVE_TTL = 24 * 3600
RESOLVE_MISS_TTL = 600


class InlineError(Exception):
    pass


def _exc_origin(exc: BaseException) -> str:
    frames = traceback.extract_tb(exc.__traceback__) if exc.__traceback__ else []
    if not frames:
        return ""
    last = frames[-1]
    return f" at {last.filename.rsplit('/', 1)[-1]}:{last.lineno}"


def parse_answer(text: str) -> tuple[str, str, str]:
    line = ""
    for candidate in str(text or "").splitlines():
        if candidate.strip():
            line = candidate.strip()
            break
    if not line:
        return "empty", "", ""
    parts = line.split(" ")
    kind = parts[0].lower()
    value = parts[1] if len(parts) > 1 else ""
    extra = " ".join(parts[2:]) if len(parts) > 2 else ""
    return kind, value, extra


def parse_info(text: str) -> tuple[str | None, str | None, str | None] | None:
    kind, value, extra = parse_answer(text)
    if kind == "none":
        return None, None, None
    if kind != "info":
        return None
    fields: dict[str, str | None] = {"gh": None, "wk": None, "prefs": None}
    for token in [value] + (extra.split() if extra else []):
        key, sep, val = token.partition("=")
        if sep and key in fields and val:
            fields[key] = val
    return fields["gh"], fields["wk"], fields["prefs"]


def _as_list(value: Any) -> list[Any]:
    if value is None:
        return []
    if isinstance(value, (list, tuple)):
        return list(value)
    size = getattr(value, "size", None)
    getter = getattr(value, "get", None)
    if size is None or getter is None:
        try:
            return list(value)
        except Exception:
            return []
    try:
        total = int(size())
    except Exception:
        return []
    out: list[Any] = []
    for index in range(total):
        try:
            out.append(getter(index))
        except Exception:
            break
    return out


def _answer_text(response: Any) -> str:
    results = _as_list(getattr(response, "results", None))
    for item in results:
        send_message = getattr(item, "send_message", None)
        if send_message is not None:
            text = str(getattr(send_message, "message", "") or "").strip()
            if text:
                return text
        for field in ("title", "description"):
            text = str(getattr(item, field, "") or "").strip()
            if text:
                return text
    return ""


def _messages_controller(account: int | None = None) -> Any:
    if account is None:
        return client_utils.get_messages_controller()
    get_client = getattr(client_utils, "get_client", None)
    if callable(get_client):
        return get_client(int(account)).get_messages_controller()
    return client_utils.get_messages_controller(account)


def _connections_manager(account: int | None = None) -> Any:
    if account is None:
        return client_utils.get_connections_manager()
    get_client = getattr(client_utils, "get_client", None)
    if callable(get_client):
        return get_client(int(account)).get_connections_manager()
    return client_utils.get_connections_manager(account)


def _send_sync(request: Any, timeout: float, account: int | None = None) -> Any:
    event = threading.Event()
    holder: dict[str, Any] = {"response": None, "error": None}

    def on_result(response: Any, error: Any) -> None:
        holder["response"] = response
        holder["error"] = error
        event.set()

    errors: list[str] = []
    token = 0
    manager = None
    get_client = getattr(client_utils, "get_client", None)
    try:
        if callable(get_client):
            # An unscoped send_request uses the selected slot, which can change during wait().
            if account is None:
                account = int(client_utils.get_selected_account())
            token = int(get_client(int(account)).send_request(request, on_result) or 0)
        elif account is None:
            try:
                manager = _connections_manager()
            except Exception:
                pass
            token = int(client_utils.send_request(request, on_result) or 0)
        else:
            token = int(client_utils.send_request(request, on_result, account=account) or 0)
    except Exception as exc:
        errors.append(f"send_request: {exc!r}")
    if not token:
        try:
            manager = _connections_manager(account)
            if manager is not None:
                proxy = client_utils.RequestCallback(on_result)
                token = int(manager.sendRequest(request, proxy) or 0)
        except Exception as exc:
            errors.append(f"sendRequest: {exc!r}")
    if not token:
        raise InlineError("; ".join(errors) or "request not sent")

    if not event.wait(timeout):
        try:
            if manager is None and account is not None:
                manager = _connections_manager(account)
            if manager is not None:
                manager.cancelRequest(token, True)
        except Exception:
            pass
        raise InlineError("timeout")
    if holder["error"] is not None:
        raise InlineError(str(holder["error"]))
    return holder["response"]


def _bot_input(controller: Any, username: str) -> Any | None:
    user = controller.getUser(username)
    if user is None:
        return None
    try:
        return controller.getInputUser(user)
    except Exception:
        return None


def _resolve_bot_user(controller: Any, username: str, timeout: float, account: int | None = None) -> Any | None:
    resolve_cls = getattr(TLRPC, "TL_contacts_resolveUsername", None)
    if resolve_cls is None:
        return None
    req = resolve_cls()
    req.username = username
    try:
        response = _send_sync(req, min(timeout, 5.0), account)
    except Exception:
        return None
    raw_users = getattr(response, "users", None)
    try:
        if raw_users is not None:
            controller.putUsers(raw_users, False)
    except Exception:
        pass
    users = _as_list(raw_users)
    if not users:
        return None
    target = None
    want = username.lower()
    for candidate in users:
        if str(getattr(candidate, "username", "") or "").lower() == want:
            target = candidate
            break
    if target is None:
        target = users[0]
    try:
        return controller.getInputUser(target)
    except Exception:
        return None


def ask(username: str, query: str, timeout: float = INLINE_TIMEOUT, account: int | None = None) -> str:
    try:
        return _ask(username, query, timeout, account)
    except InlineError:
        raise
    except Exception as exc:
        raise InlineError(f"{type(exc).__name__}: {exc}{_exc_origin(exc)}") from exc


def _ask(username: str, query: str, timeout: float = INLINE_TIMEOUT, account: int | None = None) -> str:
    username = str(username or "").strip().lstrip("@")
    if not username:
        raise InlineError("bot username is empty")

    controller = _messages_controller(account)
    if controller is None:
        raise InlineError("no messages controller")
    bot = _bot_input(controller, username)
    if bot is None:
        bot = _resolve_bot_user(controller, username, timeout, account)
    if bot is None:
        raise InlineError(f"bot @{username} not resolved")

    request = TLRPC.TL_messages_getInlineBotResults()
    request.flags = 0
    request.bot = bot
    request.peer = TLRPC.TL_inputPeerEmpty()
    request.query = str(query)
    request.offset = ""

    response = _send_sync(request, timeout, account)

    text = _answer_text(response)
    if not text:
        results = _as_list(getattr(response, "results", None))
        kinds = ",".join(type(item).__name__ for item in results[:3])
        raise InlineError(f"empty answer: results={len(results)} [{kinds}]")
    return text


class Cache:
    def __init__(self) -> None:
        self._items: dict[int, tuple[str | None, float]] = {}
        self._lock = threading.Lock()

    def get(self, tg_id: int) -> bool | str | None:
        with self._lock:
            item = self._items.get(int(tg_id))
        if item is None:
            return False
        login, stamp = item
        ttl = RESOLVE_TTL if login else RESOLVE_MISS_TTL
        if time.time() - stamp > ttl:
            return False
        return login

    def put(self, tg_id: int, login: str | None) -> None:
        with self._lock:
            self._items[int(tg_id)] = (login, time.time())

    def remove(self, tg_id: int) -> None:
        with self._lock:
            self._items.pop(int(tg_id), None)

    def clear(self) -> None:
        with self._lock:
            self._items.clear()

    def __len__(self) -> int:
        with self._lock:
            return len(self._items)
