"""«Одноразовый номер»: диапазоны (с источниками), формат без региона, свежая первая жалоба."""
import json
import os
import time

from fastapi.testclient import TestClient

from app import db
from app import disposable as dsp
from app.main import app

DAY = 86400.0


def _c():
    return TestClient(app, client=("127.0.0.1", 50000))


# ---------- файл данных ----------
def test_data_file_every_group_has_source_and_valid_ranges():
    data = json.load(open(dsp.DATA_PATH, encoding="utf-8"))
    assert data["groups"] and data["format_signals"]
    for g in data["groups"]:
        src = g["source"]
        assert src["title"] and src["url"].startswith("https://"), g["id"]
        assert g["label_ru"] and g["label_kk"] and 0 < g["weight"] <= 100
        prev = None
        for a, b in sorted(g["ranges"]):
            assert a.isdigit() and b.isdigit() and len(a) == len(b) and a <= b, (g["id"], a, b)
            if prev is not None:
                assert a > prev, f"перекрытие диапазонов в {g['id']}: {a}"
            prev = b
    for f in data["format_signals"]:
        assert f["source"]["url"].startswith("https://") and f["prefixes"]


def test_ranges_do_not_overlap_between_groups():
    data = json.load(open(dsp.DATA_PATH, encoding="utf-8"))
    allr = sorted((a, b, g["id"]) for g in data["groups"] for a, b in g["ranges"])
    for (a1, b1, g1), (a2, b2, g2) in zip(allr, allr[1:]):
        if len(a1) == len(a2):
            assert a2 > b1, (g1, g2)


def test_ru_ranges_are_only_documented_operators_and_registry_sample():
    data = json.load(open(dsp.DATA_PATH, encoding="utf-8"))
    ids = {g["id"] for g in data["groups"]}
    assert {"ru-mtt-def", "ru-internod-def", "kz-751-voip"} <= ids
    # крупные мобильные операторы и MVNO в список не входят
    for forbidden in ("mts", "megafon", "beeline", "tele2", "yota", "t2"):
        assert not any(forbidden in i for i in ids)
    # выборка из реестра DEF-9xx (АО «МТТ»): +7 901 116-00-00…+7 901 116-99-99, Москва
    assert dsp.assess("+79011160000")["signals"][0]["id"] == "ru-mtt-def"
    assert dsp.assess("+79011169999")["signals"][0]["id"] == "ru-mtt-def"
    assert not dsp.assess("+79011170000")["signals"]      # сразу за диапазоном
    assert not dsp.assess("+79011159999")["signals"]      # сразу перед диапазоном


# ---------- 1) диапазоны ----------
def test_kz_751_voip_is_disposable_alone():
    r = dsp.assess("+77511234567")
    assert r["is_disposable"] and r["confidence"] == 60
    assert r["reasons"] and "751" in r["reasons"][0] and r["reasons_kk"]


def test_voip_ranges_cis():
    assert dsp.assess("+995706123456")["is_disposable"]    # Грузия 706/707 VoIP
    assert dsp.assess("+995707999999")["is_disposable"]
    assert not dsp.assess("+995708000000")["is_disposable"]  # 708 — M2M, не VoIP
    assert dsp.assess("+99855123456")["is_disposable"]     # Узбекистан 55 SIP
    assert not dsp.assess("+99890123456")["signals"]       # 90 — Beeline UZ, обычный мобильный


def test_ru_virtual_operator_range_is_not_enough_alone_but_with_recent_report():
    now = 1_000_000_000.0
    alone = dsp.assess("+79011160001", now=now)
    assert not alone["is_disposable"] and alone["confidence"] == 45
    both = dsp.assess("+79011160001", first_report_ts=now - 2 * DAY, now=now)
    assert both["is_disposable"] and both["confidence"] == 70 and len(both["reasons"]) == 2
    internod = dsp.assess("+79010770000")   # реестр: ООО «Интернод»
    assert internod["signals"][0]["id"] == "ru-internod-def"


def test_normal_mobile_numbers_are_clean():
    for p in ("+77011234567", "+77771234567", "+77051112233", "+79031234567", "+79161234567"):
        r = dsp.assess(p)
        assert not r["is_disposable"] and r["confidence"] == 0 and r["reasons"] == [], p


# ---------- 2) формат без региона ----------
def test_format_without_region_signal():
    r = dsp.assess("+77501234567")                 # КЗ 750 — dial-up, не мобильный, без региона
    assert r["confidence"] == 30 and not r["is_disposable"] and r["signals"][0]["type"] == "format"
    assert dsp.assess("+88212345678")["signals"][0]["id"] == "intl-non-geographic"   # +882
    assert dsp.assess("+870123456789")["confidence"] == 30
    assert dsp.assess("+78001234567")["confidence"] == 0   # российский 8-800 — не международный префикс 800


def test_format_plus_recent_report_becomes_disposable():
    now = time.time()
    r = dsp.assess("+77501234567", first_report_ts=now - DAY, now=now)
    assert r["is_disposable"] and r["confidence"] == 55


# ---------- 3) свежая первая жалоба ----------
def test_recent_report_window_boundaries():
    now = 2_000_000_000.0
    p = "+77011234567"
    assert dsp.assess(p, first_report_ts=now - 13.9 * DAY, now=now)["confidence"] == 25
    assert dsp.assess(p, first_report_ts=now - 14.1 * DAY, now=now)["confidence"] == 0
    assert dsp.assess(p, first_report_ts=now, now=now)["reasons"][0].endswith("(сегодня)")
    assert dsp.assess(p, first_report_ts=None, now=now)["confidence"] == 0
    assert dsp.assess(p, first_report_ts=now - 3 * DAY, now=now, recent_days=2)["confidence"] == 0
    # одной свежей жалобы мало: порог 50
    assert not dsp.assess(p, first_report_ts=now - DAY, now=now)["is_disposable"]


def test_recent_and_range_stack_and_cap():
    now = 2_000_000_000.0
    r = dsp.assess("+77511234567", first_report_ts=now - DAY, now=now)
    assert r["confidence"] == 85 and r["is_disposable"] and len(r["signals"]) == 2


def test_db_first_report_ts_uses_reports_table():
    phone = "+7 000 777 31 01"
    assert db.first_report_ts(phone) is None
    t0 = time.time()
    db.add_report(phone, "dev-a", ip_hash="ip-a")
    t1 = db.first_report_ts(phone)
    assert t0 - 1 <= t1 <= time.time() + 1
    time.sleep(0.02)
    db.add_report(phone, "dev-b", ip_hash="ip-b")
    assert db.first_report_ts(phone) == t1        # именно ПЕРВАЯ жалоба


def test_old_report_does_not_count_recent():
    phone = "+7 000 777 31 02"
    db.get_conn().execute(
        "INSERT INTO reports(phone, reporter_hash, category, comment, created_at, ip_hash) VALUES(?,?,?,?,?,?)",
        (db.normalize_phone(phone), "old-r", "", "", time.time() - 40 * DAY, "old-ip"))
    db.get_conn().commit()
    r = _c().get("/check-number", params={"phone": phone}).json()
    assert r["reports"] == 1 and r["disposable"]["confidence"] == 0


# ---------- API ----------
def test_check_number_backward_compatible_and_has_disposable():
    r = _c().get("/check-number", params={"phone": "+7 701 123 45 67"}).json()
    for k in ("phone", "reports", "threshold", "is_spam", "level", "categories", "message_ru", "message_kk", "risk"):
        assert k in r
    assert r["disposable"]["is_disposable"] is False and r["disposable"]["confidence"] == 0
    assert set(r["disposable"]) >= {"is_disposable", "confidence", "reasons", "reasons_kk"}


def test_check_number_scores_unchanged_by_disposable():
    a = _c().get("/check-number", params={"phone": "+77511234567"}).json()
    from app import number_risk as nr
    assert a["disposable"]["is_disposable"]
    assert a["risk"] == nr.assess("+77511234567", reports=0, report_threshold=3)   # оценка риска как до 2.4.7


def test_check_number_end_to_end_new_report_makes_750_disposable():
    c = _c()
    phone = "+7 750 123 45 67"
    assert not c.get("/check-number", params={"phone": phone}).json()["disposable"]["is_disposable"]
    c.post("/report", json={"phone": phone, "reporter_id": "e2e-1"}, headers={"CF-Connecting-IP": "198.51.100.77"})
    d = c.get("/check-number", params={"phone": phone}).json()["disposable"]
    assert d["is_disposable"] and d["confidence"] == 55 and any("жалоб" in x for x in d["reasons"])


def test_check_disposable_endpoint():
    c = _c()
    r = c.get("/check-disposable", params={"phone": "8 751 000 00 01"})
    assert r.status_code == 200
    j = r.json()
    assert j["phone"] == "+77510000001" and j["is_disposable"] and j["reasons"]
    assert c.get("/check-disposable", params={"phone": "abc"}).status_code == 400


def test_missing_data_file_does_not_break(monkeypatch, tmp_path):
    monkeypatch.setattr(dsp, "DATA_PATH", str(tmp_path / "none.json"))
    dsp.reload()
    try:
        assert dsp.assess("+77511234567")["confidence"] == 0
    finally:
        monkeypatch.undo()
        dsp.reload()
    assert dsp.assess("+77511234567")["is_disposable"]
