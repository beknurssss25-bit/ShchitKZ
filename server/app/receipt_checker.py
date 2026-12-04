"""Проверка скриншота/фото чека.

Это ЭВРИСТИКА, не подтверждение банка. Формат официальной ссылки мы не выдумываем:
если в QR есть URL — проверяем только домен (должен быть официальным или его поддоменом)
и сравниваем те параметры, которые реально удалось прочитать (сумма, дата, номер).
"""
from __future__ import annotations

import contextvars
import io
import re
from datetime import date, datetime
from urllib.parse import parse_qs, unquote, urlparse

from .text_analyzer import level_for
from .url_checker import check_url_heuristics

KASPI = "kaspi.kz"
# Доверенные домены банков (сам домен и его поддомены; никаких «похожих» окончаний).
BANK_DOMAINS: dict[str, tuple[str, ...]] = {
    "kaspi": (KASPI,),
    "halyk": ("halykbank.kz", "homebank.kz"),
}
BANK_BRANDS = ("kaspi", "halyk", "homebank")  # бренды для поиска подделок в домене QR

# Типичные слова «генераторов» фейковых чеков — не названия банков.
FAKE_RE = re.compile(
    r"fake\s*receipt|receipt\s*generator|чек.?генератор|генератор чек|шаблон чек|"
    r"тест(?:овый)?\s*чек|dummy\s*(?:check|receipt)|sample receipt|lorem ipsum|"
    r"photoshop|mock\s*receipt|demo\s*чек|"
    r"образец|не\s*чек",
    re.I,
)

AMOUNT_RE = [
    # ₸ — не буква, поэтому \b после знака не срабатывает в конце строки.
    re.compile(r"(\d[\d\s]{0,14}(?:[.,]\d{2})?)\s*(?:₸|(?:тг\.?|тенге|kzt|tg)\b)", re.I),
    re.compile(r"(?:сумма|сома|amount|итог|всего|барлығы|жалпы)\s*[:\-–]?\s*(\d[\d\s]{0,14}(?:[.,]\d{2})?)", re.I),
]
DATE_RE = re.compile(
    # (?<!\d): дата может идти сразу после слова («по Астане27.11.2026»), без границы слова.
    r"(?<!\d)(\d{1,2}[./]\d{1,2}[./]\d{2,4})(?:\s+(\d{1,2}:\d{2}(?::\d{2})?))?"
)
ISO_DATE_RE = re.compile(r"\b(\d{4}-\d{2}-\d{2})(?:[ T](\d{1,2}:\d{2}(?::\d{2})?))?\b")
RECEIPT_RE = re.compile(
    r"(?:№\s*)?(?:чек|квитанц(?:ия|ии)?|операц(?:ия|ии)|транзакц(?:ия|ии)?|receipt|txn|document)"
    r"\s*(?:№|no\.?|number|номер)?\s*[:\-–№]?\s*([A-ZА-ЯЁ0-9\-]{6,})",
    re.I,
)
RECIPIENT_RE = re.compile(
    r"(?:получател[ьяе]|кому|алушы|receiver|recipient|бен[еe]фициа)\s*[:\-–]?\s*(.+)",
    re.I,
)
SENDER_RE = re.compile(
    r"(?:отправител[ьяе]|жіберуші|sender)\s*[:\-–]?\s*(.+)",
    re.I,
)
SUCCESS_RE = re.compile(r"\b(успешно|успешн(?:ая|о)|сәтті|completed|success|оплачено|жүргізілді)\b", re.I)
COMMISSION_RE = re.compile(r"комисс|commission|коміссия", re.I)
# «Нурлан Т.» / «Сериков А. К.» — короткое ФИО, в том числе без подписи «Получатель».
PERSON_LINE_RE = re.compile(
    r"^[A-ZА-ЯЁӘІҢҒҮҰҚӨҺ][A-Za-zА-Яа-яЁёӘәІіҢңҒғҮүҰұҚқӨөҺһ\-]{0,40}"
    r"(?:\s+[A-ZА-ЯЁӘІҢҒҮҰҚӨҺ]\.?){0,3}\.?$",
)
KASPI_LABEL_RE = re.compile(
    r"(?im)(тип перевода|№\s*квитанции|номер квитанции|дата и время(?:\s+по\s+астане)?|"
    r"комиссия|отправитель|жіберуші|откуда|получатель|алушы|"
    r"дата операции|номер чека|номер операции|номер транзакции|плательщик|төлеуші)\s*[:\-–]?\s*"
)

# Ключи, которые могут встретиться в query/fragment QR. Это не «официальный формат чека»,
# а обычные имена полей, которые встречаются в платёжных ссылках.
QR_AMOUNT_KEYS = {"amount", "sum", "summa", "suma", "amt", "total", "value", "summa_kzt", "kzt"}
QR_DATE_KEYS = {"date", "dt", "time", "datetime", "created", "paid", "day"}
QR_NUMBER_KEYS = {"receipt", "check", "cheque", "txn", "transaction", "id", "nomer", "number",
                  "ref", "reference", "acc", "account", "operation", "oper", "doc", "qr"}

T = {
    "no_qr": ("Чек прочитан по тексту: проверьте поступление в приложении банка — по картинке нельзя убедиться, что деньги пришли",
              "Чек мәтін бойынша оқылды: түсімді банк қолданбасынан тексеріңіз — сурет бойынша ақша түскенін растау мүмкін емес"),
    # 2.5.2: чек без QR — дополнительные поля и проверки
    "merchant_ok": ("Продавец / магазин: {v}", "Сатушы / дүкен: {v}"),
    "items_ok": ("Позиций в чеке: {n}, сумма позиций {v}", "Чектегі тауарлар: {n}, жалпы сомасы {v}"),
    "items_mismatch": ("Сумма позиций ({a}) не совпадает с итогом ({b}) — проверьте чек внимательно",
                       "Тауарлар сомасы ({a}) жалпы сомамен ({b}) сәйкес емес — чекті мұқият тексеріңіз"),
    "invalid_date": ("На чеке несуществующая дата или время ({v}) — так бывает на исправленных чеках",
                     "Чекте жоқ күн немесе уақыт ({v}) — бұл түзетілген чектерде болады"),
    "amount_unusual": ("Необычная сумма ({v}) — проверьте поступление в приложении банка",
                       "Әдеттен тыс сома ({v}) — түсімді банк қолданбасынан тексеріңіз"),
    "date_old": ("Чеку больше {d} дней ({v}) — это может быть старый чек", "Чек {d} күннен ескі ({v}) — бұл ескі чек болуы мүмкін"),
    "status_failed": ("На чеке есть слова об ошибке, отмене или возврате операции",
                      "Чекте операцияның қатесі, бас тартуы немесе қайтарылуы туралы сөздер бар"),
    "qr_official": ("QR ведёт на официальный домен банка",
                    "QR банктің ресми доменіне сілтейді"),
    "qr_lookalike": ("QR ведёт на поддельный адрес банка",
                     "QR банкке ұқсас жалған мекенжайға сілтейді"),
    "qr_other": ("QR ведёт на чужой сайт ({h}), а не на сайт банка",
                 "QR бөгде сайтқа ({h}) сілтейді, банк сайты емес"),
    "qr_not_url": ("QR не является ссылкой на сайт банка — официальную страницу проверки открыть нельзя",
                   "QR банк сайтының сілтемесі емес — ресми тексеру бетін ашу мүмкін емес"),
    "amount_ok": ("Сумма на чеке: {v}", "Чектегі сома: {v}"),
    "amount_missing": ("На чеке не найдена сумма", "Чекте сома табылмады"),
    "date_ok": ("Дата на чеке: {v}", "Чектегі күні: {v}"),
    "date_missing": ("На чеке не найдены дата и время", "Чекте күн мен уақыт табылмады"),
    "date_future": ("Дата чека в будущем ({v}) — так бывает на поддельных скринах",
                    "Чек күні болашақта ({v}) — бұл жалған скриншоттарда болады"),
    "dates_disagree": ("На чеке указаны разные дата и время ({a} и {b})",
                       "Чекте әртүрлі күн мен уақыт көрсетілген ({a} және {b})"),
    "number_ok": ("Номер чека/операции: {v}", "Чек/операция нөмірі: {v}"),
    "number_missing": ("На чеке не найден номер квитанции или операции",
                       "Чекте квитанция немесе операция нөмірі табылмады"),
    "number_suspicious": ("Номер чека/операции выглядит нетипично ({v})",
                          "Чек/операция нөмірі әдеттен тыс көрінеді ({v})"),
    "font_mismatch": ("Шрифт суммы отличается от остального текста чека — так бывает на поддельных скринах",
                      "Сома жазуының қарібі чектің қалған мәтінінен бөлек — бұл жалған скриншоттарда болады"),
    "recipient_ok": ("Получатель: {v}", "Алушы: {v}"),
    "recipient_missing": ("На чеке не указан получатель", "Чекте алушы көрсетілмеген"),
    "sender_ok": ("Отправитель: {v}", "Жіберуші: {v}"),
    "status_ok": ("Статус «Успешно» найден", "«Сәтті» мәртебесі табылды"),
    "status_missing": ("Не найден статус «Успешно»", "«Сәтті» мәртебесі табылмады"),
    "fake_words": ("В тексте есть слова, типичные для генераторов фейковых чеков",
                   "Мәтінде жалған чек генераторларына тән сөздер бар"),
    "amt_mismatch": ("Сумма в QR ({q}) не совпадает с суммой на чеке ({t})",
                     "QR-дағы сома ({q}) чектегі сомамен ({t}) сәйкес емес"),
    "amt_match": ("Сумма в QR и на чеке совпадает ({v})",
                  "QR-дағы және чектегі сома сәйкес ({v})"),
    "date_mismatch": ("Дата в QR ({q}) не совпадает с датой на чеке ({t})",
                      "QR-дағы күн ({q}) чектегі күнмен ({t}) сәйкес емес"),
    "date_match": ("Дата в QR и на чеке совпадает ({v})",
                   "QR-дағы және чектегі күн сәйкес ({v})"),
    "num_mismatch": ("Номер в QR ({q}) не совпадает с номером на чеке ({t})",
                     "QR-дағы нөмір ({q}) чектегі нөмірмен ({t}) сәйкес емес"),
    "num_match": ("Номер в QR и на чеке совпадает ({v})",
                  "QR-дағы және чектегі нөмір сәйкес ({v})"),
    "halyk_partial": ("Чек Halyk разобран частично: сверьте сумму, дату и номер с приложением банка",
                      "Halyk чегі ішінара талданды: соманы, күнді және нөмірді банк қолданбасымен салыстырыңыз"),
    "disclaimer": ("Это эвристическая проверка, а не подтверждение банка. "
                   "Скачайте чек, не доверяйте скрину — проверьте поступление в своём приложении банка.",
                   "Бұл эвристикалық тексеру, банктің растауы емес. "
                   "Чекті жүктеп алыңыз, скриншотқа сенбеңіз — түсімді өз банк қолданбаңызда тексеріңіз."),
}


def _t(key: str, lang: str, **kw) -> str:
    ru, kk = T[key]
    return (kk if lang == "kk" else ru).format(**kw)


def parse_amount(raw: str | None) -> int | None:
    """Сумма в тиынах (1/100 тенге). None, если не разобрали."""
    if not raw:
        return None
    s = raw.strip().replace("\xa0", " ").replace(" ", "").replace(",", ".")
    s = re.sub(r"[^\d.]", "", s)
    if not s:
        return None
    try:
        return int(round(float(s) * 100))
    except ValueError:
        return None


def format_amount(tiyn: int) -> str:
    tenge, rest = divmod(tiyn, 100)
    return f"{tenge} ₸" if rest == 0 else f"{tenge},{rest:02d} ₸"


def parse_date(raw: str | None, time_part: str | None = None) -> date | None:
    if not raw:
        return None
    raw = raw.strip()
    for fmt in ("%d.%m.%Y", "%d.%m.%y", "%d/%m/%Y", "%d/%m/%y", "%Y-%m-%d"):
        try:
            return datetime.strptime(raw, fmt).date()
        except ValueError:
            continue
    return None


DATE_TOLERANCE_SEC = 120

# Подсказки с картинки (шрифт суммы), если analyze_receipt вызван сразу после ocr_image.
_image_hints: contextvars.ContextVar[dict | None] = contextvars.ContextVar(
    "receipt_image_hints", default=None,
)

_AMOUNT_LABEL_RE = re.compile(
    r"(сумма|сома|amount|итог|всего|барлығы|жалпы|₸|тг\.?|тенге|kzt)",
    re.I,
)


def iter_receipt_datetimes(text: str) -> list[tuple[datetime, bool, str]]:
    """Все даты/время на чеке: (datetime, есть ли время, исходная строка)."""
    out: list[tuple[datetime, bool, str]] = []
    seen: set[tuple] = set()
    for rx in (DATE_RE, ISO_DATE_RE):
        for m in rx.finditer(text or ""):
            date_s = m.group(1)
            time_s = m.group(2) if m.lastindex and m.lastindex >= 2 else None
            d = parse_date(date_s)
            if not d:
                continue
            raw = " ".join(x for x in (date_s, time_s) if x)
            has_time = False
            dt = datetime(d.year, d.month, d.day)
            if time_s:
                try:
                    parts = [int(p) for p in time_s.split(":")]
                    while len(parts) < 3:
                        parts.append(0)
                    dt = datetime(d.year, d.month, d.day, parts[0], parts[1], parts[2])
                    has_time = True
                except ValueError:
                    pass
            key = (dt, has_time, raw)
            if key not in seen:
                seen.add(key)
                out.append((dt, has_time, raw))
    return out


def datetimes_disagree(
    items: list[tuple[datetime, bool, str]], tolerance_sec: int = DATE_TOLERANCE_SEC
) -> tuple[str, str] | None:
    """Если две отметки расходятся больше чем на tolerance — вернуть их сырые строки."""
    for i, (a, at, ar) in enumerate(items):
        for b, bt, br in items[i + 1:]:
            if at and bt:
                if abs((a - b).total_seconds()) > tolerance_sec:
                    return ar, br
            elif a.date() != b.date():
                return ar, br
    return None


def is_atypical_receipt_number(s: str | None) -> bool:
    """Слишком короткий номер или из одной и той же цифры/буквы (000000, 111111)."""
    if not s:
        return False
    alnum = re.sub(r"\W", "", s)
    if len(alnum) < 6:
        return True
    return len(set(alnum.upper())) <= 1


def _prepare_receipt_image(data: bytes):
    from PIL import Image
    img = Image.open(io.BytesIO(data))
    if img.mode not in ("RGB", "L"):
        img = img.convert("RGB")
    if max(img.size) < 1000:
        img = img.resize((img.width * 2, img.height * 2))
    return img


def _word_metrics(img, box: tuple[int, int, int, int]) -> dict | None:
    """Высота бокса, толщина штриха и наклон чернил в вырезке слова."""
    l, t, w, h = box
    if w < 2 or h < 2:
        return None
    crop = img.crop((l, t, l + w, t + h)).convert("L")
    pix = crop.load()
    cw, ch = crop.size
    ink = [(x, y) for y in range(ch) for x in range(cw) if pix[x, y] < 180]
    if len(ink) < 20:
        return None
    n = len(ink)
    mean_x = sum(x for x, _ in ink) / n
    mean_y = sum(y for _, y in ink) / n
    var_y = sum((y - mean_y) ** 2 for _, y in ink) / n
    cov_xy = sum((x - mean_x) * (y - mean_y) for x, y in ink) / n
    slant = (cov_xy / var_y) if var_y > 1e-6 else 0.0
    runs: list[int] = []
    for y in range(ch):
        run = 0
        for x in range(cw):
            if pix[x, y] < 180:
                run += 1
            elif run:
                runs.append(run)
                run = 0
        if run:
            runs.append(run)
    runs.sort()
    stroke = float(runs[len(runs) // 2]) if runs else 0.0
    return {"h": float(h), "stroke": stroke, "slant": float(slant)}


def _median(vals: list[float]) -> float:
    s = sorted(vals)
    return s[len(s) // 2]


def amount_font_mismatch(image_src) -> bool:
    """Эвристика: сумма набрана другим кеглем/начертанием, чем остальной текст.

    Сравниваем высоту глифов и толщину штриха цифр суммы с другими цифрами на чеке.
    Должна ловить receipt_fake_test.png и не срабатывать на samples/receipt_ok.png.
    """
    try:
        import pytesseract
        from PIL import Image
    except Exception:
        return False
    try:
        if isinstance(image_src, (bytes, bytearray)):
            img = _prepare_receipt_image(bytes(image_src))
        else:
            img = image_src
            if getattr(img, "mode", "RGB") not in ("RGB", "L"):
                img = img.convert("RGB")
            if max(img.size) < 1000:
                img = img.resize((img.width * 2, img.height * 2))
        data = pytesseract.image_to_data(img, lang="rus+kaz", output_type=pytesseract.Output.DICT)
    except Exception:
        return False

    words: list[dict] = []
    for i in range(len(data["text"])):
        t = (data["text"][i] or "").strip()
        if not t:
            continue
        try:
            conf = float(data["conf"][i])
        except (TypeError, ValueError):
            conf = -1
        if conf < 0:
            continue
        box = (int(data["left"][i]), int(data["top"][i]), int(data["width"][i]), int(data["height"][i]))
        words.append({"text": t, "conf": conf, "box": box, "top": box[1], "h": box[3]})
    if not words:
        return False

    lines: list[list[dict]] = []
    for w in sorted(words, key=lambda x: (x["top"], x["box"][0])):
        placed = False
        for line in lines:
            if abs(w["top"] - line[0]["top"]) <= max(8, 0.45 * line[0]["h"]):
                line.append(w)
                placed = True
                break
        if not placed:
            lines.append([w])

    amount_line = None
    for line in lines:
        blob = " ".join(w["text"] for w in line)
        if _AMOUNT_LABEL_RE.search(blob) and any(re.search(r"\d", w["text"]) for w in line):
            amount_line = line
            break
        if AMOUNT_RE[0].search(blob):
            amount_line = line
            break
    if not amount_line:
        return False

    def is_amount_token(w: dict) -> bool:
        if not re.search(r"\d", w["text"]):
            return False
        return not _AMOUNT_LABEL_RE.fullmatch(w["text"])

    amount_words = [w for w in amount_line if is_amount_token(w)]
    if not amount_words:
        return False

    median_h = _median([float(w["h"]) for w in words])
    body_words = []
    for w in words:
        if w in amount_words:
            continue
        # строка статуса в шапке скрина (время, батарея)
        if w["top"] < img.height * 0.06 and w["h"] < 0.7 * median_h:
            continue
        if re.search(r"\d{2,}", w["text"]):
            body_words.append(w)
    if len(body_words) < 2:
        body_words = [
            w for w in words
            if w not in amount_line
            and w["conf"] >= 60
            and w["h"] >= 0.7 * median_h
            and w["top"] >= img.height * 0.06
        ]
    if len(body_words) < 2:
        return False

    amt_metrics = [m for w in amount_words if (m := _word_metrics(img, w["box"]))]
    body_metrics = [m for w in body_words if (m := _word_metrics(img, w["box"]))]
    if not amt_metrics or not body_metrics:
        return False

    amt_h = _median([m["h"] for m in amt_metrics])
    body_h = _median([m["h"] for m in body_metrics])
    amt_s = _median([m["stroke"] for m in amt_metrics])
    body_s = _median([m["stroke"] for m in body_metrics])
    height_ratio = (amt_h / body_h) if body_h else 1.0
    stroke_ratio = (amt_s / body_s) if body_s else 1.0
    height_div = max(height_ratio, (1 / height_ratio) if height_ratio else 1.0)
    stroke_div = max(stroke_ratio, (1 / stroke_ratio) if stroke_ratio else 1.0)
    return height_div >= 1.28 or stroke_div >= 1.40


# Визуально одинаковые буквы кириллицы и латиницы — OCR часто их путает в номерах чеков.
_CYR_LAT = str.maketrans({
    "А": "A", "В": "B", "С": "C", "Е": "E", "Н": "H", "К": "K", "М": "M",
    "О": "O", "Р": "P", "Т": "T", "Х": "X", "У": "Y",
    "а": "A", "в": "B", "с": "C", "е": "E", "н": "H", "к": "K", "м": "M",
    "о": "O", "р": "P", "т": "T", "х": "X", "у": "Y",
})


def _norm_number(s: str) -> str:
    s = re.sub(r"\W", "", s.translate(_CYR_LAT)).upper()
    # Частые замены OCR в номерах: D/O и 0, I/L и 1.
    return s.replace("O", "0").replace("D", "0").replace("I", "1").replace("L", "1")


def is_official_kaspi(host: str | None) -> bool:
    if not host:
        return False
    h = host.lower().rstrip(".")
    return h == KASPI or h.endswith("." + KASPI)


def official_bank(host: str | None) -> str | None:
    """'kaspi' | 'halyk' | None: хост равен официальному домену банка или является его поддоменом."""
    if not host:
        return None
    h = host.lower().rstrip(".")
    for bank, domains in BANK_DOMAINS.items():
        if any(h == d or h.endswith("." + d) for d in domains):
            return bank
    return None


def is_official_bank(host: str | None) -> bool:
    return official_bank(host) is not None


def _clean_person(raw: str | None) -> str | None:
    if not raw:
        return None
    s = re.split(r"[\n\r]", raw, maxsplit=1)[0].strip()
    s = re.sub(r"\s+", " ", s).strip(" :-–")[:80]
    if not s:
        return None
    if COMMISSION_RE.search(s) or re.search(r"kaspi gold|тип перевода|квитанц|комисс", s, re.I):
        return None
    return s


def _kaspi_labeled(text: str) -> dict[str, str]:
    """Подписи строк чека: значение на той же строке или на следующей.

    pypdf иногда склеивает подпись и значение без пробела
    («Дата и время по Астане27.11.2026 20:57»).
    """
    out: dict[str, str] = {}
    canon = (
        ("квитанц", "receipt_number"),
        ("дата", "date_raw"),
        ("отправител", "sender"),
        ("жіберуші", "sender"),
        ("получател", "recipient"),
        ("алушы", "recipient"),
        ("комисс", "commission"),
        ("номер", "receipt_number"),
        ("плательщик", "sender"),
        ("төлеуші", "sender"),
        ("тип перевода", "transfer_type"),
        ("откуда", "source"),
    )
    lines = (text or "").splitlines()
    i = 0
    while i < len(lines):
        line = lines[i]
        m = KASPI_LABEL_RE.search(line)
        if not m:
            i += 1
            continue
        key_raw = m.group(1).lower()
        val = line[m.end():].strip()
        if not val and i + 1 < len(lines) and not KASPI_LABEL_RE.search(lines[i + 1]):
            val = lines[i + 1].strip()
            i += 1
        for needle, key in canon:
            if needle in key_raw:
                if val:
                    out[key] = val
                break
        i += 1
    return out


def _pick_amount(text: str) -> tuple[int | None, str | None]:
    found: list[int] = []
    for rx in AMOUNT_RE:
        for m in rx.finditer(text or ""):
            ctx = (text or "")[max(0, m.start() - 28):m.end() + 8]
            if COMMISSION_RE.search(ctx):
                continue
            amt = parse_amount(m.group(1))
            if amt is not None:
                found.append(amt)
    if not found:
        return None, None
    best = max(found)
    return best, format_amount(best)


def _unlabeled_recipient(text: str, skip: set[str]) -> str | None:
    lines = [ln.strip() for ln in (text or "").splitlines() if ln.strip()]
    success_i = next((i for i, ln in enumerate(lines) if SUCCESS_RE.search(ln)), None)
    if success_i is None:
        return None
    skip_l = {s.lower() for s in skip if s}
    for ln in lines[success_i + 1: success_i + 7]:
        if any(rx.search(ln) for rx in AMOUNT_RE):
            continue
        if KASPI_LABEL_RE.search(ln) or SUCCESS_RE.search(ln):
            continue
        if ln.lower() in skip_l:
            continue
        if PERSON_LINE_RE.match(ln) and re.search(r"[А-Яа-яЁёӘәІіҢңҒғҮүҰұҚқӨөҺһ]", ln):
            return ln
    return None


HALYK_RE = re.compile(
    r"(?i)halyk|\b[hн][aа]\W?[l1!|iіu][yуu][kк]|homebank|h[o0]me\s*bank|халык|халық|народный\s+банк|народного\s+банка"
)


def detect_bank(text: str, parsed: dict | None = None) -> str | None:
    """Банк по тексту чека: 'halyk' (Halyk / Homebank / Народный), 'kaspi' или None. QR-домен проверяется раньше."""
    if parsed and parsed.get("bank"):
        return parsed["bank"]
    t = text or ""
    h = bool(HALYK_RE.search(t))
    k = bool(re.search(r"(?i)\bk[aа][sсз][pр][iі1!l|]|\bк[аa][сcз][рp][iі1!l|]", t))
    if h and not k:
        return "halyk"
    if k and not h:
        return "kaspi"
    return None


def extract_fields(text: str) -> dict:
    t = text or ""
    labeled = _kaspi_labeled(t)
    amount, amount_raw = _pick_amount(t)
    dm = DATE_RE.search(t) or ISO_DATE_RE.search(t)
    date_s = time_s = None
    d = None
    if labeled.get("date_raw"):
        dm2 = DATE_RE.search(labeled["date_raw"]) or ISO_DATE_RE.search(labeled["date_raw"]) or dm
        if dm2:
            date_s, time_s = dm2.group(1), dm2.group(2) if dm2.lastindex and dm2.lastindex >= 2 else None
            d = parse_date(date_s)
    elif dm:
        date_s, time_s = dm.group(1), dm.group(2) if dm.lastindex and dm.lastindex >= 2 else None
        d = parse_date(date_s)
    rm = RECEIPT_RE.search(t)
    number = labeled.get("receipt_number") or (rm.group(1) if rm else None)
    if number:
        number = re.sub(r"\s+", "", number)
        number = re.split(r"[^A-ZА-ЯЁ0-9\-]", number, maxsplit=1)[0] or number
    rec = RECIPIENT_RE.search(t)
    sender = _clean_person(labeled.get("sender")) or _clean_person(SENDER_RE.search(t).group(1) if SENDER_RE.search(t) else None)
    recipient = _clean_person(labeled.get("recipient")) or _clean_person(rec.group(1) if rec else None)
    if not recipient:
        recipient = _unlabeled_recipient(t, {sender} if sender else set())
    status = SUCCESS_RE.search(t)
    return {
        "amount": amount,
        "amount_raw": amount_raw,
        "date": d.isoformat() if d else None,
        "date_raw": (" ".join(x for x in (date_s, time_s) if x) if date_s else None),
        "receipt_number": number,
        "recipient": recipient or None,
        "sender": sender or None,
        "success": bool(status),
    }


def parse_qr(payload: str | None) -> dict:
    raw = (payload or "").strip()
    out = {"raw": raw, "is_url": False, "host": None, "official": False, "lookalike": False, "bank": None,
           "amount": None, "date": None, "receipt_number": None, "url": None}
    if not raw:
        return out
    url = raw if re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", raw) else (
        "https://" + raw if re.match(r"^(www\.)?(?:kaspi\.kz|halykbank\.kz|homebank\.kz)\b", raw, re.I) else None
    )
    # Если это не явный URL — всё равно ищем сумму/дату/номер в тексте QR.
    blob = raw
    if url:
        try:
            sp = urlparse(url)
            host = (sp.hostname or "").lower().rstrip(".")
            out.update(is_url=True, host=host, url=url, official=is_official_bank(host), bank=official_bank(host))
            if host and not out["official"]:
                # подделка kaspi в чужом домене / опечатка — по тем же эвристикам, что и проверка ссылок
                score, reasons, _ = check_url_heuristics(url)
                keys = {r[0] if isinstance(r, tuple) else r for r in reasons}
                out["lookalike"] = "lookalike" in keys or "brand_in" in keys or "puny" in keys or "nonascii" in keys
            params: dict[str, list[str]] = {}
            for qs in (sp.query, sp.fragment):
                for k, vs in parse_qs(qs, keep_blank_values=False).items():
                    params.setdefault(k.lower(), []).extend(vs)
            blob = " ".join([raw] + [unquote(v) for vs in params.values() for v in vs] + [unquote(sp.path)])
            for k, vs in params.items():
                val = vs[0]
                if k in QR_AMOUNT_KEYS and out["amount"] is None:
                    out["amount"] = parse_amount(val)
                if k in QR_DATE_KEYS and out["date"] is None:
                    m = DATE_RE.search(val) or ISO_DATE_RE.search(val) or type("M", (), {"group": lambda s, i: val if i == 1 else None})()
                    # if parse_date works on raw val
                    d = parse_date(val) or (parse_date(m.group(1)) if hasattr(m, "group") and DATE_RE.search(val) or ISO_DATE_RE.search(val) else None)
                    if d:
                        out["date"] = d.isoformat()
                if k in QR_NUMBER_KEYS and out["receipt_number"] is None and len(re.sub(r"\W", "", val)) >= 4:
                    out["receipt_number"] = val.strip()
        except ValueError:
            out["is_url"] = False
    # запасной разбор из сырого текста QR
    if out["amount"] is None:
        for rx in AMOUNT_RE:
            m = rx.search(blob)
            if m:
                out["amount"] = parse_amount(m.group(1))
                if out["amount"] is not None:
                    break
        if out["amount"] is None:
            m = re.search(r"(?:amount|sum|summa)=(\d[\d.,]*)", blob, re.I)
            if m:
                out["amount"] = parse_amount(m.group(1))
    if out["date"] is None:
        m = DATE_RE.search(blob) or ISO_DATE_RE.search(blob)
        if m:
            d = parse_date(m.group(1))
            if d:
                out["date"] = d.isoformat()
    if out["receipt_number"] is None:
        m = RECEIPT_RE.search(blob)
        if m:
            out["receipt_number"] = m.group(1)
    return out


NOQR_FIELD_KEYS = ("merchant", "shop_name", "seller_bin", "buyer", "address", "time", "items", "items_total", "fiscal_sign", "payment_method", "transfer_type",
                   "commission", "datetime")
OLD_DAYS = 60
MAX_SANE_AMOUNT = 50_000_000 * 100  # тиын


def _merge_noqr_fields(fields: dict, p: dict, prefer_parsed: bool) -> dict:
    """Поля старого разбора + новый разбор (2.5.2). Голосованием OCR (prefer_parsed) доверяем больше."""
    out = dict(fields)
    from .receipt_parse import ANY_LABEL
    for k in ("recipient", "sender"):
        if out.get(k) and ANY_LABEL.match(out[k]):
            out[k] = None  # «Продавец», «Откуда» — это подписи, а не имена
    for k in ("amount", "date", "receipt_number", "recipient", "sender"):
        if p.get(k) is not None and (prefer_parsed or out.get(k) in (None, "")):
            out[k] = p[k]
    if p.get("amount") is not None and (prefer_parsed or not out.get("amount_raw")):
        out["amount_raw"] = p.get("amount_raw")
    if p.get("date_raw") and (prefer_parsed or not out.get("date_raw")):
        out["date_raw"] = p["date_raw"]
    if p.get("status_ok"):
        out["success"] = True
    for k in NOQR_FIELD_KEYS:
        if p.get(k) not in (None, "", []):
            out[k] = p[k]
    return out


def analyze_receipt(ocr_text: str, qr_payload: str | None, lang: str = "ru",
                    image_bytes: bytes | None = None, font_mismatch: bool | None = None,
                    parsed: dict | None = None) -> dict:
    """parsed — результат receipt_ocr (голосование по вариантам OCR) для картинки без QR."""
    fields = extract_fields(ocr_text or "")
    qr = parse_qr(qr_payload)
    no_qr = not qr["raw"]
    p = None
    if no_qr:
        from . import receipt_parse as rp
        p = parsed if parsed is not None else rp.parse_text(ocr_text or "")
        fields = _merge_noqr_fields(fields, p, prefer_parsed=bool(parsed and parsed.get("_voted")))
    findings: list[tuple[str, str, dict]] = []  # status, key, kwargs
    force_red = False
    official = bool(qr["official"])
    if font_mismatch is None:
        if image_bytes:
            try:
                font_mismatch = amount_font_mismatch(image_bytes)
            except Exception:
                font_mismatch = False
        else:
            hints = _image_hints.get()
            if hints is not None:
                font_mismatch = bool(hints.get("font_mismatch"))
                _image_hints.set(None)
            else:
                font_mismatch = False

    if not qr["raw"]:
        findings.append(("yellow", "no_qr", {}))
    elif qr["is_url"] and official:
        findings.append(("green", "qr_official", {}))
    elif qr["is_url"] and (qr["lookalike"] or (qr["host"] and any(b in qr["host"].replace("-", "").replace(".", "") for b in BANK_BRANDS))):
        findings.append(("red", "qr_lookalike", {}))
        force_red = True
    elif qr["is_url"]:
        findings.append(("red", "qr_other", {"h": qr["host"] or "?"}))
        force_red = True
    else:
        findings.append(("yellow", "qr_not_url", {}))

    bank = qr.get("bank") or detect_bank(ocr_text or "", p)
    fields["bank"] = bank
    fields["partial"] = bank == "halyk"
    if bank == "halyk":
        findings.append(("yellow", "halyk_partial", {}))

    if fields["amount"] is not None:
        findings.append(("green", "amount_ok", {"v": fields["amount_raw"]}))
    else:
        findings.append(("yellow", "amount_missing", {}))

    if p is not None and p.get("_voted"):
        # картинка без QR: дата — по голосованию вариантов OCR, расхождение — только устойчивое
        stamps = []
        if p.get("datetime"):
            try:
                stamps = [(datetime.fromisoformat(p["datetime"]), bool(p.get("time")), p.get("date_raw") or p["date"])]
            except ValueError:
                stamps = []
        disagree = p.get("_disagree")
    else:
        stamps = iter_receipt_datetimes(ocr_text or "")
        disagree = datetimes_disagree(stamps)
    future = [s for s in stamps if s[0].date() > date.today()]
    if future:
        findings.append(("red", "date_future", {"v": future[0][2]}))
        force_red = True
    elif fields["date_raw"] or fields["date"]:
        findings.append(("green", "date_ok", {"v": fields["date_raw"] or fields["date"]}))
    else:
        findings.append(("yellow", "date_missing", {}))
    if disagree:
        findings.append(("red", "dates_disagree", {"a": disagree[0], "b": disagree[1]}))
        force_red = True

    if fields["receipt_number"]:
        if is_atypical_receipt_number(fields["receipt_number"]):
            findings.append(("red", "number_suspicious", {"v": fields["receipt_number"]}))
            force_red = True
        else:
            findings.append(("green", "number_ok", {"v": fields["receipt_number"]}))
    else:
        findings.append(("yellow", "number_missing", {}))

    if fields["recipient"]:
        findings.append(("green", "recipient_ok", {"v": fields["recipient"]}))
    elif no_qr and fields.get("merchant"):
        pass  # оплата в магазине: вместо получателя — продавец (ниже)
    else:
        findings.append(("yellow", "recipient_missing", {}))

    if fields.get("sender"):
        findings.append(("green", "sender_ok", {"v": fields["sender"]}))

    if fields["success"]:
        findings.append(("green", "status_ok", {}))
    elif not (no_qr and p is not None and p.get("fiscal")):  # на бумажном фискальном чеке «Успешно» не пишут
        findings.append(("yellow", "status_missing", {}))

    if FAKE_RE.search(ocr_text or ""):
        findings.append(("red", "fake_words", {}))
        force_red = True

    if font_mismatch:
        findings.append(("red", "font_mismatch", {}))
        force_red = True

    mismatch = False
    if qr["amount"] is not None and fields["amount"] is not None:
        if abs(qr["amount"] - fields["amount"]) > 1:  # до 1 тиына — округление
            findings.append(("red", "amt_mismatch", {"q": format_amount(qr["amount"]), "t": fields["amount_raw"]}))
            mismatch = True
            force_red = True
        else:
            findings.append(("green", "amt_match", {"v": fields["amount_raw"]}))
    if qr["date"] and fields["date"]:
        if qr["date"] != fields["date"]:
            findings.append(("red", "date_mismatch", {"q": qr["date"], "t": fields["date"]}))
            mismatch = True
            force_red = True
        else:
            findings.append(("green", "date_match", {"v": fields["date"]}))
    if qr["receipt_number"] and fields["receipt_number"]:
        if _norm_number(qr["receipt_number"]) != _norm_number(fields["receipt_number"]) and \
           _norm_number(qr["receipt_number"]) not in _norm_number(fields["receipt_number"]) and \
           _norm_number(fields["receipt_number"]) not in _norm_number(qr["receipt_number"]):
            findings.append(("red", "num_mismatch", {"q": qr["receipt_number"], "t": fields["receipt_number"]}))
            mismatch = True
            force_red = True
        else:
            findings.append(("green", "num_match", {"v": fields["receipt_number"]}))

    if no_qr and p is not None:
        if fields.get("merchant"):
            findings.append(("green", "merchant_ok", {"v": fields["merchant"]}))
        items = p.get("items") or []
        if items and p.get("items_total"):
            findings.append(("green", "items_ok", {"n": len(items), "v": format_amount(p["items_total"])}))
            if fields.get("amount") is not None and abs(p["items_total"] - fields["amount"]) > 100 \
                    and p.get("amount_source") == "label":
                findings.append(("yellow", "items_mismatch", {"a": format_amount(p["items_total"]),
                                                               "b": format_amount(fields["amount"])}))
        if p.get("invalid_date"):
            findings.append(("red", "invalid_date", {"v": p["invalid_date"]}))
            force_red = True
        amt = fields.get("amount")
        if amt is not None and (amt <= 0 or amt > MAX_SANE_AMOUNT):
            findings.append(("yellow", "amount_unusual", {"v": fields.get("amount_raw") or format_amount(amt)}))
        if stamps and not future:
            age = (date.today() - stamps[0][0].date()).days
            if age > OLD_DAYS:
                findings.append(("yellow", "date_old", {"d": OLD_DAYS, "v": stamps[0][2]}))
        if p.get("status_failed"):
            findings.append(("yellow", "status_failed", {}))

    required_ok = all([
        fields["amount"] is not None,
        fields["date"],
        fields["receipt_number"],
        fields["recipient"],
        fields["success"],
    ])

    # Зелёный ТОЛЬКО при официальном домене и согласованных полях — это всё равно не подтверждение банка.
    clean_noqr = False
    if force_red or mismatch:
        level, risk = "red", 85 if mismatch or (qr["is_url"] and not official) else 80
        keys = {k for _, k, _ in findings}
        extra = 0
        if "font_mismatch" in keys:
            extra += 8
        if "dates_disagree" in keys:
            extra += 8
        if "number_suspicious" in keys:
            extra += 8
        if "fake_words" in keys:
            extra += 5
        if "date_future" in keys:
            extra += 5
        risk = min(100, risk + extra)
    elif no_qr:
        clean_noqr = False
        # без QR — никогда не зелёный: только «проверьте поступление в приложении банка»
        missing = sum(1 for k in ("amount", "date", "receipt_number") if not fields.get(k))
        if not (fields.get("recipient") or fields.get("merchant")):
            missing += 1
        level, risk = "yellow", min(60, 45 + 5 * missing)
        # 2.5.4: чистый чек без QR (все поля прочитаны, тревожных находок нет) — жёлтый, но спокойный: риск ~30
        if missing == 0 and all(st == "green" or k == "no_qr" for st, k, _ in findings):
            clean_noqr, risk = True, 30
    elif not official:
        level, risk = "yellow", 45
    elif not required_ok or bank == "halyk":  # Halyk: разбор частичный, зелёным не делаем
        level, risk = "yellow", 35
    else:
        level, risk = "green", 10

    reasons = [_t(k, lang, **kw) for _st, k, kw in findings]
    reasons.append(_t("disclaimer", lang))
    official_url = qr["url"] if official and qr["url"] else None
    return {
        "risk": risk,
        "level": level,
        "heuristic": True,
        "fields": fields,
        "qr": {k: v for k, v in qr.items() if k != "raw" or True},
        "official_url": official_url,
        "mismatch": mismatch,
        "findings": [
            {"status": st, "key": k, "text": _t(k, lang, **kw),
             "text_ru": _t(k, "ru", **kw), "text_kk": _t(k, "kk", **kw)}
            for st, k, kw in findings
        ],
        "reasons": reasons,
        "reasons_ru": [_t(k, "ru", **kw) for _, k, kw in findings] + [_t("disclaimer", "ru")],
        "reasons_kk": [_t(k, "kk", **kw) for _, k, kw in findings] + [_t("disclaimer", "kk")],
        "disclaimer": _t("disclaimer", lang),
        "no_qr": no_qr,
        "bank": bank,
        "partial": bank == "halyk",
        "clean_noqr": clean_noqr,
        "verdict_title": (_t("no_qr", lang).split(" — ")[0] if no_qr and level != "red" else None),
    }


def ocr_image(data: bytes) -> tuple[str, str | None]:
    """Tesseract rus+kaz. Возвращает (текст, ошибка или None)."""
    try:
        import pytesseract
        from PIL import Image
    except Exception as e:
        return "", f"OCR недоступен ({type(e).__name__})"
    try:
        img = Image.open(io.BytesIO(data))
        if img.mode not in ("RGB", "L"):
            img = img.convert("RGB")
        # Чеки часто бывают скриншотами — небольшой апскейл помогает tesseract
        if max(img.size) < 1000:
            img = img.resize((img.width * 2, img.height * 2))
        try:
            _image_hints.set({"font_mismatch": bool(amount_font_mismatch(img))})
        except Exception:
            _image_hints.set({"font_mismatch": False})
        text = pytesseract.image_to_string(img, lang="rus+kaz")
        return (text or "").strip(), None
    except pytesseract.TesseractNotFoundError:
        return "", "Tesseract не установлен"
    except Exception as e:
        return "", f"Не удалось прочитать изображение: {type(e).__name__}"


def decode_qr_image(data: bytes) -> str | None:
    try:
        from PIL import Image
        from pyzbar.pyzbar import decode
        img = Image.open(io.BytesIO(data))
        found = decode(img)
        if found:
            return found[0].data.decode("utf-8", "replace").strip()
    except Exception:
        return None
    return None


def noqr_ocr(data: bytes, ocr_text: str) -> tuple[str, dict | None, dict]:
    """2.5.2: картинка без QR — устойчивый OCR (повороты/шум) с голосованием. (текст, parsed, инфо)."""
    from . import receipt_ocr as ro
    from .receipt_parse import field_count, parse_text
    r = ro.ocr_receipt(data)
    if r.get("error") or not r.get("parsed"):
        return ocr_text, None, {"error": r.get("error")}
    base = parse_text(ocr_text or "")
    info = {"variant": r.get("variant"), "variants": r.get("variants"), "angle": round(float(r.get("angle") or 0), 1)}
    if field_count(base) > field_count(r["parsed"]):
        return ocr_text, None, info
    return r["text"], r["parsed"], info


def analyze_receipt_image(data: bytes, lang: str = "ru", qr_text: str = "") -> dict:
    """OCR + QR + эвристики по картинке. Для тестов и прямого вызова без FastAPI."""
    ocr_text, ocr_error = ocr_image(data)
    qr_from_img = decode_qr_image(data)
    payload = (qr_text or "").strip() or (qr_from_img or "")
    parsed, info = None, None
    if not payload:
        hints = _image_hints.get()
        ocr_text, parsed, info = noqr_ocr(data, ocr_text)
        _image_hints.set(hints)
    result = analyze_receipt(ocr_text, payload, lang, image_bytes=data, parsed=parsed)
    _image_hints.set(None)  # подсказки этой картинки не должны достаться следующему тексту
    if info is not None:
        result["ocr_info"] = info
    result["ocr_text"] = ocr_text
    result["ocr_error"] = ocr_error
    result["qr_from_image"] = qr_from_img
    return result


# ---------- PDF чеки (текст из файла, иначе растеризация + OCR) ----------

PDF_MAGIC = b"%PDF"
MAX_PDF_PAGES = 5            # страниц PDF читаем/растеризуем не больше
MAX_RASTER_SIDE = 2400       # px: длинная сторона растеризованной страницы (защита от огромных страниц)

# Защита от «бомб» в картинках: Pillow откажется открывать изображение больше ~40 Мпикс.
try:
    from PIL import Image as _PILImage
    _PILImage.MAX_IMAGE_PIXELS = 40_000_000
except Exception:  # pragma: no cover
    pass


def is_pdf(data: bytes | bytearray | None) -> bool:
    return bool(data) and bytes(data[:4]) == PDF_MAGIC


def extract_pdf_text(data: bytes) -> str:
    """Встроенный текст PDF (без OCR). Пустая строка, если текста нет или файл битый."""
    try:
        from pypdf import PdfReader
        reader = PdfReader(io.BytesIO(data), strict=False)
        parts: list[str] = []
        for i, page in enumerate(reader.pages):
            if i >= MAX_PDF_PAGES:
                break
            try:
                parts.append(page.extract_text() or "")
            except Exception:
                continue
        return "\n".join(parts).strip()
    except Exception:
        return ""


def rasterize_pdf(data: bytes, scale: float = 2.0) -> list[bytes]:
    """Страницы PDF в PNG. Пустой список, если растеризация недоступна."""
    try:
        import pypdfium2 as pdfium
    except Exception:
        return []
    out: list[bytes] = []
    try:
        doc = pdfium.PdfDocument(data)
        try:
            n = min(len(doc), MAX_PDF_PAGES)
            for i in range(n):
                page = doc[i]
                try:
                    w, h = page.get_size()  # в пунктах (1/72 дюйма)
                    sc = min(scale, MAX_RASTER_SIDE / max(w, h, 1.0))
                except Exception:
                    sc = scale
                pil = page.render(scale=sc).to_pil()
                buf = io.BytesIO()
                pil.convert("RGB").save(buf, format="PNG")
                out.append(buf.getvalue())
        finally:
            doc.close()
    except Exception:
        return []
    return out


def decode_qr_pdf(data: bytes) -> str | None:
    for img in rasterize_pdf(data):
        q = decode_qr_image(img)
        if q:
            return q
    return None


def _text_looks_useful(text: str) -> bool:
    if not text or len(text) < 12:
        return False
    fields = extract_fields(text)
    return bool(fields.get("amount") or fields.get("receipt_number") or fields.get("date") or fields.get("recipient"))


def load_pdf(data: bytes) -> tuple[str, str | None, str]:
    """Читает PDF: сначала встроенный текст, иначе OCR страниц.

    @return (текст, ошибка или None, источник: pdf-text / pdf-ocr)
    """
    text = extract_pdf_text(data)
    if _text_looks_useful(text):
        return text, None, "pdf-text"
    images = rasterize_pdf(data)
    if not images:
        if text:
            return text, None, "pdf-text"
        return "", "Не удалось прочитать PDF", "pdf"
    parts: list[str] = []
    err: str | None = None
    for img in images:
        t, e = ocr_image(img)
        if t:
            parts.append(t)
        if e:
            err = e
    joined = "\n".join(parts).strip()
    if joined:
        # если OCR дал текст, но встроенный тоже был — склеиваем, встроенный обычно точнее в начале
        if text and text not in joined:
            joined = text + "\n" + joined
        return joined, None, "pdf-ocr"
    if text:
        return text, err, "pdf-text"
    return "", err or "Не удалось прочитать PDF", "pdf-ocr"


def analyze_receipt_file(data: bytes, lang: str = "ru", qr_text: str = "") -> dict:
    """Проверка файла чека: PDF (текст, иначе картинка) или изображение."""
    if is_pdf(data):
        ocr_text, ocr_error, kind = load_pdf(data)
        qr_from_img = decode_qr_pdf(data)
        payload = (qr_text or "").strip() or (qr_from_img or "")
        result = analyze_receipt(ocr_text, payload, lang)
        result["ocr_text"] = ocr_text
        result["ocr_error"] = ocr_error
        result["qr_from_image"] = qr_from_img
        result["file_kind"] = kind
        return result
    result = analyze_receipt_image(data, lang, qr_text)
    result["file_kind"] = "image"
    return result
