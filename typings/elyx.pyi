from typing import Any


class _Asset:
    def content_bytes(self) -> bytes: ...
    path: str
    path_str: str
    java_file: Any


class _Assets:
    def get(self, name: str) -> _Asset | None: ...


class _Strings:
    def get(self, key: str, default: Any = None) -> str | None: ...
    def pluralize(self, count: int, key: str) -> str: ...


metainfo: dict[str, Any]
assets: _Assets
strings: _Strings
