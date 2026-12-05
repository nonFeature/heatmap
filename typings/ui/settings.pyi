from typing import Any, Callable


class Header:
    def __init__(self, text: str) -> None: ...


class Divider:
    def __init__(self, text: str | None = None) -> None: ...


class Text:
    text: str
    subtext: str | None
    icon: str | None
    accent: bool
    red: bool
    on_click: Callable[..., Any] | None
    create_sub_fragment: Callable[..., Any] | None
    link_alias: str | None

    def __init__(self, text: str, subtext: str | None = None, icon: str | None = None, accent: bool = False, red: bool = False, on_click: Callable[..., Any] | None = None, create_sub_fragment: Callable[..., Any] | None = None, link_alias: str | None = None) -> None: ...


class Input:
    key: str
    text: str
    default: str
    subtext: str | None
    icon: str | None
    on_change: Callable[..., Any] | None
    link_alias: str | None

    def __init__(self, key: str, text: str, default: str = "", subtext: str | None = None, icon: str | None = None, on_change: Callable[..., Any] | None = None, link_alias: str | None = None) -> None: ...


class Selector:
    def __init__(self, key: str, text: str, default: int, items: list[str], icon: str | None = None, on_change: Callable[..., Any] | None = None, link_alias: str | None = None) -> None: ...


class Switch:
    def __init__(self, key: str, text: str, default: bool, subtext: str | None = None, icon: str | None = None, on_change: Callable[..., Any] | None = None, link_alias: str | None = None) -> None: ...
