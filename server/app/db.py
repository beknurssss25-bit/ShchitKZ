"""SQLite-база спам-номеров, собираемая из жалоб пользователей."""
import hashlib
import os
import sqlite3
import threading
import time

from .phone import normalize_phone

DB_PATH = os.environ.get("SHIELD_DB", os.path.join(os.path.dirname(__file__), "..", "data", "shield.db"))
SPAM_THRESHOLD = int(os.environ.get("SPAM_THRESHOLD", "3"))
# Сколько разных жалобщиков с одного IP учитываются для номера (защита от накрутки с одного адреса).
# 2 при пороге 3 — до «спама» нужно минимум 2 разных IP. Несколько телефонов в одной Wi-Fi дают
# до 2 голосов, так что демо по-прежнему работает.
MAX_PER_IP = int(os.environ.get("REPORTS_MAX_PER_IP", "2"))

# Только заведомо несуществующие демо-номера (код оператора 000 в Казахстане не выдаётся).
DEMO_SPAM = ["+70000000001", "+70000000002", "+70000000003"]
DEMO_SUSPECT = ["+70000000010"]  # 1 жалоба — «подозрительный»

_lock = threading.Lock()
_conn: sqlite3.Connection | None = None


def get_conn() -> sqlite3.Connection:
    global _conn
    if _conn is None:
        os.makedirs(os.path.dirname(os.path.abspath(DB_PATH)), exist_ok=True)
        _conn = sqlite3.connect(DB_PATH, check_same_thread=False)
        _conn.row_factory = sqlite3.Row
        _conn.execute(
            """CREATE TABLE IF NOT EXISTS reports(
                id INTEGER PRIMARY KEY AUTOINCREMENT,
                phone TEXT NOT NULL,
                reporter_hash TEXT NOT NULL,
                category TEXT,
                comment TEXT,
                created_at REAL NOT NULL,
                UNIQUE(phone, reporter_hash))"""
        )
        cols = {r[1] for r in _conn.execute("PRAGMA table_info(reports)").fetchall()}
        if "ip_hash" not in cols:
            # старые жалобы (до 2.4.5): каждая считается со «своего» IP
            _conn.execute("ALTER TABLE reports ADD COLUMN ip_hash TEXT")
            _conn.execute("UPDATE reports SET ip_hash = reporter_hash WHERE ip_hash IS NULL")
        _conn.execute("CREATE INDEX IF NOT EXISTS idx_phone ON reports(phone)")
        _conn.commit()
        if os.environ.get("SEED_DEMO", "1") == "1":
            seed_demo()
    return _conn


def _hash(reporter_id: str) -> str:
    return hashlib.sha256(("shield-kz:" + reporter_id).encode()).hexdigest()


def reporter_identity(client_ip: str, device_id: str) -> tuple[str, str]:
    """Личность жалобщика выводится на сервере: хэш(IP клиента + id устройства) и хэш(IP).

    reporter_id от телефона сам по себе больше ничего не решает: три «разных» id с одного IP
    дают максимум MAX_PER_IP голосов.
    """
    ip = (client_ip or "unknown").strip()
    return _hash(f"ip:{ip}|dev:{(device_id or 'anon')[:100]}"), _hash(f"ip:{ip}")


def add_report(phone: str, reporter_id: str, category: str = "", comment: str = "", ip_hash: str | None = None) -> bool:
    """Возвращает True, если жалоба новая (один репортёр = одна жалоба на номер).

    reporter_id здесь — уже серверная личность (см. reporter_identity); ip_hash — хэш IP клиента.
    """
    norm = normalize_phone(phone)
    if not norm:
        raise ValueError("bad phone")
    rh = _hash(reporter_id or "anon")
    conn = get_conn()
    with _lock:
        cur = conn.execute(
            "INSERT OR IGNORE INTO reports(phone, reporter_hash, category, comment, created_at, ip_hash) VALUES(?,?,?,?,?,?)",
            (norm, rh, category[:50], comment[:500], time.time(), ip_hash or rh),
        )
        conn.commit()
        return cur.rowcount == 1


def count_reports(phone: str) -> int:
    norm = normalize_phone(phone)
    if not norm:
        return 0
    # Взвешенный счёт: с каждого IP — не больше MAX_PER_IP разных жалобщиков.
    row = get_conn().execute(
        """SELECT COALESCE(SUM(MIN(n, ?)), 0) AS c FROM (
               SELECT COUNT(DISTINCT reporter_hash) AS n FROM reports WHERE phone=? GROUP BY COALESCE(ip_hash, reporter_hash))""",
        (MAX_PER_IP, norm),
    ).fetchone()
    return int(row["c"])


def first_report_ts(phone: str) -> float | None:
    """Время ПЕРВОЙ жалобы на номер в нашей базе (reports.created_at, секунды Unix) или None, если жалоб нет."""
    norm = normalize_phone(phone)
    if not norm:
        return None
    row = get_conn().execute("SELECT MIN(created_at) AS t FROM reports WHERE phone=?", (norm,)).fetchone()
    return float(row["t"]) if row and row["t"] is not None else None


def categories(phone: str) -> list[str]:
    norm = normalize_phone(phone)
    rows = get_conn().execute(
        "SELECT category, COUNT(*) c FROM reports WHERE phone=? AND category!='' GROUP BY category ORDER BY c DESC", (norm,)
    ).fetchall()
    return [r["category"] for r in rows]


def seed_demo():
    conn = _conn
    for p in DEMO_SPAM:
        for i in range(SPAM_THRESHOLD + 2):
            conn.execute(
                "INSERT OR IGNORE INTO reports(phone, reporter_hash, category, comment, created_at, ip_hash) VALUES(?,?,?,?,?,?)",
                (p, _hash(f"demo-{i}"), "bank_security", "демо-данные", time.time(), _hash(f"demo-ip-{i}")),
            )
    for p in DEMO_SUSPECT:
        conn.execute(
            "INSERT OR IGNORE INTO reports(phone, reporter_hash, category, comment, created_at, ip_hash) VALUES(?,?,?,?,?,?)",
            (p, _hash("demo-0"), "other", "демо-данные", time.time(), _hash("demo-ip-0")),
        )
    conn.commit()
