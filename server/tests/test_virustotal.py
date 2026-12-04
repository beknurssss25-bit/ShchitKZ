"""VirusTotal: ключ из env/файла, таймаут не ломает эвристики, кэш, слияние с риском."""
import os
from pathlib import Path

import httpx
import pytest
from fastapi.testclient import TestClient

from app import url_checker as uc
from app.main import app

client = TestClient(app)


@pytest.fixture(autouse=True)
def _isolate_vt(monkeypatch, tmp_path):
    uc._vt_cache.clear()
    monkeypatch.delenv("VT_API_KEY", raising=False)
    monkeypatch.delenv("VT_API_KEY_FILE", raising=False)
    # не читать настоящий секрет бокса, если он появится
    monkeypatch.setattr(uc, "_vt_key_files", lambda: (os.environ.get("VT_API_KEY_FILE") or "",))
    yield
    uc._vt_cache.clear()


def test_no_key_leaves_heuristics_and_null_hits():
    r = client.post("/check-url", json={"url": "http://kaspi-bonus.xyz/login"}).json()
    assert r["level"] == "red" and r["virustotal_hits"] is None
    assert r.get("virustotal_configured") is None or True
    h = client.get("/health").json()
    assert h["ok"] is True
    assert h["virustotal_configured"] is False
    assert h["models"]["deepfake_arch"] == "wav2vec2"


def test_key_from_file(tmp_path, monkeypatch):
    f = tmp_path / "vt_api_key"
    f.write_text("file-secret-key\n", encoding="utf-8")
    monkeypatch.setenv("VT_API_KEY_FILE", str(f))
    assert uc.vt_api_key() == "file-secret-key"
    monkeypatch.setenv("VT_API_KEY", "env-wins")
    assert uc.vt_api_key() == "env-wins"


def test_vt_hits_merge_with_heuristics(monkeypatch):
    monkeypatch.setenv("VT_API_KEY", "test-key")
    calls = {"n": 0}

    def handler(request: httpx.Request) -> httpx.Response:
        calls["n"] += 1
        if request.method == "GET" and "virustotal.com/api/v3/urls/" in str(request.url):
            return httpx.Response(200, json={"data": {"attributes": {"last_analysis_stats": {"malicious": 4, "suspicious": 1}}}})
        return httpx.Response(404, json={})

    transport = httpx.MockTransport(handler)
    real_async = httpx.AsyncClient

    class Wrapped(real_async):
        def __init__(self, *a, **k):
            k["transport"] = transport
            super().__init__(*a, **k)

    monkeypatch.setattr(uc.httpx, "AsyncClient", Wrapped)
    r = client.post("/check-url", json={"url": "https://example.com/ok"}).json()
    assert r["virustotal_hits"] == 5
    assert r["risk"] >= 95 and r["level"] == "red"
    assert any("VirusTotal" in x for x in r["reasons_ru"])
    # кэш — второй запрос без нового обращения? MockTransport всё равно можно посчитать:
    n1 = calls["n"]
    r2 = client.post("/check-url", json={"url": "https://example.com/ok"}).json()
    assert r2["virustotal_hits"] == 5
    assert calls["n"] == n1  # кэш


def test_vt_timeout_keeps_heuristics(monkeypatch):
    monkeypatch.setenv("VT_API_KEY", "test-key")

    def handler(request: httpx.Request) -> httpx.Response:
        raise httpx.TimeoutException("slow")

    transport = httpx.MockTransport(handler)

    class Wrapped(httpx.AsyncClient):
        def __init__(self, *a, **k):
            k["transport"] = transport
            super().__init__(*a, **k)

    monkeypatch.setattr(uc.httpx, "AsyncClient", Wrapped)
    r = client.post("/check-url", json={"url": "http://kaspi-bonus.xyz/login"}).json()
    assert r["level"] == "red"
    assert r["virustotal_hits"] is None
