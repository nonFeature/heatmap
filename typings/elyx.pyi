from typing import Any


class _Asset:
    def content_bytes(self) -> bytes: ...
    def content_string(self) -> str: ...
    def to_svg_bitmap(self, width: int = 32, height: int = 32, white: bool = False) -> Any: ...
    def to_svg_drawable(self, width: int | None = None, height: int | None = None) -> Any: ...
    def to_drawable(self) -> Any: ...
    path: str
    path_str: str
    java_file: Any


# Реестр на девайсе БРОСАЕТ AssetNotFoundException для отсутствующих имён, None не возвращает.
class _Assets:
    def get(self, name: str) -> _Asset: ...


class _Strings:
    def get(self, key: str, default: Any = None) -> str | None: ...
    def pluralize(self, count: int, key: str) -> str: ...


metainfo: dict[str, Any]
assets: _Assets
strings: _Strings

# from elyx import Asset — конструктор из произвольного пути (Asset.from_path).
Asset: Any


def get_environment() -> dict[str, Any]: ...
