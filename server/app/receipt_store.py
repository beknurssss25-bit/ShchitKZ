"""2.5.2: серверная база проверенных чеков — повтор номера квитанции и правка картинки.

Храним только хэши (номер квитанции и получатель — SHA-256 с солью), сумму, дату и dHash картинки.
- тот же номер, но другая сумма или дата → красный: так выглядит отредактированная копия настоящего чека;
- тот же номер и те же данные → «этот чек уже проверяли N раз» (один чек показывают нескольким продавцам);
- почти та же картинка (dHash), но другая сумма → красный.
Красные (поддельные) результаты в базу не пишем, чтобы подделка не «застолбила» номер.
"""
from __future__ import annotations

import hashlib
import io
import os
import re
import sqlite3
import threading
import time

from .db import DB_PATH

_lock = threading.Lock()
_conn: sqlite3.Connection | None = None
_SALT = os.environ.get("RECEIPT_SALT", "shield-kz-receipts")

T = {
    "dup_conflict": ("Квитанция № {n} уже проверялась с другими данными ({what}) — похоже на отредактированную копию чека",
                     "№ {n} түбіртек бұрын басқа деректермен тексерілген ({what}) — чектің өңделген көшірмесіне ұқсайды"),
    "dup_seen": ("Этот чек уже проверяли {c} раз(а) — один и тот же чек могут показывать разным продавцам",
                 "Бұл чек бұрын {c} рет тексерілген — бір чекті әртүрлі сатушыларға көрсетуі мүмкін"),
    "dup_name": ("Квитанция № {n} уже проверялась, но часть данных (имя или сумма) распознана иначе — сверьте их в приложении Kaspi",
                 "№ {n} түбіртек бұрын тексерілген, бірақ кейбір деректер (аты не сомасы) басқаша танылды — Kaspi қолданбасынан тексеріңіз"),
    "img_edited": ("Та же картинка чека уже проверялась с другой суммой — сумму, вероятно, исправили",
                   "Дәл осы чек суреті басқа сомамен тексерілген — сома өзгертілген болуы мүмкін"),
    "w_amount": ("сумма", "сома"),
    "w_date": ("дата", "күні"),
    "w_recipient": ("получатель", "алушы"),
}


def _ocr_like(a: int, b: int) -> bool:
    """Суммы отличаются как типичная ошибка OCR: лишняя/потерянная цифра в конце («500» vs «5007» — ₸ прочитан как 7)."""
    sa, sb = str(a // 100), str(b // 100)
    if len(sa) > len(sb):
        sa, sb = sb, sa
    return len(sb) - len(sa) == 1 and sb.startswith(sa)


def _t(key, lang, **kw):
    ru, kk = T[key]
    return (kk if lang == "kk" else ru).format(**kw)


def _db() -> sqlite3.Connection:
    global _conn
    if _conn is None:
        path = os.environ.get("SHIELD_DB", DB_PATH)
        os.makedirs(os.path.dirname(os.path.abspath(path)), exist_ok=True)
        _conn = sqlite3.connect(path, check_same_thread=False)
        _conn.execute("""CREATE TABLE IF NOT EXISTS receipts(
            num_hash TEXT PRIMARY KEY, amount INTEGER, rdate TEXT, rec_hash TEXT,
            count INTEGER DEFAULT 1, first_ts REAL, last_ts REAL)""")
        _conn.execute("""CREATE TABLE IF NOT EXISTS receipt_clients(
            num_hash TEXT, client_hash TEXT, first_ts REAL, PRIMARY KEY(num_hash, client_hash))""")
        _conn.execute("""CREATE TABLE IF NOT EXISTS receipt_images(
            dhash TEXT PRIMARY KEY, amount INTEGER, num_hash TEXT, ts REAL)""")
        _conn.commit()
    return _conn


def _h(s: str | None) -> str | None:
    if not s:
        return None
    return hashlib.sha256((_SALT + s).encode()).hexdigest()[:32]


def norm_number(s: str | None) -> str | None:
    if not s:
        return None
    from .receipt_checker import _norm_number
    n = _norm_number(s)
    return n if len(n) >= 6 and len(set(n)) > 1 else None


def norm_person(s: str | None) -> str | None:
    if not s:
        return None
    return re.sub(r"[^a-zа-яёәіңғүұқөһ]", "", s.lower())[:12] or None


def dhash(data: bytes | None) -> str | None:
    if not data:
        return None
    try:
        from PIL import Image
        img = Image.open(io.BytesIO(data)).convert("L").resize((17, 16))
        px = list(img.get_flattened_data()) if hasattr(img, 'get_flattened_data') else list(img.getdata())
        bits = 0
        for y in range(16):
            for x in range(16):
                bits = (bits << 1) | (1 if px[y * 17 + x] > px[y * 17 + x + 1] else 0)
        return f"{bits:064x}"
    except Exception:
        return None


def _ham(a: str, b: str) -> int:
    return bin(int(a, 16) ^ int(b, 16)).count("1")


def check_and_record(result: dict, image_bytes: bytes | None = None, lang: str = "ru", record: bool = True,
                     client_id: str | None = None) -> dict:
    """Дополняет результат проверки чека сведениями из базы. Меняет level только на красный при конфликте.

    2.5.4: «уже проверяли N раз» считает только ДРУГИЕ устройства/установки (client_id). Повторная проверка
    владельцем своего чека предупреждения не даёт и риск не повышает. Без client_id — прежнее поведение (по счётчику)."""
    try:
        f = result.get("fields") or {}
        num = norm_number(f.get("receipt_number"))
        amount = f.get("amount")
        rdate = f.get("date")
        rec = norm_person(f.get("recipient") or f.get("merchant"))
        dh = dhash(image_bytes)
        now = time.time()
        new: list[tuple[str, str, dict]] = []
        conflict = False
        with _lock:
            c = _db()
            if num:
                row = c.execute("SELECT amount, rdate, rec_hash, count FROM receipts WHERE num_hash=?", (_h(num),)).fetchone()
                if row:
                    what = []
                    if row[0] is not None and amount is not None and abs(row[0] - amount) > 1:
                        what.append("w_ocr" if (result.get("no_qr") and _ocr_like(row[0], amount)) else "w_amount")
                    if row[1] and rdate and row[1] != rdate:
                        what.append("w_date")
                    if row[2] and rec and _h(rec) != row[2]:
                        what.append("w_recipient")
                    if what and all(w in ("w_recipient", "w_ocr") for w in what):
                        # только имя отличается: OCR имён шумный (фото того же чека) — не красный, а «сверьте»
                        new.append(("yellow", "dup_name", {"n": f.get("receipt_number")}))
                    elif what:
                        conflict = True
                        new.append(("red", "dup_conflict", {"n": f.get("receipt_number"), "what_keys": what}))
                    else:
                        if client_id:
                            others = c.execute("SELECT COUNT(*) FROM receipt_clients WHERE num_hash=? AND client_hash!=?",
                                               (_h(num), _h("c:" + client_id))).fetchone()[0]
                        else:
                            others = row[3]
                        if others > 0:
                            new.append(("yellow" if result.get("level") != "green" else "info", "dup_seen", {"c": others}))
            if dh and amount is not None:
                for d2, a2 in c.execute("SELECT dhash, amount FROM receipt_images").fetchall():
                    if a2 is not None and abs(a2 - amount) > 1 and _ham(dh, d2) <= 3:
                        conflict = True
                        new.append(("red", "img_edited", {}))
                        break
            if record and not conflict and result.get("level") != "red":
                if num:
                    new_client = True
                    if client_id:
                        cur = c.execute("INSERT OR IGNORE INTO receipt_clients(num_hash, client_hash, first_ts) VALUES(?,?,?)",
                                        (_h(num), _h("c:" + client_id), now))
                        new_client = cur.rowcount > 0
                    c.execute("""INSERT INTO receipts(num_hash, amount, rdate, rec_hash, count, first_ts, last_ts)
                                 VALUES(?,?,?,?,1,?,?) ON CONFLICT(num_hash) DO UPDATE SET count=count+?, last_ts=?""",
                              (_h(num), amount, rdate, _h(rec), now, now, 1 if new_client else 0, now))
                if dh and amount is not None:
                    c.execute("INSERT OR REPLACE INTO receipt_images(dhash, amount, num_hash, ts) VALUES(?,?,?,?)",
                              (dh, amount, _h(num), now))
                c.commit()
        for st, key, kw in new:
            if key == "dup_conflict":
                kw_ru = {"n": kw["n"], "what": ", ".join(T[w][0] for w in kw["what_keys"])}
                kw_kk = {"n": kw["n"], "what": ", ".join(T[w][1] for w in kw["what_keys"])}
            else:
                kw_ru = kw_kk = kw
            item = {"status": st, "key": key, "text": _t(key, "kk", **kw_kk) if lang == "kk" else _t(key, "ru", **kw_ru),
                    "text_ru": _t(key, "ru", **kw_ru), "text_kk": _t(key, "kk", **kw_kk)}
            result.setdefault("findings", []).append(item)
            # причины: перед оговоркой (она последняя)
            for rk, txt in (("reasons_ru", item["text_ru"]), ("reasons_kk", item["text_kk"]),
                            ("reasons", item["text"])):
                lst = result.get(rk)
                if isinstance(lst, list):
                    lst.insert(max(0, len(lst) - 1), txt)
        if conflict:
            result["level"] = "red"
            result["risk"] = max(int(result.get("risk") or 0), 90)
        result["receipt_db"] = {"checked": True, "conflict": conflict,
                                "seen_before": any(k == "dup_seen" for _, k, _ in new)}
    except Exception as e:  # база не должна ломать проверку чека
        result["receipt_db"] = {"checked": False, "error": type(e).__name__}
    return result
