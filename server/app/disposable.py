"""Проверка «одноразового / виртуального» номера по косвенным признакам (сервер, только чтение).

Три сигнала (веса в virtual_ranges.json и ниже; сумма ограничена 100):
  1) диапазон: номер входит в документированный диапазон VoIP / оператора виртуальных номеров
     (data/virtual_ranges.json, у каждого диапазона есть source: ITU, реестр Минцифры РФ, сайт оператора);
  2) формат: код не привязан к региону и не мобильный (КЗ +7 750, международные негеографические +800/+87x/+88x/+979);
  3) свежая жалоба: ПЕРВАЯ жалоба на номер в нашей базе (reports.created_at) появилась не раньше N дней назад.

is_disposable = сумма >= DISPOSABLE_THRESHOLD (50). Одной свежей жалобы (25) для этого мало; один VoIP-диапазон
по ITU (60) — достаточно; диапазон оператора виртуальных номеров РФ (45) нужен вместе со вторым признаком.
Это оценка по косвенным признакам, а не подтверждённый факт; оценку риска (number_risk.py) не меняет.
"""
from __future__ import annotations

import bisect
import json
import os
import re
import time

DATA_PATH = os.environ.get("VIRTUAL_RANGES", os.path.join(os.path.dirname(__file__), "data", "virtual_ranges.json"))
RECENT_DAYS = int(os.environ.get("DISPOSABLE_RECENT_DAYS", "14"))
RECENT_WEIGHT = 25
THRESHOLD = int(os.environ.get("DISPOSABLE_THRESHOLD", "50"))

_loaded = False
_starts: list[int] = []
_index: list[tuple[int, int, int, dict]] = []   # (from, to, digits_len, group), по from
_formats: list[dict] = []
_meta: dict = {}


def _load() -> None:
    global _loaded, _starts, _index, _formats, _meta
    if _loaded:
        return
    try:
        with open(DATA_PATH, encoding="utf-8") as f:
            data = json.load(f)
    except Exception:  # нет файла/битый файл: проверка просто ничего не находит, сервер не падает
        data = {"groups": [], "format_signals": []}
    rows = []
    for g in data.get("groups", []):
        for a, b in g.get("ranges", []):
            if len(a) == len(b) and a.isdigit() and b.isdigit() and a <= b:
                rows.append((int(a), int(b), len(a), g))
    rows.sort(key=lambda r: (r[2], r[0]))
    _index = rows
    _starts = [(r[2], r[0]) for r in rows]  # type: ignore[assignment]
    _formats = list(data.get("format_signals", []))
    _meta = {"version": data.get("version"), "generated": data.get("generated")}
    _loaded = True


def reload() -> None:
    global _loaded
    _loaded = False
    _load()


def _digits(phone: str) -> str:
    return re.sub(r"\D", "", phone or "")


def _find_range(d: str) -> dict | None:
    i = bisect.bisect_right(_starts, (len(d), int(d))) - 1  # type: ignore[arg-type]
    if i >= 0:
        a, b, n, g = _index[i]
        if n == len(d) and a <= int(d) <= b:
            return g
    return None


def _format_signal(d: str) -> dict | None:
    for s in _formats:
        if any(d.startswith(p) for p in s.get("prefixes", [])):
            return s
    return None


def assess(phone: str, first_report_ts: float | None = None, now: float | None = None,
           recent_days: int | None = None) -> dict:
    """phone — любой формат (уже нормализованный +7…); first_report_ts — created_at самой ранней жалобы или None."""
    _load()
    now = time.time() if now is None else now
    days = RECENT_DAYS if recent_days is None else recent_days
    d = _digits(phone)
    reasons_ru: list[str] = []
    reasons_kk: list[str] = []
    signals: list[dict] = []
    score = 0

    if d:
        g = _find_range(d)
        if g:
            score += int(g["weight"])
            reasons_ru.append(g["label_ru"]); reasons_kk.append(g.get("label_kk", g["label_ru"]))
            signals.append({"id": g["id"], "type": "range", "weight": int(g["weight"]), "source": g["source"].get("url")})
        f = _format_signal(d)
        if f:
            score += int(f["weight"])
            reasons_ru.append(f["label_ru"]); reasons_kk.append(f.get("label_kk", f["label_ru"]))
            signals.append({"id": f["id"], "type": "format", "weight": int(f["weight"]), "source": f["source"].get("url")})

    if first_report_ts is not None and days > 0:
        age_days = (now - first_report_ts) / 86400.0
        if age_days <= days:
            n = max(0, int(age_days))
            when_ru = "сегодня" if n == 0 else f"{n} дн. назад"
            when_kk = "бүгін" if n == 0 else f"{n} күн бұрын"
            score += RECENT_WEIGHT
            reasons_ru.append(f"Первая жалоба на номер появилась недавно ({when_ru})")
            reasons_kk.append(f"Нөмірге алғашқы шағым жақында түсті ({when_kk})")
            signals.append({"id": "recent-report", "type": "recent_report", "weight": RECENT_WEIGHT, "days_ago": round(age_days, 1)})

    score = max(0, min(100, score))
    return {
        "is_disposable": score >= THRESHOLD,
        "confidence": score,
        "reasons": reasons_ru,
        "reasons_kk": reasons_kk,
        "signals": signals,
        "threshold": THRESHOLD,
        "recent_days": days,
        "estimate": True,
    }
