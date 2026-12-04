"""2.4.6: лимиты по IP, очередь тяжёлых обработок, размер чека, session_id, число сессий, CORS."""
import io
import time

from fastapi.testclient import TestClient

from app import main as m
from app.main import app

client = TestClient(app)


def test_every_heavy_route_is_guarded():
    guarded = {r.path for r in app.router.routes if getattr(r, "_shield_guarded", False)}
    for p in ["/analyze-audio", "/check-receipt", "/check-url", "/check-text", "/check-number", "/check-getcontact",
              "/check-receipt-url"]:
        assert p in guarded, p


def test_rate_limit_per_ip_returns_429_in_russian(monkeypatch):
    monkeypatch.setitem(m.RATE_LIMITS, "/check-text", 3)
    m._rl.clear()
    c = TestClient(app, client=("127.0.0.1", 50000))
    codes = [c.post("/check-text", json={"text": "привет"}, headers={"CF-Connecting-IP": "198.51.100.70"}).status_code
             for _ in range(4)]
    assert codes == [200, 200, 200, 429]
    r = c.post("/check-text", json={"text": "привет"}, headers={"CF-Connecting-IP": "198.51.100.70"})
    assert "Слишком много" in r.json()["detail"]
    # другой IP не задет
    assert c.post("/check-text", json={"text": "привет"}, headers={"CF-Connecting-IP": "198.51.100.71"}).status_code == 200
    m._rl.clear()


def test_check_number_rate_limited(monkeypatch):
    monkeypatch.setitem(m.RATE_LIMITS, "/check-number", 2)
    m._rl.clear()
    c = TestClient(app, client=("127.0.0.1", 50000))
    h = {"CF-Connecting-IP": "198.51.100.72"}
    codes = [c.get("/check-number", params={"phone": "+77011234567"}, headers=h).status_code for _ in range(3)]
    assert codes == [200, 200, 429]
    m._rl.clear()


def test_busy_heavy_route_returns_503_fast(monkeypatch):
    monkeypatch.setitem(m.HEAVY_LIMITS, "/check-receipt", 0)
    monkeypatch.setattr(m, "BUSY_WAIT", 0.05)
    m._heavy.pop("/check-receipt", None)
    m._rl.clear()
    t = time.time()
    r = client.post("/check-receipt", data={"qr_text": ""})
    assert r.status_code == 503 and "занят" in r.json()["detail"]
    assert time.time() - t < 2
    m._heavy.pop("/check-receipt", None)


def test_heavy_slot_is_released_after_request():
    m._heavy.pop("/check-receipt", None)
    m._rl.clear()
    for _ in range(4):  # лимит 2 одновременно; последовательные запросы не должны застревать
        assert client.post("/check-receipt", data={"qr_text": ""}).status_code == 200
    assert m._heavy["/check-receipt"]._value == m.HEAVY_LIMITS["/check-receipt"]


def test_receipt_too_large_is_413():
    m._rl.clear()
    big = b"%PDF" + b"0" * (m.MAX_RECEIPT + 1)
    r = client.post("/check-receipt", files={"file": ("r.pdf", io.BytesIO(big), "application/pdf")})
    assert r.status_code == 413


def test_bad_session_id_rejected_before_processing():
    m._rl.clear()
    for sid in ["x" * 65, "../../etc", "a b", "<script>"]:
        r = client.post("/analyze-audio", data={"session_id": sid},
                        files={"file": ("a.wav", io.BytesIO(b"RIFF0000"), "audio/wav")})
        assert r.status_code == 400, sid
    assert m.SESSION_ID_RE.match("0f8fad5b-d9cb-469f-a165-70867728950e")
    assert m.SESSION_ID_RE.match("")


def test_sessions_capped_and_old_evicted():
    with m._sess_lock:
        m._sessions.clear()
        now = time.time()
        for i in range(700):
            m._sessions[f"s{i}"] = {"text": "", "df": [], "ts": now - 700 + i}
        m._sessions["old"] = {"text": "", "df": [], "ts": now - m.SESSION_TTL - 5}
        m._cleanup_sessions()
        assert len(m._sessions) <= m.MAX_SESSIONS - 1
        assert "old" not in m._sessions and "s0" not in m._sessions and "s699" in m._sessions
        m._sessions.clear()


def test_session_janitor_starts_once():
    m._start_session_janitor()
    m._start_session_janitor()
    assert m._janitor_started


def test_no_wildcard_cors():
    r = client.get("/health", headers={"Origin": "https://evil.example"})
    assert "access-control-allow-origin" not in {k.lower() for k in r.headers}
    r = client.options("/check-text", headers={"Origin": "https://evil.example", "Access-Control-Request-Method": "POST"})
    assert r.headers.get("access-control-allow-origin") != "*"
