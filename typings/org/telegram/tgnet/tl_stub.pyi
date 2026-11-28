from typing import Any

class TLRPC:
    class TL_messages_getInlineBotResults:
        flags: int
        bot: Any
        peer: Any
        query: str
        offset: str

    class TL_inputPeerEmpty:
        ...

class ConnectionsManager:
    RequestFlagFailOnServerErrors: int
    def sendRequest(self, *args: Any) -> int: ...
