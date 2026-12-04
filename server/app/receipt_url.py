"""Проверка ССЫЛКИ на чек Kaspi (из СМС, push, QR, вставленной вручную).

Безопасность:
- открываем ТОЛЬКО официальные хосты Kaspi (kaspi.kz и его поддомены), только https и порт 443;
- таймаут, лимит размера ответа, переходы (редиректы) только на те же официальные хосты, не больше 3;
- подделки (похожие на Kaspi домены) и чужие сайты НЕ открываем вообще — вердикт только по адресу.

Честность: формат страницы чека Kaspi заранее неизвестен. Если страница требует JavaScript, недоступна или
данных на ней нет — поля остаются пустыми (None), а ответ говорит почему. Ничего не выдумываем.
"""
from __future__ import annotations

import html as htmllib
import json
import re
import unicodedata
from typing import Callable
from urllib.parse import urljoin, urlsplit, urlunsplit

from . import receipt_checker as rc
from .url_checker import check_url_heuristics

OFFICIAL_ROOT = "kaspi.kz"
MAX_BYTES = 512 * 1024
TIMEOUT = 6.0
MAX_REDIRECTS = 3

URL_RE = re.compile(r"(?:https?://|www\.)[^\s<>\"'«»]+|\b[a-z0-9][a-z0-9.\-]*\.[a-z]{2,}(?:/[^\s<>\"'«»]*)?", re.I)
NUMBER_RE = re.compile(r"(?:номер\s+(?:операции|чека|квитанции|транзакции)|операци[яи]\s*№|чек\s*№|квитанция\s*№|"
                       r"операция\s+нөмірі|operation\s*(?:id|number)|transaction\s*id|№)\s*[:\-–№]?\s*([A-Za-z0-9][A-Za-z0-9\-]{5,})", re.I)
SENDER_RE = re.compile(r"(?:отправител[ьяе]|от кого|жіберуші|sender|payer|плательщик)\s*[:\-–]?\s*(.+)", re.I)

T = {
    "official": ("Домен настоящий: {h} (официальный сайт Kaspi)", "Домен нағыз: {h} (Kaspi ресми сайты)"),
    "lookalike": ("Поддельный адрес, похожий на Kaspi: {h}. Настоящий — kaspi.kz. Не вводите данные карты и коды!",
                  "Kaspi-ге ұқсас жалған мекенжай: {h}. Нағызы — kaspi.kz. Карта деректері мен кодтарды енгізбеңіз!"),
    "other": ("Ссылка ведёт не на Kaspi ({h}) — это не чек Kaspi", "Сілтеме Kaspi-ге емес ({h}) — бұл Kaspi чегі емес"),
    "short": ("Сокращённая ссылка — настоящий адрес скрыт, чек Kaspi так не присылают",
              "Қысқартылған сілтеме — нақты мекенжай жасырын, Kaspi чегі бұлай жіберілмейді"),
    "http": ("Ссылка без https — открыли защищённую версию", "Сілтеме https-сіз — қорғалған нұсқасы ашылды"),
    "no_link": ("В тексте не найдено ссылки", "Мәтінде сілтеме табылмады"),
    "fetched": ("Страница чека открыта на сервере Kaspi", "Чек беті Kaspi серверінде ашылды"),
    "parsed": ("С официальной страницы прочитано: {f}", "Ресми беттен оқылды: {f}"),
    "not_parsed": ("Данные чека со страницы прочитать не удалось ({why}). Откройте ссылку в приложении Kaspi и сверьте сумму",
                   "Чек деректерін беттен оқу мүмкін болмады ({why}). Сілтемені Kaspi қолданбасында ашып, соманы тексеріңіз"),
    "redirect_off": ("Ссылка перенаправляет на чужой сайт ({h}) — это подозрительно",
                     "Сілтеме бөгде сайтқа ({h}) бағыттайды — бұл күдікті"),
    "disclaimer": ("Проверка адреса и страницы — не подтверждение банка. Поступление денег смотрите в своём приложении Kaspi.",
                   "Мекенжай мен бетті тексеру — банк растауы емес. Ақша түсімін өз Kaspi қолданбаңыздан қараңыз."),
}
WHY = {
    "js": ("страница работает только в браузере с JavaScript", "бет тек JavaScript бар браузерде жұмыс істейді"),
    "timeout": ("сервер Kaspi не ответил вовремя", "Kaspi сервері уақытында жауап бермеді"),
    "unreachable": ("сайт Kaspi недоступен с сервера проверки", "тексеру серверінен Kaspi сайты қолжетімсіз"),
    "too_large": ("страница слишком большая", "бет тым үлкен"),
    "http": ("ответ сервера Kaspi: HTTP {c}", "Kaspi сервері жауабы: HTTP {c}"),
    "empty": ("на странице нет данных чека", "бетте чек деректері жоқ"),
    "redirects": ("слишком много перенаправлений", "тым көп қайта бағыттау"),
}
FIELD_NAMES = {"amount_raw": ("сумма", "сома"), "date_raw": ("дата", "күні"), "receipt_number": ("номер операции", "операция нөмірі"),
               "recipient": ("получатель", "алушы"), "sender": ("отправитель", "жіберуші")}


def _t(key, lang, **kw):
    ru, kk = T[key]
    return (kk if lang == "kk" else ru).format(**kw)


def _why(key, lang, **kw):
    ru, kk = WHY[key]
    return (kk if lang == "kk" else ru).format(**kw)


def extract_url(text: str) -> str | None:
    """Первая ссылка из текста СМС/уведомления. Предпочитаем ссылки, похожие на Kaspi."""
    found = [m.group(0).rstrip(".,;:!?)»") for m in URL_RE.finditer(text or "")]
    found = [u for u in found if "." in u and not re.fullmatch(r"[\d.]+", u)]
    if not found:
        return None
    # приоритет: похожие на Kaspi; среди них — с путём/схемой (сама ссылка на чек, а не подпись «Kaspi.kz:»)
    def rank(iu):
        i, x = iu
        xl = x.lower()
        return (0 if ("kasp" in xl or "xn--" in xl) else 1, 0 if ("://" in x or "/" in x) else 1, i)
    u = sorted(enumerate(found), key=rank)[0][1]
    if not re.match(r"^[a-z][a-z0-9+.-]*://", u, re.I):
        u = "https://" + u
    return u


def is_official(host: str | None) -> bool:
    h = (host or "").lower().rstrip(".")
    return h == OFFICIAL_ROOT or h.endswith("." + OFFICIAL_ROOT)


def _lev(a: str, b: str) -> int:
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


_HOMO = str.maketrans({"0": "o", "1": "i", "l": "i", "3": "e", "4": "a", "5": "s", "@": "a", "$": "s"})


def is_lookalike(host: str) -> bool:
    """Похожий на Kaspi, но не официальный домен: kaspi-kz.com, kaspl.kz, kaspi.kz.pay-secure.top, xn--..., кириллица."""
    h = (host or "").lower().rstrip(".")
    if not h or is_official(h):
        return False
    if h.startswith("xn--") or ".xn--" in h or any(ord(ch) > 127 for ch in h):
        return True
    flat = unicodedata.normalize("NFKC", h).translate(_HOMO)
    if "kaspi" in flat.replace("-", "").replace(".", "") or "kasp" in flat:
        return True
    for label in re.split(r"[.\-]", flat):
        if 4 <= len(label) <= 7 and _lev(label, "kaspi") <= 1:
            return True
    return False


def classify(url: str) -> dict:
    sp = urlsplit(url)
    host = (sp.hostname or "").lower().rstrip(".")
    try:
        port = sp.port
    except ValueError:
        port = -1
    info = {"url": url, "host": host, "scheme": sp.scheme.lower(), "verdict": "other", "short": False}
    if not host:
        info["verdict"] = "invalid"
    elif is_official(host) and port in (None, 443) and not sp.username:
        info["verdict"] = "official"
    elif is_lookalike(host) or (is_official(host) and (sp.username or port not in (None, 443))):
        info["verdict"] = "lookalike"
    else:
        _score, reasons, _ = check_url_heuristics(url)
        keys = {r[0] if isinstance(r, tuple) else r for r in reasons}
        if keys & {"lookalike", "brand_in"} and "kaspi" in str(reasons).lower():
            info["verdict"] = "lookalike"
        info["short"] = "short" in keys
    return info


# ---------- загрузка страницы ----------
class FetchResult:
    def __init__(self, status: str, code: int = 0, body: str = "", final_url: str = "", offsite_host: str = ""):
        self.status, self.code, self.body, self.final_url, self.offsite_host = status, code, body, final_url, offsite_host


def _http_get(url: str) -> tuple[int, dict, bytes]:
    """Один GET без автоматических редиректов, с лимитом размера. Подменяется в тестах."""
    import httpx
    with httpx.Client(timeout=TIMEOUT, follow_redirects=False, headers={
            "User-Agent": "Mozilla/5.0 (Linux; Android 14) ShieldKZ/2.3", "Accept": "text/html,application/json"}) as cl:
        with cl.stream("GET", url) as r:
            data = b""
            for chunk in r.iter_bytes():
                data += chunk
                if len(data) > MAX_BYTES:
                    raise OverflowError("too large")
            return r.status_code, {k.lower(): v for k, v in r.headers.items()}, data


http_get: Callable[[str], tuple[int, dict, bytes]] = _http_get


def fetch_official(url: str) -> FetchResult:
    cur = url
    for _ in range(MAX_REDIRECTS + 1):
        sp = urlsplit(cur)
        if sp.scheme != "https" or not is_official(sp.hostname) or sp.port not in (None, 443):
            return FetchResult("redirect_offsite", final_url=cur, offsite_host=(sp.hostname or "?"))
        try:
            code, headers, data = http_get(cur)
        except OverflowError:
            return FetchResult("too_large", final_url=cur)
        except Exception as e:  # noqa: BLE001 — любая сетевая ошибка = недоступно
            name = type(e).__name__.lower()
            return FetchResult("timeout" if "timeout" in name else "unreachable", final_url=cur)
        if code in (301, 302, 303, 307, 308) and headers.get("location"):
            cur = urljoin(cur, headers["location"])
            continue
        body = data.decode("utf-8", "replace")
        if code != 200:
            return FetchResult("http", code=code, body=body, final_url=cur)
        return FetchResult("ok", code=code, body=body, final_url=cur)
    return FetchResult("redirects", final_url=cur)


# ---------- разбор страницы ----------
def visible_text(html: str) -> str:
    h = re.sub(r"(?is)<(script|style|noscript|template)[^>]*>.*?</\1>", " ", html)
    metas = re.findall(r'(?is)<meta[^>]+(?:name|property)=["\'](?:description|og:description|og:title)["\'][^>]*content=["\']([^"\']*)', html)
    title = re.findall(r"(?is)<title[^>]*>(.*?)</title>", html)
    h = re.sub(r"(?s)<br\s*/?>|</(p|div|tr|li|h\d|td|span)>", "\n", h)
    h = re.sub(r"(?s)<[^>]+>", " ", h)
    text = htmllib.unescape("\n".join(title + metas) + "\n" + h)
    text = re.sub(r"[ \t\xa0]+", " ", text)
    return re.sub(r"\n\s*\n+", "\n", text).strip()


def _json_fields(html: str) -> dict:
    """Поля из встроенного JSON (например, __NEXT_DATA__/ld+json), если страница отдаёт их без JavaScript."""
    out = {}
    for blob in re.findall(r'(?is)<script[^>]*type=["\']application/(?:ld\+)?json["\'][^>]*>(.*?)</script>', html):
        try:
            data = json.loads(blob)
        except Exception:  # noqa: BLE001
            continue
        stack = [data]
        while stack:
            x = stack.pop()
            if isinstance(x, dict):
                for k, v in x.items():
                    kl = k.lower()
                    if isinstance(v, (dict, list)):
                        stack.append(v)
                    elif kl in ("amount", "sum", "totalamount", "price") and "amount" not in out:
                        out["amount"] = rc.parse_amount(str(v))
                    elif kl in ("date", "datetime", "operationdate", "paymentdate") and "date_raw" not in out:
                        out["date_raw"] = str(v)
                    elif kl in ("receiptnumber", "operationid", "transactionid", "number", "checknumber") and "receipt_number" not in out:
                        out["receipt_number"] = str(v)
                    elif kl in ("recipient", "receiver", "payee", "merchant") and "recipient" not in out:
                        out["recipient"] = str(v)[:80]
                    elif kl in ("sender", "payer") and "sender" not in out:
                        out["sender"] = str(v)[:80]
            elif isinstance(x, list):
                stack.extend(x)
    return out


def parse_page(html: str) -> tuple[dict, str | None]:
    """(поля, причина если не разобрали). Поля только те, что реально есть на странице."""
    text = visible_text(html)
    f = rc.extract_fields(text)
    sender = SENDER_RE.search(text)
    num = f["receipt_number"]
    if not num or not re.search(r"\d", num):   # «Чек Перевод…» — не номер; номер операции должен содержать цифры
        m = NUMBER_RE.search(text)
        num = m.group(1) if m and re.search(r"\d", m.group(1)) else None
    fields = {
        "amount": f["amount"], "amount_raw": _fmt(f["amount"]), "date": f["date"], "date_raw": f["date_raw"],
        "receipt_number": num, "recipient": f["recipient"],
        "sender": re.split(r"[\n\r]", sender.group(1), maxsplit=1)[0].strip()[:80] if sender else None,
        "success": f["success"],
    }
    for k, v in _json_fields(html).items():
        if fields.get(k) in (None, "") and v not in (None, ""):
            fields[k] = v
            if k == "amount" and v is not None:
                fields["amount_raw"] = _fmt(v)
    got = any(fields[k] for k in ("amount_raw", "date_raw", "receipt_number", "recipient", "sender"))
    if got:
        return fields, None
    js = len(text) < 200 or re.search(r"(?i)enable javascript|включите javascript|<noscript|id=[\"'](root|app|__next)[\"']", html)
    return fields, ("js" if js else "empty")


def _fmt(tiyn):
    """Сумма в тиынах → «15 000 ₸» (группы разрядов через пробел, как в приложении Kaspi)."""
    if tiyn is None:
        return None
    tenge, rest = divmod(int(tiyn), 100)
    t = f"{tenge:,}".replace(",", " ")
    return f"{t} ₸" if rest == 0 else f"{t},{rest:02d} ₸"


EMPTY_FIELDS = {"amount": None, "amount_raw": None, "date": None, "date_raw": None, "receipt_number": None,
                "recipient": None, "sender": None, "success": False}


def check_receipt_url(text_or_url: str, lang: str = "ru") -> dict:
    url = extract_url(text_or_url or "")
    findings: list[tuple[str, str]] = []  # (status, текст)
    out = {"url": url, "host": None, "verdict": "no_link", "fetch": {"status": "skipped"}, "fields": dict(EMPTY_FIELDS),
           "heuristic": True}
    if not url:
        findings.append(("yellow", _t("no_link", lang)))
        level, risk = "yellow", 40
    else:
        info = classify(url)
        out.update(host=info["host"], verdict=info["verdict"])
        if info["verdict"] == "official":
            findings.append(("green", _t("official", lang, h=info["host"])))
            target = url
            if info["scheme"] != "https":
                sp = urlsplit(url)
                target = urlunsplit(("https", sp.netloc, sp.path, sp.query, ""))
                findings.append(("yellow", _t("http", lang)))
            fr = fetch_official(target)
            out["fetch"] = {"status": fr.status, "code": fr.code or None, "final_url": fr.final_url}
            if fr.status == "redirect_offsite":
                findings.append(("red", _t("redirect_off", lang, h=fr.offsite_host)))
                level, risk = "red", 80
            elif fr.status == "ok":
                fields, why = parse_page(fr.body)
                out["fields"] = fields
                findings.append(("green", _t("fetched", lang)))
                if why is None:
                    names = [FIELD_NAMES[k][1 if lang == "kk" else 0] for k in FIELD_NAMES if fields.get(k)]
                    findings.append(("green", _t("parsed", lang, f=", ".join(names))))
                    level, risk = "green", 10
                else:
                    findings.append(("yellow", _t("not_parsed", lang, why=_why(why, lang))))
                    level, risk = "yellow", 30
            else:
                why = "http" if fr.status == "http" else fr.status
                findings.append(("yellow", _t("not_parsed", lang, why=_why(why if why in WHY else "unreachable", lang, c=fr.code))))
                level, risk = "yellow", 30
        elif info["verdict"] == "lookalike":
            findings.append(("red", _t("lookalike", lang, h=info["host"])))
            level, risk = "red", 92
        elif info["verdict"] == "invalid":
            findings.append(("yellow", _t("no_link", lang)))
            level, risk = "yellow", 40
        else:
            findings.append(("yellow", _t("other", lang, h=info["host"])))
            if info["short"]:
                findings.append(("yellow", _t("short", lang)))
            level, risk = "yellow", 55
    out.update(level=level, risk=risk,
               findings=[{"status": s, "text": t} for s, t in findings],
               reasons=[t for _, t in findings] + [_t("disclaimer", lang)],
               disclaimer=_t("disclaimer", lang),
               official_url=url if out["verdict"] == "official" else None)
    return out
