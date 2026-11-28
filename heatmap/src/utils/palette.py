ACCENT_STEPS = (0.0, 0.32, 0.56, 0.78, 1.0)


def argb(color: int) -> tuple[int, int, int]:
    value = int(color) & 0xFFFFFFFF
    return ((value >> 16) & 0xFF, (value >> 8) & 0xFF, value & 0xFF)


def mix(start: tuple[int, int, int], end: tuple[int, int, int], amount: float) -> tuple[int, int, int]:
    return (
        round(start[0] + (end[0] - start[0]) * amount),
        round(start[1] + (end[1] - start[1]) * amount),
        round(start[2] + (end[2] - start[2]) * amount),
    )


def accent_colors(
    background: tuple[int, int, int],
    foreground: tuple[int, int, int],
    accent: tuple[int, int, int],
) -> list[tuple[int, int, int]]:
    return [mix(background, accent, step) if step else mix(background, foreground, 0.10) for step in ACCENT_STEPS]
