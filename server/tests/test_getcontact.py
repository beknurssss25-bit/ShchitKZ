""" /check-getcontact с подменённым JoJ: успех, таймаут, отсутствие ключа, замер задержки. """
import json
import os
import time

import pytest
from fastapi.testclient import TestClient

from app import getcontact as gc
from app.main import app

client = TestClient(app)

JOJ_OK = {
    "result": {
        "profile": {"displayName": "Спам Банк"},
        "tags": [{"tag": "мошенник", "count": 12}, {"tag": "спам", "count": 4}],
    }
}


@pytest.fixture
def joj_key(monkeypatch):
    monkeypatch.setenv("JOJ_API_KEY", "jk_test_key")
    monkeypatch.setenv("JOJ_BASE_URL", "https://jojapi.net")
    yield
    # ключ снимает fixture вместе с monkeypatch


def test_no_key_returns_fallback(monkeypatch):
    monkeypatch.delenv("JOJ_API_KEY", raising=False)
    monkeypatch.setenv("GETCONTACT_WEB", "0")   # веб-режим выключен => прежнее поведение
    r = client.get("/check-getcontact", params={"phone": "+77015551234"}).json()
    assert r["ok"] is False
    assert r["message_ru"] == "Getcontact: проверка недоступна"
    assert r["reason"] == "no_key"


def test_bad_phone_is_400():
    assert client.get("/check-getcontact", params={"phone": "12"}).status_code == 400


def test_mocked_joj_success(joj_key, monkeypatch):
    def fake_fetch(url, headers, timeout):
        assert "jojapi.net/gc200/gc" in url
        assert "phone=%2B77015551234" in url or "phone=+77015551234" in url
        assert "phoneNumber=" not in url
        assert headers.get("X-JoJAPI-Key") == "jk_test_key"
        assert timeout == 3.0
        return 200, json.dumps(JOJ_OK).encode()

    monkeypatch.setattr(gc, "_fetch", fake_fetch)
    r = client.get("/check-getcontact", params={"phone": "8 701 555 12 34"}).json()
    assert r["ok"] is True
    assert r["high_risk"] is True
    assert "мошенник" in r["tags"] and "спам" in r["tags"]
    assert r["message_ru"].startswith("Getcontact:")
    assert "проверка недоступна" not in r["message_ru"]


def test_mocked_joj_timeout(joj_key, monkeypatch):
    def fake_fetch(url, headers, timeout):
        raise TimeoutError("simulated")

    monkeypatch.setattr(gc, "_fetch", fake_fetch)
    r = client.get("/check-getcontact", params={"phone": "+77015551234"}).json()
    assert r["ok"] is False
    assert r["message_ru"] == "Getcontact: проверка недоступна"
    assert r["reason"] == "timeout"


def test_mocked_joj_http_error(joj_key, monkeypatch):
    def fake_fetch(url, headers, timeout):
        return 502, b"bad gateway"

    monkeypatch.setattr(gc, "_fetch", fake_fetch)
    r = client.get("/check-getcontact", params={"phone": "+77015551234"}).json()
    assert r["ok"] is False
    assert r["message_ru"] == "Getcontact: проверка недоступна"
    assert r["reason"] == "http:502"


def test_endpoint_latency_with_mocked_joj(joj_key, monkeypatch):
    def fake_fetch(url, headers, timeout):
        return 200, json.dumps(JOJ_OK).encode()

    monkeypatch.setattr(gc, "_fetch", fake_fetch)
    # прогрев приложения
    client.get("/check-getcontact", params={"phone": "+77015551234"})
    samples = []
    for _ in range(50):
        t0 = time.perf_counter()
        r = client.get("/check-getcontact", params={"phone": "+77015551234"})
        samples.append((time.perf_counter() - t0) * 1000)
        assert r.status_code == 200 and r.json()["ok"] is True
    avg, mx = sum(samples) / len(samples), max(samples)
    print(f"/check-getcontact mocked JoJ latency: avg={avg:.3f} ms, max={mx:.3f} ms, n={len(samples)}")
    # Это не сеть, а накладные FastAPI+парсер; должно быть далеко не 3 с.
    assert mx < 500
    assert avg < 100
    # сохраняем для отчёта
    Path = __import__("pathlib").Path
    out = Path("/tmp/shield-getcontact-latency.txt")
    out.write_text(f"avg_ms={avg:.3f}\nmax_ms={mx:.3f}\nn={len(samples)}\n")


def test_joj_query_param_is_phone(joj_key, monkeypatch):
    """JoJ OpenAPI: параметр называется phone, не phoneNumber."""
    seen = {}

    def fake_fetch(url, headers, timeout):
        seen["url"] = url
        return 200, json.dumps(JOJ_OK).encode()

    monkeypatch.setattr(gc, "_fetch", fake_fetch)
    r = client.get("/check-getcontact", params={"phone": "+77015551234"}).json()
    assert r["ok"] is True
    url = seen["url"]
    qs = url.split("?", 1)[1]
    from urllib.parse import parse_qs
    params = parse_qs(qs, keep_blank_values=True)
    assert params.get("phone") == ["+77015551234"]
    assert "phoneNumber" not in params
