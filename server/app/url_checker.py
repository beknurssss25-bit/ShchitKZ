"""Проверка ссылок: эвристики фишинга + (опционально) VirusTotal / Google Safe Browsing.

Сервер НЕ открывает присланную ссылку — анализирует только её текст (безопасно).
"""
import base64
import ipaddress
import os
import re
import time
import threading
from urllib.parse import urlsplit

import httpx

from .text_analyzer import level_for

OFFICIAL = {
    "kaspi": ["kaspi.kz"],
    "halyk": ["halykbank.kz", "homebank.kz", "halyk.kz", "onlinebank.kz"],
    "homebank": ["homebank.kz"],
    "egov": ["egov.kz", "gov.kz", "elicense.kz"],
    "jusan": ["jusan.kz"],
    "bcc": ["bcc.kz"],
    "forte": ["forte.kz", "fortebank.com"],
    "freedom": ["bankffin.kz", "ffin.kz", "freedombank.kz"],
    "bereke": ["berekebank.kz"],
    "eubank": ["eubank.kz"],
    "kazpost": ["post.kz", "kazpost.kz"],
    "olx": ["olx.kz"],
    "kolesa": ["kolesa.kz"],
    "krisha": ["krisha.kz"],
    "beeline": ["beeline.kz"],
    "kcell": ["kcell.kz", "activ.kz"],
    "tele2": ["tele2.kz", "altel.kz"],
    "wildberries": ["wildberries.kz", "wildberries.ru", "wb.ru"],
}
ALL_OFFICIAL = {d for v in OFFICIAL.values() for d in v}

SHORTENERS = {"bit.ly", "tinyurl.com", "cutt.ly", "t.co", "goo.gl", "is.gd", "clck.ru", "vk.cc", "rb.gy",
              "shorturl.at", "ow.ly", "u.to", "tiny.cc", "s.id", "rebrand.ly", "bitly.com", "qps.ru"}
SUSPICIOUS_TLDS = {"xyz", "top", "click", "online", "site", "live", "icu", "buzz", "rest", "tk", "ml", "ga",
                   "cf", "gq", "work", "support", "monster", "cyou", "sbs", "cfd", "lol", "quest", "zip", "mov",
                   "bar", "fun", "space", "pw", "info", "store"}
BAIT_WORDS = ["login", "verify", "secure", "bonus", "prize", "gift", "update", "confirm", "account", "wallet",
              "vyplata", "viplata", "kompensac", "podarok", "akcia", "akciya", "pay", "oplata", "kassa"]
HOMOGLYPHS = str.maketrans({"0": "o", "1": "l", "3": "e", "4": "a", "5": "s", "@": "a", "$": "s"})

T = {
    "bad_url": ("Не похоже на ссылку", "Сілтемеге ұқсамайды"),
    "official": ("Официальный домен: {d}", "Ресми домен: {d}"),
    "http": ("Нет защищённого соединения (http без s)", "Қорғалған байланыс жоқ (https емес)"),
    "ip": ("Вместо имени сайта — IP-адрес", "Сайт атауының орнына IP-мекенжай"),
    "puny": ("Домен в punycode (xn--): буквы могут подменять латиницу", "Punycode домені (xn--): әріптер ауыстырылуы мүмкін"),
    "nonascii": ("В адресе есть нелатинские буквы-двойники", "Мекенжайда латын емес ұқсас әріптер бар"),
    "short": ("Сокращённая ссылка — настоящий адрес скрыт", "Қысқартылған сілтеме — нақты мекенжай жасырын"),
    "tld": ("Подозрительная доменная зона .{t}", "Күдікті домен аймағы .{t}"),
    "lookalike": ("Похоже на подделку сайта {b} (настоящий: {o})", "{b} сайтының жалғанына ұқсайды (нағыз: {o})"),
    "brand_in": ("Название «{b}» в чужом домене (настоящий: {o})", "«{b}» атауы бөгде доменде (нағыз: {o})"),
    "at": ("Символ @ в ссылке — может скрывать настоящий адрес", "Сілтемеде @ белгісі — нақты мекенжайды жасыруы мүмкін"),
    "subdomains": ("Слишком много поддоменов", "Тым көп субдомен"),
    "bait": ("Слова-приманки в адресе: {w}", "Мекенжайдағы алдау сөздері: {w}"),
    "long": ("Очень длинная ссылка", "Өте ұзын сілтеме"),
    "apk": ("Ссылка на установочный файл .apk — не устанавливайте!", ".apk орнату файлына сілтеме — орнатпаңыз!"),
    "vt": ("VirusTotal: {n} антивирусов считают сайт опасным", "VirusTotal: {n} антивирус сайтты қауіпті деп санайды"),
    "gsb": ("Google Safe Browsing: сайт в списке опасных", "Google Safe Browsing: сайт қауіпті тізімде"),
    "ok": ("Явных признаков фишинга не найдено. Всё равно не вводите коды и данные карты.",
           "Фишинг белгілері табылмады. Бәрібір кодтар мен карта деректерін енгізбеңіз."),
}


def _lev(a: str, b: str) -> int:
    prev = list(range(len(b) + 1))
    for i, ca in enumerate(a, 1):
        cur = [i]
        for j, cb in enumerate(b, 1):
            cur.append(min(prev[j] + 1, cur[j - 1] + 1, prev[j - 1] + (ca != cb)))
        prev = cur
    return prev[-1]


def _registered(host: str) -> str:
    parts = host.split(".")
    if len(parts) >= 3 and parts[-2] in {"com", "org", "gov", "edu", "co"} and len(parts[-1]) == 2:
        return ".".join(parts[-3:])
    return ".".join(parts[-2:])


def _is_official(host: str) -> str | None:
    for d in ALL_OFFICIAL:
        if host == d or host.endswith("." + d):
            return d
    return None


def check_url_heuristics(url: str) -> tuple[int, list[str], dict]:
    raw = (url or "").strip()
    if not re.match(r"^[a-zA-Z][a-zA-Z0-9+.-]*://", raw):
        raw = "http://" + raw if not raw.lower().startswith("http") else raw
    try:
        sp = urlsplit(raw)
        host = (sp.hostname or "").lower().rstrip(".")
    except ValueError:
        host = ""
    if not host or "." not in host and not host.replace(":", "").isalnum():
        return 50, ["bad_url"], {}
    reasons: list[tuple[str, dict]] = []
    score = 0
    info = {"host": host, "scheme": sp.scheme}

    official = _is_official(host)
    if official and "@" not in sp.netloc:
        if sp.scheme != "https":
            return 15, [("official", {"d": official}), ("http", {})], info
        return 0, [("official", {"d": official})], info

    if sp.scheme == "http":
        score += 15; reasons.append(("http", {}))
    try:
        ipaddress.ip_address(host)
        score += 35; reasons.append(("ip", {}))
        is_ip = True
    except ValueError:
        is_ip = False
    if "xn--" in host:
        score += 45; reasons.append(("puny", {}))
    elif any(ord(c) > 127 for c in host):
        score += 35; reasons.append(("nonascii", {}))
    if host in SHORTENERS or _registered(host) in SHORTENERS:
        score += 30; reasons.append(("short", {}))
    tld = host.rsplit(".", 1)[-1]
    if tld in SUSPICIOUS_TLDS:
        score += 20; reasons.append(("tld", {"t": tld}))
    if "@" in sp.netloc:
        score += 30; reasons.append(("at", {}))
    if not is_ip and host.count(".") >= 4:
        score += 10; reasons.append(("subdomains", {}))

    # Подделка бренда: опечатка (kaspl.kz, ka5pi.kz) или бренд в чужом домене (kaspi-bonus.com)
    if not is_ip:
        reg = _registered(host)
        label = reg.split(".")[0]
        glyph = label.translate(HOMOGLYPHS).replace("rn", "m").replace("vv", "w")
        whole = host.translate(HOMOGLYPHS).replace("-", "").replace(".", "")
        for brand, domains in OFFICIAL.items():
            o = domains[0]
            real_label = o.split(".")[0]
            if label == real_label:
                score += 45; reasons.append(("lookalike", {"b": brand, "o": o})); break
            if glyph == real_label or (len(real_label) >= 4 and 0 < _lev(label, real_label) <= (1 if len(real_label) <= 5 else 2)):
                score += 65; reasons.append(("lookalike", {"b": brand, "o": o})); break
            if len(brand) >= 4 and brand in whole:
                score += 45; reasons.append(("brand_in", {"b": brand, "o": o})); break

    low = raw.lower()
    bait = [w for w in BAIT_WORDS if w in low]
    if bait:
        score += min(20, 8 * len(bait)); reasons.append(("bait", {"w": ", ".join(bait[:4])}))
    if len(raw) > 120:
        score += 5; reasons.append(("long", {}))
    if sp.path.lower().endswith(".apk"):
        score += 40; reasons.append(("apk", {}))
    return min(100, score), reasons, info


VT_TIMEOUT = 3.0
VT_CACHE_TTL = 15 * 60
VT_CACHE_TTL_EMPTY = 60
def _vt_key_files() -> tuple[str, ...]:
    return (
        os.environ.get("VT_API_KEY_FILE") or "",
        "/home/box/.secrets/vt_api_key",
        "/home/user/.secrets/vt_api_key",
    )
_vt_cache: dict[str, tuple[float, int | None]] = {}
_vt_lock = threading.Lock()


def vt_api_key() -> str | None:
    """Ключ VirusTotal: сначала VT_API_KEY, иначе файл (по умолчанию /home/box/.secrets/vt_api_key)."""
    key = (os.environ.get("VT_API_KEY") or "").strip()
    if key:
        return key
    for path in _vt_key_files():
        if not path:
            continue
        try:
            if os.path.isfile(path):
                k = open(path, encoding="utf-8").read().strip()
                if k:
                    return k
        except Exception:
            continue
    return None


def load_vt_key_into_env() -> None:
    """На старте сервера: если в окружении ключа нет, подхватить его из файла."""
    if (os.environ.get("VT_API_KEY") or "").strip():
        return
    k = vt_api_key()
    if k:
        os.environ["VT_API_KEY"] = k


def vt_configured() -> bool:
    return bool(vt_api_key())


def _cache_get(url: str) -> tuple[bool, int | None]:
    now = time.time()
    with _vt_lock:
        hit = _vt_cache.get(url)
        if not hit:
            return False, None
        ts, val = hit
        ttl = VT_CACHE_TTL if val is not None else VT_CACHE_TTL_EMPTY
        if now - ts < ttl:
            return True, val
    return False, None


def _cache_put(url: str, val: int | None) -> None:
    with _vt_lock:
        _vt_cache[url] = (time.time(), val)


async def check_virustotal(url: str) -> int | None:
    key = vt_api_key()
    if not key:
        return None
    ok, cached = _cache_get(url)
    if ok:
        return cached
    url_id = base64.urlsafe_b64encode(url.encode()).decode().strip("=")
    result: int | None = None
    try:
        async with httpx.AsyncClient(timeout=VT_TIMEOUT) as c:
            r = await c.get(f"https://www.virustotal.com/api/v3/urls/{url_id}", headers={"x-apikey": key})
            if r.status_code == 404:
                try:
                    await c.post("https://www.virustotal.com/api/v3/urls", headers={"x-apikey": key}, data={"url": url})
                except Exception:
                    pass
                result = None
            elif r.status_code == 200:
                stats = r.json()["data"]["attributes"]["last_analysis_stats"]
                result = int(stats.get("malicious", 0)) + int(stats.get("suspicious", 0))
    except Exception:
        result = None
    _cache_put(url, result)
    return result



async def check_safe_browsing(url: str) -> bool | None:
    key = os.environ.get("GSB_API_KEY")
    if not key:
        return None
    body = {"client": {"clientId": "shield-kz", "clientVersion": "1.0"},
            "threatInfo": {"threatTypes": ["MALWARE", "SOCIAL_ENGINEERING", "UNWANTED_SOFTWARE"],
                           "platformTypes": ["ANY_PLATFORM"], "threatEntryTypes": ["URL"],
                           "threatEntries": [{"url": url}]}}
    try:
        async with httpx.AsyncClient(timeout=VT_TIMEOUT) as c:
            r = await c.post(f"https://safebrowsing.googleapis.com/v4/threatMatches:find?key={key}", json=body)
            return bool(r.json().get("matches"))
    except Exception:
        return None


def _render(reasons, lang):
    out_ru, out_kk = [], []
    for item in reasons:
        k, params = item if isinstance(item, tuple) else (item, {})
        ru, kk = T[k]
        out_ru.append(ru.format(**params)); out_kk.append(kk.format(**params))
    return out_ru, out_kk


async def check_url(url: str, lang: str = "ru") -> dict:
    score, reasons, info = check_url_heuristics(url)
    vt = await check_virustotal(url)
    if vt:
        score = max(score, 70 if vt < 3 else 95); reasons.append(("vt", {"n": vt}))
    gsb = await check_safe_browsing(url)
    if gsb:
        score = max(score, 95); reasons.append(("gsb", {}))
    if score < 30 and not any((r[0] if isinstance(r, tuple) else r) == "official" for r in reasons):
        reasons.append(("ok", {}))
    ru, kk = _render(reasons, lang)
    return {"url": url, "risk": score, "level": level_for(score), **info,
            "virustotal_hits": vt, "safe_browsing_match": gsb,
            "reasons": kk if lang == "kk" else ru, "reasons_ru": ru, "reasons_kk": kk}
