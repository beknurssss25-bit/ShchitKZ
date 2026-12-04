"""Синтетические чеки Kaspi БЕЗ QR для тестов (PIL). Детерминированно (seed).

kinds:
  transfer_ru   — скрин «Перевод успешно совершён» (как в приложении Kaspi), без QR
  transfer_kk   — то же на казахском
  payment_ru    — оплата в магазине (Kaspi QR/Pay), продавец + номер транзакции
  paper_ru      — бумажный фискальный чек магазина (позиции, ИТОГО, ФП, оплата Kaspi)
  photo         — любой из них, «снятый телефоном»: поворот, шум, размытие, неровный свет
"""
from __future__ import annotations

import io
import random
from datetime import datetime, timedelta

from PIL import Image, ImageDraw, ImageFilter, ImageFont

DV = "/usr/share/fonts/truetype/dejavu/"


def _f(size, bold=False, mono=False):
    name = ("DejaVuSansMono" if mono else "DejaVuSans") + ("-Bold" if bold else "") + ".ttf"
    return ImageFont.truetype(DV + name, size)


def _dt(days_ago=1):
    d = datetime.now() - timedelta(days=days_ago)
    return d.replace(hour=14, minute=37, second=12, microsecond=0)


def transfer(lang="ru", amount="15 000", number="128734650912", when=None, recipient="Айгерим С.",
             sender="Нуржан Б.", amount_font=None, extra_lines=()):
    when = when or _dt()
    W, H = 720, 1180
    img = Image.new("RGB", (W, H), "white")
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, W, 90], fill=(242, 58, 46))
    d.text((40, 24), "Kaspi.kz", font=_f(36, True), fill="white")
    title = "Перевод успешно совершён" if lang == "ru" else "Аударым сәтті орындалды"
    d.text((40, 130), title, font=_f(30, True), fill=(20, 20, 20))
    d.text((40, 200), f"{amount} ₸", font=amount_font or _f(54, True), fill=(20, 20, 20))
    d.text((40, 285), recipient, font=_f(30), fill=(60, 60, 60))
    if lang == "ru":
        rows = [("Тип перевода", "Клиенту Kaspi"), ("№ квитанции", number),
                ("Дата и время", when.strftime("%d.%m.%Y %H:%M")), ("Комиссия", "0 ₸"),
                ("Отправитель", sender), ("Откуда", "Kaspi Gold")]
    else:
        rows = [("Аударым түрі", "Kaspi клиентіне"), ("Түбіртек №", number),
                ("Күні мен уақыты", when.strftime("%d.%m.%Y %H:%M")), ("Комиссия", "0 ₸"),
                ("Жіберуші", sender), ("Қайдан", "Kaspi Gold")]
    y = 380
    for k, v in list(rows) + list(extra_lines):
        d.text((40, y), k, font=_f(26), fill=(120, 120, 120))
        d.text((360, y), v, font=_f(26), fill=(20, 20, 20))
        y += 70
    return img


def payment(amount="7 450", number="QR-4471029385", when=None, merchant="ТОО «Magnum Cash&Carry»"):
    when = when or _dt()
    img = Image.new("RGB", (720, 1000), "white")
    d = ImageDraw.Draw(img)
    d.rectangle([0, 0, 720, 90], fill=(242, 58, 46))
    d.text((40, 24), "Kaspi.kz", font=_f(36, True), fill="white")
    d.text((40, 130), "Оплата прошла успешно", font=_f(30, True), fill=(20, 20, 20))
    d.text((40, 200), f"{amount} ₸", font=_f(54, True), fill=(20, 20, 20))
    rows = [("Продавец", merchant), ("Номер транзакции", number),
            ("Дата и время", when.strftime("%d.%m.%Y %H:%M:%S")), ("Способ оплаты", "Kaspi Gold")]
    y = 320
    for k, v in rows:
        d.text((40, y), k, font=_f(24), fill=(120, 120, 120))
        d.text((40, y + 32), v, font=_f(28), fill=(20, 20, 20))
        y += 100
    return img


def paper(when=None, items=(("Молоко 2.5% 1л", 1, 690), ("Хлеб пшеничный", 2, 250), ("Сыр Российский", 1, 2890)),
          number="0000487", fp="3820449175"):
    when = when or _dt()
    img = Image.new("RGB", (600, 1100), (250, 250, 246))
    d = ImageDraw.Draw(img)
    m = _f(22, mono=True)
    lines = ["ТОО \"SMALL\"", "БИН 180940012345", "г. Алматы, пр. Абая 52", "ККМ 010102345678", "",
             f"ЧЕК № {number}", f"Дата: {when.strftime('%d.%m.%Y')} Время: {when.strftime('%H:%M')}", "-" * 34]
    total = 0
    for name, q, p in items:
        s = q * p
        total += s
        lines.append(name)
        lines.append(f"  {q} x {p:.2f}".ljust(22) + f"={s:.2f}".rjust(12))
    lines += ["-" * 34, f"ИТОГО:".ljust(20) + f"{total:.2f}".rjust(14), "Оплата: Kaspi QR",
              f"ФП: {fp}", "Спасибо за покупку!"]
    y = 30
    for ln in lines:
        d.text((30, y), ln, font=m, fill=(25, 25, 25))
        y += 34
    return img, total


def photo(img: Image.Image, seed=3, angle=4.0):
    """Как снято телефоном: фон, поворот, неравномерный свет, шум, лёгкое размытие, JPEG."""
    rnd = random.Random(seed)
    bg = Image.new("RGB", (int(img.width * 1.25), int(img.height * 1.2)), (96, 84, 70))
    bg.paste(img, ((bg.width - img.width) // 2, (bg.height - img.height) // 2))
    rot = bg.rotate(angle, resample=Image.BICUBIC, expand=False, fillcolor=(96, 84, 70))
    # неравномерный свет: градиент слева направо
    grad = Image.linear_gradient("L").rotate(90).resize(rot.size)
    shade = Image.merge("RGB", [grad.point(lambda v: 170 + v * 85 // 255)] * 3)
    from PIL import ImageChops
    lit = ImageChops.multiply(rot, shade)
    px = lit.load()
    for _ in range(lit.width * lit.height // 40):
        x, y = rnd.randrange(lit.width), rnd.randrange(lit.height)
        n = rnd.randint(-40, 40)
        r, g, b = px[x, y]
        px[x, y] = (max(0, min(255, r + n)), max(0, min(255, g + n)), max(0, min(255, b + n)))
    lit = lit.filter(ImageFilter.GaussianBlur(0.8))
    return lit


def to_bytes(img: Image.Image, fmt="PNG", quality=80) -> bytes:
    buf = io.BytesIO()
    img.convert("RGB").save(buf, format=fmt, **({"quality": quality} if fmt == "JPEG" else {}))
    return buf.getvalue()
