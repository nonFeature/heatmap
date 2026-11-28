def plural_index(count: int, lang: str = "ru") -> int:
    value = abs(int(count))
    if not str(lang or "ru").lower().startswith("ru"):
        return 0 if value == 1 else 2
    value %= 100
    if 11 <= value <= 14:
        return 2
    value %= 10
    if value == 1:
        return 0
    if 2 <= value <= 4:
        return 1
    return 2
