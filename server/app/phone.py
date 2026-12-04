"""Нормализация казахстанских номеров: +7 / 8 / 7 / 10 цифр -> +7XXXXXXXXXX."""
import re


def normalize_phone(raw: str) -> str | None:
    if not raw:
        return None
    digits = re.sub(r"\D", "", raw)
    if len(digits) == 11 and digits[0] in "78":
        digits = "7" + digits[1:]
    elif len(digits) == 10:
        digits = "7" + digits
    else:
        # международный номер: оставляем как есть, если длина разумная
        if 7 <= len(digits) <= 15:
            return "+" + digits
        return None
    return "+" + digits
