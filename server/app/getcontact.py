"""Прокси Getcontact через шлюз JoJ API.

Маршрут: GET https://jojapi.net/gc200/gc (документация JoJ API Marketplace,
https://jojapi.com/hub/api/getcontact). Авторизация: заголовок X-JoJAPI-Key
(https://docs.jojapi.com/consumers/api-keys). Номер — E.164, параметр phone (как в OpenAPI JoJ).
Таймаут 3 с; при любой ошибке — «Getcontact: проверка недоступна».
Ключ: переменная JOJ_API_KEY (не обязателен: без ключа — публичные страницы, getcontact_web.py;
GETCONTACT_WEB=0 выключает и их, тогда сразу fallback no_key).
База: JOJ_BASE_URL, по умолчанию https://jojapi.net.
"""
from __future__ import annotations

import json
import os
import urllib.error
import urllib.parse
import urllib.request

from . import getcontact_web
from .number_risk import normalize

TIMEOUT_SEC = 3.0
JOJ_PATH = "/gc200/gc"
FALLBACK_RU = "Getcontact: проверка недоступна"
FALLBACK_KK = "Getcontact: тексеру қолжетімсіз"
HIGH_RISK_MARKERS = ("spam", "scam", "fraud", "мошен", "спам", "афер", "алаяқ", "алаяк")


def _base() -> str:
    return os.environ.get("JOJ_BASE_URL", "https://jojapi.net").rstrip("/")


def _key() -> str:
    return (os.environ.get("JOJ_API_KEY") or "").strip()


def configured() -> bool:
    return bool(_key())


def _fallback(reason: str) -> dict:
    return {
        "ok": False,
        "high_risk": False,
        "tags": [],
        "display_name": None,
        "message_ru": FALLBACK_RU,
        "message_kk": FALLBACK_KK,
        "reason": reason,
    }


def _high_risk(text: str, tags: list) -> bool:
    blob = " ".join([text, *tags]).lower()
    return any(m in blob for m in HIGH_RISK_MARKERS)


def _extract(payload) -> tuple[list[str], str | None]:
    tags: list[str] = []
    name = None
    if not isinstance(payload, dict):
        return tags, name

    def walk(obj):
        nonlocal name
        if isinstance(obj, dict):
            for k, v in obj.items():
                lk = str(k).lower()
                if lk in ("displayname", "display_name", "name") and isinstance(v, str) and v and name is None:
                    name = v
                if lk in ("tag", "label", "name") and isinstance(v, str) and "tag" in lk:
                    tags.append(v)
                if lk == "tag" and isinstance(v, str):
                    tags.append(v)
                if lk == "tags" and isinstance(v, list):
                    for item in v:
                        if isinstance(item, str):
                            tags.append(item)
                        elif isinstance(item, dict):
                            t = item.get("tag") or item.get("label") or item.get("name")
                            if t:
                                tags.append(str(t))
                else:
                    walk(v)
        elif isinstance(obj, list):
            for item in obj:
                walk(item)

    walk(payload)
    # unique, keep order
    seen = set()
    out = []
    for t in tags:
        t = t.strip()
        if t and t not in seen:
            seen.add(t)
            out.append(t)
    return out, name


def _fetch(url: str, headers: dict, timeout: float):
    """Отдельная функция, чтобы в тестах подменять только HTTP."""
    req = urllib.request.Request(url, headers=headers, method="GET")
    with urllib.request.urlopen(req, timeout=timeout) as resp:
        raw = resp.read()
        code = getattr(resp, "status", None) or resp.getcode()
    return code, raw


def lookup(phone: str, *, fetch=None, timeout: float = TIMEOUT_SEC) -> dict:
    do_fetch = fetch or _fetch
    norm = normalize(phone)
    if not norm:
        return _fallback("bad_phone")
    key = _key()
    if not key:
        # 2.5.9: без ключа JoJ — публичные страницы номеров getcontact.com (см. getcontact_web.py)
        if os.environ.get("GETCONTACT_WEB", "1") == "0":
            return _fallback("no_key")
        return getcontact_web.lookup(norm)
    url = _base() + JOJ_PATH + "?" + urllib.parse.urlencode({"phone": norm})
    headers = {"Accept": "application/json", "X-JoJAPI-Key": key}
    try:
        code, raw = do_fetch(url, headers, timeout)
    except TimeoutError:
        return _fallback("timeout")
    except urllib.error.URLError as e:
        reason = "timeout" if isinstance(getattr(e, "reason", None), TimeoutError) else "network"
        # socket.timeout is often the reason
        err = str(e).lower()
        if "timed out" in err or "timeout" in err:
            reason = "timeout"
        return _fallback(reason)
    except Exception:
        return _fallback("error")
    if code != 200:
        return _fallback(f"http:{code}")
    try:
        payload = json.loads(raw.decode("utf-8", errors="replace"))
    except Exception:
        return _fallback("notjson")
    if not isinstance(payload, dict):
        payload = {"data": payload}
    tags, name = _extract(payload)
    blob = " ".join(tags)
    if name:
        blob = f"{name} {blob}".strip()
    high = _high_risk(blob, tags)
    if tags:
        msg_ru = "Getcontact: " + ", ".join(tags[:8])
        msg_kk = "Getcontact: " + ", ".join(tags[:8])
    elif name:
        msg_ru = f"Getcontact: {name}"
        msg_kk = f"Getcontact: {name}"
    else:
        msg_ru = "Getcontact: меток нет"
        msg_kk = "Getcontact: белгі жоқ"
    return {
        "ok": True,
        "phone": norm,
        "high_risk": high,
        "tags": tags,
        "display_name": name,
        "message_ru": msg_ru,
        "message_kk": msg_kk,
        "reason": "ok",
    }
