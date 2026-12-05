"""Getcontact через публичные страницы номеров (без входа, без ключа, без токенов).

URL: https://getcontact.com/number-lookup/en/p/{E.164 без +}. robots.txt разрешает User-agent * на /number-lookup/.
Страница есть только у номеров, которые Getcontact сам опубликовал; для остальных — 404 => «нет данных» (решает база жалоб).
Разбор: у страницы нет JSON с данными номера (JSON-LD только Organization/Breadcrumb/FAQ), поэтому разбираем видимый текст:
  метка риска + описание, COMMUNITY FEEDBACK, GETCONTACT STATUS, «N USER REPORTS», «N TOTAL CALLS», REGION, RISK SCORE (NN%).
Лимиты: не чаще 1 запроса в 5 с на весь сервер (если ждать дольше 2,5 с — сразу fallback), таймаут 2,5 с,
кэш 24 ч (найдено / not_found), ошибки 10 мин, 403/429/страница-проверка => бэкофф 30 мин.
Капчу и проверку на бота НЕ обходим: увидели — отступаем.
"""
from __future__ import annotations

import html as _html
import json
import os
import re
import threading
import time
import urllib.error
import urllib.request

BASE = "https://getcontact.com/number-lookup/en/p/"
UA = ("Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) "
      "Chrome/124.0.0.0 Safari/537.36")
TIMEOUT_SEC = 2.5
MIN_INTERVAL = 5.0          # между исходящими запросами
MAX_WAIT = 2.5              # дольше ждать очередь не будем — сразу fallback
TTL_OK = 24 * 3600
TTL_ERR = 10 * 60
BACKOFF_SEC = 30 * 60
HIGH_SCORE = 70

FALLBACK_RU = "Getcontact: проверка недоступна"
FALLBACK_KK = "Getcontact: тексеру қолжетімсіз"
_BLOCK_MARKERS = ("captcha", "cf-challenge", "just a moment", "attention required", "access denied", "verify you are human")

_lock = threading.Lock()
_cache: dict[str, dict] = {}     # digits -> {"exp": ts, "res": dict}
_cache_loaded = False
_next_slot = 0.0
_blocked_until = 0.0


def _cache_path() -> str:
    return os.environ.get("GETCONTACT_WEB_CACHE", "/tmp/shieldkz_getcontact_web_cache.json")


def reset_state() -> None:
    """Для тестов: чистит память (файл кэша не трогает)."""
    global _cache_loaded, _next_slot, _blocked_until
    with _lock:
        _cache.clear()
        _cache_loaded = False
        _next_slot = 0.0
        _blocked_until = 0.0


def _load_cache() -> None:
    global _cache_loaded
    if _cache_loaded:
        return
    _cache_loaded = True
    try:
        with open(_cache_path(), "r", encoding="utf-8") as f:
            data = json.load(f)
        now = time.time()
        for k, v in data.items():
            if isinstance(v, dict) and v.get("exp", 0) > now and isinstance(v.get("res"), dict):
                _cache.setdefault(k, v)
    except Exception:
        pass


def _save_cache() -> None:
    try:
        path = _cache_path()
        tmp = path + ".tmp"
        now = time.time()
        with open(tmp, "w", encoding="utf-8") as f:
            json.dump({k: v for k, v in _cache.items() if v["exp"] > now}, f, ensure_ascii=False)
        os.replace(tmp, path)
    except Exception:
        pass


def _fallback(reason: str, phone: str | None = None) -> dict:
    r = {"ok": False, "high_risk": False, "tags": [], "display_name": None,
         "message_ru": FALLBACK_RU, "message_kk": FALLBACK_KK, "reason": reason, "source": "getcontact_web"}
    if phone:
        r["phone"] = phone
    return r


def _fetch(url: str, headers: dict, timeout: float):
    """Подменяется в тестах. Возвращает (код, тело); HTTP-ошибки — не исключение."""
    req = urllib.request.Request(url, headers=headers, method="GET")
    try:
        with urllib.request.urlopen(req, timeout=timeout) as resp:
            return (getattr(resp, "status", None) or resp.getcode()), resp.read(1_500_000)
    except urllib.error.HTTPError as e:
        try:
            body = e.read(20000)
        except Exception:
            body = b""
        return e.code, body


def _tokens(page: str) -> list[str]:
    t = re.sub(r"(?is)<(script|style|svg|noscript)\b.*?</\1>", " ", page)
    t = re.sub(r"(?s)<!--.*?-->", " ", t)
    parts = re.split(r"<[^>]+>", t)
    out = []
    for p in parts:
        p = re.sub(r"\s+", " ", _html.unescape(p)).strip()
        if p:
            out.append(p)
    return out


def _after(toks: list[str], label: str) -> str | None:
    for i, t in enumerate(toks):
        if t.upper() == label and i + 1 < len(toks):
            return toks[i + 1]
    return None


def _before_int(toks: list[str], label: str) -> int | None:
    for i, t in enumerate(toks):
        if t.upper() == label and i > 0 and re.fullmatch(r"[\d\s,.]+", toks[i - 1]):
            try:
                return int(re.sub(r"\D", "", toks[i - 1]))
            except ValueError:
                return None
    return None


def parse_page(page: str) -> dict | None:
    """Поля со страницы номера или None, если это не страница номера."""
    toks = _tokens(page)
    up = [t.upper() for t in toks]
    if "RISK SCORE" not in up and "GETCONTACT STATUS" not in up and "COMMUNITY FEEDBACK" not in up:
        return None
    label = desc = date = None
    for i, t in enumerate(toks):
        if t.lower().startswith("page date"):
            date = t.split(":", 1)[-1].strip() or (toks[i + 1] if i + 1 < len(toks) else None)
            if i >= 2:
                label, desc = toks[i - 2], toks[i - 1]
            elif i == 1:
                label = toks[0]
            break
    feedback = _after(toks, "COMMUNITY FEEDBACK")
    status = _after(toks, "GETCONTACT STATUS")
    region = None
    for i, t in enumerate(toks):
        if t.upper() == "REGION" and i > 0:
            region = toks[i - 1]
            break
    score = score_label = None
    for i, t in enumerate(toks):
        if t.upper() == "RISK SCORE":
            for j in range(i + 1, min(i + 6, len(toks))):
                m = re.fullmatch(r"(\d{1,3})\s*%", toks[j])
                if m:
                    score = int(m.group(1))
                    break
                if score_label is None and re.search(r"risk", toks[j], re.I):
                    score_label = toks[j]
            break
    return {"label": label, "description": desc, "page_date": date, "feedback": feedback, "status": status,
            "reports": _before_int(toks, "USER REPORTS"), "total_calls": _before_int(toks, "TOTAL CALLS"),
            "region": region, "risk_score": score, "risk_score_label": score_label}


def _build(phone: str, f: dict) -> dict:
    label = (f.get("label") or "").strip()
    status = (f.get("status") or "").strip()
    feedback = (f.get("feedback") or "").strip()
    score = f.get("risk_score")
    tags: list[str] = []
    for t in (label, status, feedback):
        if t and t not in tags:
            tags.append(t)
    high = ("high-risk" in label.lower() or "high risk" in label.lower() or status.lower() == "blocked"
            or (isinstance(score, int) and score >= HIGH_SCORE))
    parts = list(tags)
    if f.get("reports"):
        parts.append(f"жалоб: {f['reports']}")
    if isinstance(score, int):
        parts.append(f"риск {score}%")
    msg = "Getcontact: " + (", ".join(parts) if parts else "меток нет")
    return {"ok": True, "phone": phone, "high_risk": bool(high), "tags": tags, "display_name": None,
            "message_ru": msg, "message_kk": msg, "reason": "ok", "source": "getcontact_web",
            "reports": f.get("reports"), "total_calls": f.get("total_calls"), "risk_score": score,
            "status": status or None, "feedback": feedback or None, "region": f.get("region"),
            "page_date": f.get("page_date")}


def _store(digits: str, res: dict, ttl: float) -> None:
    _cache[digits] = {"exp": time.time() + ttl, "res": res}
    _save_cache()


def lookup(phone: str, *, fetch=None, timeout: float = TIMEOUT_SEC, sleep=time.sleep) -> dict:
    """phone — E.164 с плюсом (после normalize). Никогда не бросает исключений."""
    global _next_slot, _blocked_until
    do_fetch = fetch or _fetch
    digits = re.sub(r"\D", "", phone or "")
    if not (7 <= len(digits) <= 15):
        return _fallback("bad_phone")
    plus = "+" + digits
    with _lock:
        _load_cache()
        hit = _cache.get(digits)
        if hit and hit["exp"] > time.time():
            return dict(hit["res"])
        now = time.time()
        if now < _blocked_until:
            return _fallback("backoff", plus)
        slot = max(now, _next_slot)
        wait = slot - now
        if wait > MAX_WAIT:
            return _fallback("rate_limited", plus)
        _next_slot = slot + MIN_INTERVAL
    if wait > 0:
        sleep(wait)
    url = BASE + digits
    headers = {"User-Agent": UA, "Accept": "text/html,application/xhtml+xml;q=0.9,*/*;q=0.8",
               "Accept-Language": "en-US,en;q=0.9"}
    try:
        code, raw = do_fetch(url, headers, timeout)
    except Exception as e:
        reason = "timeout" if ("timed out" in str(e).lower() or isinstance(e, TimeoutError)) else "network"
        with _lock:
            _store(digits, _fallback(reason, plus), TTL_ERR)
        return _fallback(reason, plus)
    if code in (403, 429, 503):
        with _lock:
            _blocked_until = time.time() + BACKOFF_SEC
        return _fallback(f"blocked:{code}", plus)
    if code == 404:
        res = _fallback("not_found", plus)
        with _lock:
            _store(digits, res, TTL_OK)
        return res
    page = raw.decode("utf-8", errors="replace") if isinstance(raw, (bytes, bytearray)) else str(raw)
    if code != 200:
        res = _fallback(f"http:{code}", plus)
        with _lock:
            _store(digits, res, TTL_ERR)
        return res
    fields = parse_page(page)
    if fields is None:
        low = page.lower()
        if any(m in low for m in _BLOCK_MARKERS):
            with _lock:
                _blocked_until = time.time() + BACKOFF_SEC
            return _fallback("challenge", plus)
        res = _fallback("parse_error", plus)
        with _lock:
            _store(digits, res, TTL_ERR)
        return res
    res = _build(plus, fields)
    with _lock:
        _store(digits, res, TTL_OK)
    return dict(res)
