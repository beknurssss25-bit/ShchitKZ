"""Getcontact по публичным страницам номеров: разбор, кэш, лимиты, бэкофф. Без живого HTTP."""
import json
import os

import pytest
from fastapi.testclient import TestClient

from app import getcontact as gc
from app import getcontact_web as gw
from app.main import app

client = TestClient(app)


def page(label="High-Risk Number", desc="Many users have reported this number as spam or fraud.", feedback="Negative",
         status="Blocked", reports=1, calls=1, score=19):
    return f"""<html><head><script type="application/ld+json">{{"@type":"Organization"}}</script></head><body>
<h1>+1 210 755 6643</h1><p>{label}</p><p>{desc}</p><p>Page date: 30.11.2026</p>
<p>COMMUNITY FEEDBACK</p><p>{feedback}</p><p>GETCONTACT STATUS</p><p>{status}</p>
<div><p>{reports}</p><p>USER REPORTS</p></div><div><p>{calls}</p><p>TOTAL CALLS</p></div>
<div><p>United States</p><p>REGION</p></div>
<p>RISK SCORE</p><p class="x">Low Risk</p><p class="sr-only">{score}%</p>
<p>+1 334-438-6247</p><p>0 reports</p></body></html>""".encode()


@pytest.fixture(autouse=True)
def no_key(monkeypatch):
    monkeypatch.delenv("JOJ_API_KEY", raising=False)
    monkeypatch.delenv("GETCONTACT_WEB", raising=False)


def fetcher(code=200, body=b"", calls=None):
    def f(url, headers, timeout):
        if calls is not None:
            calls.append((url, headers, timeout))
        return code, body
    return f


def test_parse_fields_and_shape(monkeypatch):
    calls = []
    monkeypatch.setattr(gw, "_fetch", fetcher(200, page(), calls))
    r = gc.lookup("+1 210 755 6643")
    assert calls[0][0] == "https://getcontact.com/number-lookup/en/p/12107556643"
    assert "Mozilla/5.0" in calls[0][1]["User-Agent"] and calls[0][2] == 2.5
    assert r["ok"] is True and r["source"] == "getcontact_web" and r["reason"] == "ok"
    assert r["phone"] == "+12107556643"
    assert r["high_risk"] is True
    assert r["tags"] == ["High-Risk Number", "Blocked", "Negative"]
    assert (r["reports"], r["total_calls"], r["risk_score"], r["status"]) == (1, 1, 19, "Blocked")
    assert r["region"] == "United States" and r["page_date"] == "30.11.2026"
    assert r["display_name"] is None and r["message_ru"].startswith("Getcontact:")


def test_not_high_risk_when_clean(monkeypatch):
    monkeypatch.setattr(gw, "_fetch", fetcher(200, page("Low-Risk Number", "Looks fine.", "Neutral", "Not blocked", 0, 3, 5)))
    r = gc.lookup("+12107556643")
    assert r["ok"] is True and r["high_risk"] is False and r["risk_score"] == 5


def test_high_risk_by_score_and_by_status(monkeypatch):
    monkeypatch.setattr(gw, "_fetch", fetcher(200, page("Unknown", "x", "Neutral", "Active", 2, 9, 70)))
    assert gc.lookup("+12107556643")["high_risk"] is True
    gw.reset_state()
    monkeypatch.setattr(gw, "_fetch", fetcher(200, page("Unknown", "x", "Neutral", "Blocked", 2, 9, 10)))
    assert gc.lookup("+12107556643")["high_risk"] is True


def test_404_not_found_cached_24h(monkeypatch):
    calls = []
    monkeypatch.setattr(gw, "_fetch", fetcher(404, b"nope", calls))
    r = gc.lookup("+77015551234")
    assert r["ok"] is False and r["reason"] == "not_found" and r["message_ru"] == "Getcontact: проверка недоступна"
    assert gc.lookup("+77015551234")["reason"] == "not_found"
    assert len(calls) == 1
    assert 23.9 * 3600 < gw._cache["77015551234"]["exp"] - __import__("time").time() <= 24 * 3600


def test_cache_hit_no_second_request_and_file_persist(monkeypatch):
    calls = []
    monkeypatch.setattr(gw, "_fetch", fetcher(200, page(), calls))
    gc.lookup("+12107556643")
    gc.lookup("+12107556643")
    assert len(calls) == 1
    data = json.load(open(os.environ["GETCONTACT_WEB_CACHE"]))
    assert data["12107556643"]["res"]["risk_score"] == 19
    # «перезапуск»: память пуста, файл остался
    gw._cache.clear()
    gw._cache_loaded = False
    gc.lookup("+12107556643")
    assert len(calls) == 1


def test_error_cached_10_min(monkeypatch):
    calls = []

    def boom(url, headers, timeout):
        calls.append(1)
        raise TimeoutError("simulated")

    monkeypatch.setattr(gw, "_fetch", boom)
    assert gc.lookup("+12107556643")["reason"] == "timeout"
    assert gc.lookup("+12107556643")["reason"] == "timeout"
    assert len(calls) == 1
    left = gw._cache["12107556643"]["exp"] - __import__("time").time()
    assert 590 < left <= 600


@pytest.mark.parametrize("code", [403, 429])
def test_blocked_backoff_30_min(monkeypatch, code):
    calls = []
    monkeypatch.setattr(gw, "_fetch", fetcher(code, b"blocked", calls))
    assert gc.lookup("+12107556643")["reason"] == f"blocked:{code}"
    # другой номер во время бэкоффа — запроса нет
    assert gc.lookup("+12107556644")["reason"] == "backoff"
    assert len(calls) == 1
    left = gw._blocked_until - __import__("time").time()
    assert 1790 < left <= 1800


def test_challenge_page_200_is_backoff_not_parsed(monkeypatch):
    calls = []
    monkeypatch.setattr(gw, "_fetch", fetcher(200, b"<html><title>Just a moment...</title>captcha</html>", calls))
    assert gc.lookup("+12107556643")["reason"] == "challenge"
    assert gc.lookup("+12107556644")["reason"] == "backoff"
    assert len(calls) == 1


def test_unparsable_page_is_error(monkeypatch):
    monkeypatch.setattr(gw, "_fetch", fetcher(200, b"<html>hello</html>"))
    r = gc.lookup("+12107556643")
    assert r["ok"] is False and r["reason"] == "parse_error"


def test_rate_limit_waits_then_falls_back(monkeypatch):
    slept = []
    calls = []
    monkeypatch.setattr(gw, "_fetch", fetcher(404, b"", calls))
    t = [1000.0]
    monkeypatch.setattr(gw.time, "time", lambda: t[0])
    r1 = gw.lookup("+12107556641", sleep=slept.append)       # первый — сразу
    assert r1["reason"] == "not_found" and slept == []
    t[0] += 3.0                                              # ждать 2 с (<=2,5) — ждём
    r2 = gw.lookup("+12107556642", sleep=slept.append)
    assert r2["reason"] == "not_found" and slept and 1.9 < slept[0] < 2.1
    t[0] += 0.5                                              # слот через ~6,5 с > 2,5 — сразу fallback
    r3 = gw.lookup("+12107556643", sleep=slept.append)
    assert r3["reason"] == "rate_limited" and len(calls) == 2


def test_joj_key_path_unchanged(monkeypatch):
    monkeypatch.setenv("JOJ_API_KEY", "jk_test_key")
    web = []
    monkeypatch.setattr(gw, "lookup", lambda *a, **k: web.append(1))
    seen = {}

    def fake(url, headers, timeout):
        seen["url"] = url
        return 200, json.dumps({"tags": ["спам"]}).encode()

    monkeypatch.setattr(gc, "_fetch", fake)
    r = gc.lookup("+77015551234")
    assert r["ok"] is True and "jojapi.net" in seen["url"] and not web and "source" not in r


def test_endpoint_without_key_uses_web(monkeypatch):
    monkeypatch.setattr(gw, "_fetch", fetcher(404, b""))
    r = client.get("/check-getcontact", params={"phone": "+77015551234"}).json()
    assert r["ok"] is False and r["reason"] == "not_found" and r["message_ru"] == "Getcontact: проверка недоступна"
    gw.reset_state()
    monkeypatch.setattr(gw, "_fetch", fetcher(200, page()))
    r = client.get("/check-getcontact", params={"phone": "+12107556643"}).json()
    assert r["ok"] is True and r["high_risk"] is True and r["source"] == "getcontact_web"
