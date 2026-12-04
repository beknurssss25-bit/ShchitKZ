"""2.5.2: разбор чеков БЕЗ QR (скрин перевода/оплаты, бумажный чек, фото телефоном).

Калибровка — только в таблицах ниже: добавьте слово/регулярку, и парсер её подхватит.
Каждая строка LABELS: (поле, регулярка подписи). Значение берётся с той же строки после
подписи, иначе со следующей строки (двухколоночная вёрстка чека после OCR).
Ничего не выдумываем: поле, которого нет на чеке, остаётся None.
"""
from __future__ import annotations

import re
from datetime import date, datetime

# ---------- ТАБЛИЦА ПОДПИСЕЙ (RU / KZ). Порядок важен: первая подходящая строка выигрывает. ----------
LABELS: list[tuple[str, str]] = [
    # номер чека / квитанции / транзакции
    ("receipt_number", r"№\s*квитанции|номер\s+квитанции|квитанция\s*№|түбіртек\s*№?|түбіртек\s+нөмірі"),
    ("receipt_number", r"номер\s+транзакции|транзакция\s*№?|id\s+транзакции|транзакция\s+нөмірі"),
    ("receipt_number", r"номер\s+(?:чека|операции|документа|платежа|перевода)|№\s*документа|референс|чек\s*№|№\s*чека|операция\s*№|чек\s+нөмірі"),
    ("fiscal_sign", r"\bфп\b|фискальный\s+признак|фискалдық\s+белгі"),
    ("auth_code", r"код\s+авторизации|rrn|авторизация\s+коды"),
    # дата и время
    ("date_raw", r"дата\s+и\s+время\s+(?:операции|платежа|перевода)|дата\s+платежа|дата\s+и\s+время(?:\s+по\s+астане)?|күні\s+мен\s+уақыты|дата\s+операции|дата\s+оплаты|дата|күні"),
    # стороны (оплата в магазине, оригинальный чек пользователя 02.12.2026: «ИИН/БИН продавца», «ФИО покупателя», «Оплачено», «Адрес»)
    ("seller_bin", r"иин\s*/\s*бин\s+продавца|бин\s*/\s*иин\s+продавца|бин\s+продавца|иин\s+продавца|сатушының\s+(?:жсн|бсн)(?:\s*/\s*(?:жсн|бсн))?"),
    ("buyer", r"фио\s+покупателя|покупатель|сатып\s+алушы(?:ның\s+аты-жөні)?"),
    ("address", r"адрес|мекенжай"),
    ("merchant", r"наименование\s+(?:получателя|поставщика|организации)|поставщик\s+услуг|продавец|магазин|сатушы|дүкен|торговая\s+точка|мерчант|получатель\s+платежа"),
    ("recipient", r"получатель|кому|алушы|кімге"),
    ("sender", r"отправитель|жіберуші|плательщик|төлеуші"),
    # прочее
    ("transfer_type", r"тип\s+перевода|аударым\s+түрі|вид\s+операции"),
    ("payment_method", r"оплачено(?=\s+с\s|\s*$)|төленді(?=\s+\S+\s+gold|\s*$)|способ\s+оплаты|оплата\s*:|вид\s+оплаты|төлем\s+тәсілі|откуда|қайдан"),
    ("commission", r"сумма\s+комисси\w*|комиссия|коммиссия|комиссиясы"),
    ("total", r"итого|итог|всего|к\s+оплате|сумма\s+оплаты|сумма|барлығы|жалпы|сомасы|сома|төленді"),
]
# Исправления номера чека после OCR (калибровка): на чеке оплаты «QR» + 11 цифр читается как «08…»/«0R…»/«OR…».
NUMBER_FIXES: list[tuple[str, str]] = [
    (r"^[Q0OО][R8Р](\d{11})$", r"QR\1"),
    (r"^[Q0OО9][R8Р]?(\d{11})$", r"QR\1"),   # «QR» слилось в одну букву/цифру
]
LABEL_RES = [(f, re.compile(r"(?i)^\s*(?:" + rx + r")\s*[:\-–№]?\s*")) for f, rx in LABELS]
ANY_LABEL = re.compile(r"(?i)^\s*(?:" + "|".join(rx for _, rx in LABELS) + r")\b")

# статус операции
STATUS_OK = re.compile(r"(?i)успешно|успешн|сәтті|оплачено|төленді|прошла|выполнен|орындалды|совершен")
STATUS_FAIL = re.compile(r"(?i)отклон|ошибк|не\s+прошл|қате|сәтсіз|отменен|возврат")

# Kaspi после OCR: «Казр!», «Кавр1», «Kaspi», «Каspі».
KASPI_RE = re.compile(r"(?i)\bk[aа][sсз][pр][iі1!l|]|\bк[аa][сcз][рp][iі1!l|]")
# Halyk Bank / Homebank / Народный банк (маркер банка для частичного разбора).
HALYK_RE = re.compile(r"(?i)halyk|\b[hн][aа]\W?[l1!|iіu][yуu][kк]|homebank|home\s*bank|халык|халық|народный\s+банк|народного\s+банка")
# Бумажный фискальный чек: признаки ККМ.
FISCAL_RE = re.compile(r"(?i)\bккм\b|\bрнм\b|\bзнм\b|\bофд\b|\bфп\b|фискальн|\bбин\b|\bиин\b|\bндс\b|\bққс\b")

# ---------- СУММА ----------
# знак тенге после OCR часто читается как т / Т / ? / 7 (вплотную) / «тг» / «KZT»
TENGE = r"(?:₸|тг\.?|тенге|kzt|kzт|т\b|Т\b|\?)"
NUM = r"(\d{1,3}(?:[ \u00a0\u202f]\d{3})+|\d+)(?:[.,](\d{2}))?"
AMOUNT_WITH_SIGN = re.compile(NUM + r"\s*" + TENGE, re.I)
# «15 0007» — ₸, прочитанный как 7, приклеился к последней тройке
GLUED_SEVEN = re.compile(r"^\s*(\d{1,3}(?:[ \u00a0]\d{3})*[ \u00a0]\d{3})7\s*$")
NUMBER_ONLY = re.compile(r"^\s*[-–=]?\s*" + NUM + r"\s*$")

# ---------- ДАТА ----------
DATE_NUM = re.compile(r"(?<!\d)(\d{1,2})[./-](\d{1,2})[./-](\d{2,4})(?!\d)")
TIME_RE = re.compile(r"(?<![\d:.])([01]?\d|2[0-3]):([0-5]\d)(?::([0-5]\d))?(?![\d])")
BAD_TIME_RE = re.compile(r"(?<![\d:])(2[4-9]|[3-9]\d):([0-5]\d)(?![\d])")
MONTHS = {
    # ru (родительный падеж и сокращения)
    "январ": 1, "феврал": 2, "март": 3, "апрел": 4, "ма": 5, "июн": 6, "июл": 7, "август": 8,
    "сентябр": 9, "октябр": 10, "ноябр": 11, "декабр": 12,
    # kk
    "қаңтар": 1, "ақпан": 2, "наурыз": 3, "сәуір": 4, "мамыр": 5, "маусым": 6, "шілде": 7,
    "тамыз": 8, "қыркүйек": 9, "қазан": 10, "қараша": 11, "желтоқсан": 12,
}
DATE_WORDS = re.compile(r"(?i)(?<!\d)(\d{1,2})\s+([а-яёәіңғүұқөһ]{3,10})\.?\s+(\d{4})")

# ---------- ПОЗИЦИИ бумажного чека ----------
ITEM_QTY = re.compile(r"(?i)^\s*(\d+(?:[.,]\d+)?)\s*[xх×*]\s*(\d[\d\s]*[.,]\d{2})\s*[=\-–]?\s*(\d[\d\s]*[.,]\d{2})?\s*$")
ITEM_INLINE = re.compile(r"(?i)^(.{3,40}?)\s+(\d+(?:[.,]\d+)?)\s*[xх×*]\s*(\d[\d\s]*[.,]\d{2})\s*[=\-–]?\s*(\d[\d\s]*[.,]\d{2})?\s*$")

NUMBER_TOKEN = re.compile(r"[A-ZА-ЯЁ0-9][A-ZА-ЯЁ0-9\-]{4,}", re.I)
PERSON_RE = re.compile(r"^[A-ZА-ЯЁӘІҢҒҮҰҚӨҺ][a-zа-яёәіңғүұқөһ\-]{1,30}(?:\s+[A-ZА-ЯЁӘІҢҒҮҰҚӨҺ][a-zа-яёәіңғүұқөһ\-]*\.?){1,3}$")


def to_tiyn(main: str, frac: str | None) -> int | None:
    digits = re.sub(r"\D", "", main or "")
    if not digits:
        return None
    try:
        return int(digits) * 100 + (int(frac) if frac else 0)
    except ValueError:
        return None


def fmt_amount(tiyn: int) -> str:
    t, r = divmod(tiyn, 100)
    s = f"{t:,}".replace(",", " ")
    return f"{s} ₸" if r == 0 else f"{s},{r:02d} ₸"


# Крупная сумма на чеке без знака ₸ (₸ прочитан как 7): «5007» / «500 7». На чеке тысячи всегда через пробел,
# поэтому 4+ цифр подряд с 7 в конце или одиночная 7 после пробела — это «500 ₸». (калибровка: оригинальный чек)
HERO_GLUED7 = re.compile(r"^\s*(?:(\d{1,3}(?:[ \u00a0]\d{3})*)[ \u00a0]7|(\d{3,})7)\s*$")


def _hero_amount(s: str) -> int | None:
    if not AMOUNT_WITH_SIGN.search(s):
        m = HERO_GLUED7.match(s)
        if m:
            return to_tiyn(m.group(1) or m.group(2), None)
    return _amount_in(s)


def _amount_in(s: str) -> int | None:
    m = AMOUNT_WITH_SIGN.search(s)
    if m:
        return to_tiyn(m.group(1), m.group(2))
    m = GLUED_SEVEN.match(s)
    if m:
        return to_tiyn(m.group(1), None)
    m = NUMBER_ONLY.match(s)
    if m:
        return to_tiyn(m.group(1), m.group(2))
    return None


def parse_dt(s: str) -> tuple[datetime | None, bool, str | None]:
    """(datetime, есть_время, сырой фрагмент). Понимает 04.12.2026 15:30 и «4 декабря 2026, 15:30»."""
    d = None
    raw = None
    m = DATE_NUM.search(s)
    if m:
        dd, mm, yy = int(m.group(1)), int(m.group(2)), int(m.group(3))
        if yy < 100:
            yy += 2000
        try:
            d = date(yy, mm, dd)
            raw = m.group(0)
        except ValueError:
            d = None
    if d is None:
        m = DATE_WORDS.search(s)
        if m:
            word = m.group(2).lower()
            mon = next((v for k, v in sorted(MONTHS.items(), key=lambda kv: -len(kv[0])) if word.startswith(k)), None)
            if mon:
                try:
                    d = date(int(m.group(3)), mon, int(m.group(1)))
                    raw = m.group(0)
                except ValueError:
                    d = None
    if d is None:
        return None, False, None
    tail = s[s.find(raw) + len(raw):] if raw else s
    tm = TIME_RE.search(tail) or TIME_RE.search(s)
    if tm:
        dt = datetime(d.year, d.month, d.day, int(tm.group(1)), int(tm.group(2)), int(tm.group(3) or 0))
        return dt, True, f"{raw} {tm.group(0)}"
    return datetime(d.year, d.month, d.day), False, raw


def invalid_date_like(text: str) -> str | None:
    """Строка выглядит как дата, но такой даты нет (31.02, 15.13) или время 25:10 — признак правки."""
    for m in DATE_NUM.finditer(text or ""):
        dd, mm, yy = int(m.group(1)), int(m.group(2)), int(m.group(3))
        if yy < 100:
            yy += 2000
        if not (2000 <= yy <= 2100):
            continue
        try:
            date(yy, mm, dd)
        except ValueError:
            return m.group(0)
    m = BAD_TIME_RE.search(text or "")
    if m and DATE_NUM.search(text or ""):
        return m.group(0)
    return None


def _clean(v: str | None, maxlen=80) -> str | None:
    if not v:
        return None
    v = re.sub(r"\s+", " ", v).strip(" :-–|")
    return v[:maxlen] or None


def _value_after(lines: list[str], i: int, m: re.Match) -> str:
    val = lines[i][m.end():].strip()
    if not val and i + 1 < len(lines) and not ANY_LABEL.match(lines[i + 1]):
        val = lines[i + 1].strip()
    return val


def _two_column(lines: list[str]) -> dict[str, str]:
    """На скрине чека: колонка подписей, потом колонка значений (OCR читает столбцами).

    Ищем подряд идущие строки-подписи без значений, затем столько же строк-значений.
    """
    out: dict[str, str] = {}
    i = 0
    while i < len(lines):
        block: list[str] = []
        j = i
        while j < len(lines):
            hit = next((f for f, rx in LABEL_RES if (mm := rx.match(lines[j])) and not lines[j][mm.end():].strip()), None)
            if not hit:
                break
            block.append(hit)
            j += 1
        if len(block) >= 2:
            vals = [ln for ln in lines[j:j + len(block) + 2] if ln.strip()]
            for f, v in zip(block, vals):
                if ANY_LABEL.match(v):
                    break
                out.setdefault(f, v.strip())
            i = j + len(block)
        else:
            i += 1
    return out


def _fix_payment(v: str | None) -> str | None:
    """OCR «с Казр! бо!а» -> «с Kaspi Gold» (калибровка по оригинальному чеку)."""
    kre = re.compile(r"(?i)k[aа][sсз][pр][iі1!l|]|к[аa][сcзв][рp][iі1!l|]")
    if not v or not kre.search(v):
        return v
    tail = kre.split(v, 1)[1].lower()
    card = " Gold" if re.search(r"g[o0о]|б[о0]|[гg]ол|gold", tail) else " Red" if re.search(r"r[e3е]d|ред", tail) else ""
    prefix = "с " if re.match(r"(?i)^\s*с\s?[kк]", v) else ""
    return f"{prefix}Kaspi{card}"


def parse_text(text: str, line_heights: list[float] | None = None) -> dict:
    """Все поля чека из OCR-текста. line_heights — высоты строк (если OCR их дал): крупная сумма."""
    lines = [ln.strip() for ln in (text or "").splitlines() if ln.strip()]
    # сначала двухколоночная вёрстка (подписи столбцом, затем значения), потом «подпись: значение»
    found: dict[str, str] = dict(_two_column(lines))
    for i, ln in enumerate(lines):
        for f, rx in LABEL_RES:
            m = rx.match(ln)
            if m:
                val = _value_after(lines, i, m)
                if val and not ANY_LABEL.match(val):
                    found.setdefault(f, val)
                break

    # --- сумма: подпись «Итого/Сумма» → самая крупная строка с числом → число со знаком ₸
    amount = None
    amount_src = None
    if found.get("total"):
        amount = _amount_in(found["total"])
        amount_src = "label" if amount is not None else None
    if amount is None and line_heights and len(line_heights) == len(lines):
        # «герой»-сумма на экране чека набрана самым крупным шрифтом
        cands = [(h, ln) for h, ln in zip(line_heights, lines) if re.search(r"\d", ln) and _amount_in(ln) is not None
                 and not DATE_NUM.search(ln) and not TIME_RE.search(ln)]
        if cands:
            h, ln = max(cands, key=lambda x: x[0])
            med = sorted(line_heights)[len(line_heights) // 2]
            if h >= 1.4 * med:
                amount = _hero_amount(ln)
                amount_src = "large_font"
    if amount is None:
        vals = []
        for ln in lines:
            if re.search(r"(?i)комисс", ln):
                continue
            m = AMOUNT_WITH_SIGN.search(ln)
            if m and not DATE_NUM.search(ln):
                v = to_tiyn(m.group(1), m.group(2))
                if v:
                    vals.append(v)
            else:
                g = GLUED_SEVEN.match(ln)
                if g:
                    vals.append(to_tiyn(g.group(1), None))
        if vals:
            amount = max(v for v in vals if v is not None)
            amount_src = "tenge_sign"

    # --- дата/время
    dt, has_time, dt_raw = (None, False, None)
    if found.get("date_raw"):
        dt, has_time, dt_raw = parse_dt(found["date_raw"] + " " + text[:0])
        if dt and not has_time:
            # время может стоять отдельной подписью «Время: 14:37» на той же строке, что и дата
            for ln in lines:
                if dt_raw and dt_raw in ln:
                    dt2, ht2, raw2 = parse_dt(ln)
                    if ht2:
                        dt, has_time, dt_raw = dt2, ht2, raw2
                    break
    if dt is None:
        for ln in lines:
            dt, has_time, dt_raw = parse_dt(ln)
            if dt:
                break

    # --- номер
    number = None
    for key in ("receipt_number",):
        v = found.get(key)
        if v:
            t = NUMBER_TOKEN.search(v.replace(" ", ""))
            number = t.group(0) if t else None
            if number and (KASPI_RE.search(text or "") or re.search(r"(?i)оплата\s+совершена", text or "")):
                for rx, rp in NUMBER_FIXES:
                    number = re.sub(rx, rp, number)
    if number is None:
        m = re.search(r"(?i)(?:чек|квитанц\w*|транзакц\w*|түбіртек)\s*№?\s*[:\-]?\s*([A-ZА-ЯЁ0-9\-]{5,})", text or "")
        if m:
            number = m.group(1)

    # --- стороны
    merchant = _clean(found.get("merchant"))
    if not merchant:
        m = re.search(r"(?im)^\s*((?:ТОО|ИП|АО|ЖШС|ЖК|T00|Т00|TOO)\b.{2,60})$", text or "")
        merchant = _clean(m.group(1)) if m else None
    if merchant:  # OCR: «Т00»/«TOO» -> «ТОО»
        merchant = re.sub(r"^(?:T00|Т00|TOO|T0O|ТО0)\b", "ТОО", merchant)
    # Оплата в магазине: короткое название точки строкой выше юр. лица («Магжан» над «ИП …»)
    shop_name = None
    if merchant:
        for i, ln in enumerate(lines):
            if i > 0 and merchant[:12] in ln:
                prev = re.sub(r"^[A-ZА-ЯЁ]\s+", "", lines[i - 1]).strip()  # «M Магжан» — буква-аватар
                if (2 <= len(prev) <= 40 and not ANY_LABEL.match(prev) and not re.search(r"\d", prev)
                        and not STATUS_OK.search(prev) and not KASPI_RE.search(prev)):
                    shop_name = _clean(prev, 40)
                break
    seller_bin = None
    if found.get("seller_bin"):
        m = re.search(r"\d{12}", found["seller_bin"].replace(" ", ""))
        seller_bin = m.group(0) if m else None
    buyer = _clean(found.get("buyer"), 40)
    address = _clean(found.get("address"), 80)
    recipient = _clean(found.get("recipient"))
    sender = _clean(found.get("sender"))
    if not recipient and STATUS_OK.search(text or ""):
        # Перевод: имя получателя крупно сразу под суммой, без подписи
        for ln in lines[:12]:
            if (PERSON_RE.match(ln) and not ANY_LABEL.match(ln) and ln != sender and not KASPI_RE.search(ln)
                    and not (found.get("buyer") and found["buyer"].strip() == ln)):
                recipient = ln
                break

    # --- позиции (бумажный чек)
    items = []
    for i, ln in enumerate(lines):
        m = ITEM_INLINE.match(ln)
        if m:
            items.append({"name": _clean(m.group(1), 40), "qty": m.group(2), "price": m.group(3).replace(" ", ""),
                          "sum": (m.group(4) or "").replace(" ", "") or None})
            continue
        m = ITEM_QTY.match(ln)
        if m and i > 0 and not ITEM_QTY.match(lines[i - 1]) and not re.search(r"\d", lines[i - 1][:3]):
            items.append({"name": _clean(lines[i - 1], 40), "qty": m.group(1), "price": m.group(2).replace(" ", ""),
                          "sum": (m.group(3) or "").replace(" ", "") or None})
    items_total = None
    if items:
        try:
            s = 0.0
            for it in items:
                s += float((it["sum"] or "0").replace(",", ".")) or float(it["qty"].replace(",", ".")) * float(it["price"].replace(",", "."))
            items_total = int(round(s * 100))
        except ValueError:
            items_total = None

    commission = _clean(found.get("commission"), 30)
    return {
        "amount": amount,
        "amount_raw": fmt_amount(amount) if amount is not None else None,
        "amount_source": amount_src,
        "datetime": dt.isoformat(sep=" ") if dt else None,
        "date": dt.date().isoformat() if dt else None,
        "time": dt.strftime("%H:%M") if dt and has_time else None,
        "date_raw": dt_raw,
        "receipt_number": number,
        "fiscal_sign": _clean(found.get("fiscal_sign"), 30),
        "merchant": merchant,
        "shop_name": shop_name,
        "seller_bin": seller_bin,
        "buyer": buyer,
        "address": address,
        "recipient": recipient,
        "sender": sender,
        "payment_method": _fix_payment(_clean(found.get("payment_method"), 40)),
        "transfer_type": _clean(found.get("transfer_type"), 40),
        "commission": commission,
        "items": items[:30],
        "items_total": items_total,
        "status_ok": bool(STATUS_OK.search(text or "")),
        "status_failed": bool(STATUS_FAIL.search(text or "")),
        "kaspi_mark": bool(KASPI_RE.search(text or "")),
        "halyk_mark": bool(HALYK_RE.search(text or "")),
        # банк по тексту: Halyk разбирается частично (нет настоящих образцов), поэтому partial=True
        "bank": ("halyk" if HALYK_RE.search(text or "") and not KASPI_RE.search(text or "")
                 else "kaspi" if KASPI_RE.search(text or "") and not HALYK_RE.search(text or "") else None),
        "partial": bool(HALYK_RE.search(text or "")) and not KASPI_RE.search(text or ""),
        # «Чек не является фискальным» — это НЕ признак фискального чека
        "fiscal": bool(FISCAL_RE.search(re.sub(r"(?i)не\s+является\s+фискальн\w*", "", text or ""))),
        "invalid_date": invalid_date_like(text or ""),
    }


def field_count(p: dict) -> int:
    keys = ("amount", "date", "receipt_number", "merchant", "recipient", "sender", "time")
    return sum(1 for k in keys if p.get(k)) + (1 if p.get("items") else 0)
