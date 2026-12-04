"""Жалобы на номера: личность жалобщика выводится на сервере, лимиты, вес одного IP."""
from fastapi.testclient import TestClient

from app import db
from app import main as m
from app.main import app


def _client(peer="127.0.0.1"):
    return TestClient(app, client=(peer, 50000))


def _rep(c, phone, dev, ip=None):
    h = {"CF-Connecting-IP": ip} if ip else {}
    return c.post("/report", json={"phone": phone, "reporter_id": dev}, headers=h)


def test_fake_reporter_ids_from_one_ip_cannot_reach_threshold():
    c = _client()
    phone = "+7 000 555 11 01"
    for i in range(6):  # шесть «разных» id с одного IP
        assert _rep(c, phone, f"fake-{i}", "198.51.100.7").status_code == 200
    r = c.get("/check-number", params={"phone": phone}).json()
    assert r["reports"] == db.MAX_PER_IP < db.SPAM_THRESHOLD
    assert not r["is_spam"]


def test_distinct_ips_reach_threshold():
    c = _client()
    phone = "+7 000 555 11 02"
    _rep(c, phone, "d1", "198.51.100.21")
    _rep(c, phone, "d2", "198.51.100.21")   # тот же Wi-Fi — второй голос
    r = _rep(c, phone, "d3", "198.51.100.22").json()
    assert r["reports"] == 3 and r["is_spam"]


def test_same_device_id_from_different_ip_is_a_different_reporter_but_same_ip_is_not():
    c = _client()
    phone = "+7 000 555 11 03"
    assert _rep(c, phone, "same", "198.51.100.31").json()["accepted"] is True
    assert _rep(c, phone, "same", "198.51.100.31").json()["accepted"] is False


def test_proxy_headers_ignored_from_public_peer():
    # прямое соединение с публичного адреса: подделанный CF-Connecting-IP не учитывается
    c = _client("203.0.113.50")
    phone = "+7 000 555 11 04"
    for i in range(4):
        _rep(c, phone, f"x{i}", f"192.0.2.{i + 1}")
    assert c.get("/check-number", params={"phone": phone}).json()["reports"] == db.MAX_PER_IP


def test_rate_limits_per_ip_and_per_reporter(monkeypatch):
    monkeypatch.setattr(m, "REPORT_LIMIT_IP", 4)
    monkeypatch.setattr(m, "REPORT_LIMIT_REPORTER", 2)
    m._rl.clear()
    c = _client()
    codes = [_rep(c, f"+7 000 555 22 {10 + i}", "spammer", "198.51.100.40").status_code for i in range(3)]
    assert codes == [200, 200, 429]                       # лимит на жалобщика
    codes = [_rep(c, f"+7 000 555 23 {10 + i}", f"dev{i}", "198.51.100.40").status_code for i in range(3)]
    assert codes == [200, 200, 429]                       # лимит на IP (4 принятых за окно)
    assert _rep(c, "+7 000 555 24 10", "other", "198.51.100.41").status_code == 200  # другой IP не задет
    m._rl.clear()


def test_client_ip_helper(monkeypatch):
    import ipaddress
    monkeypatch.setattr(m, "_PROXY_NETS", [ipaddress.ip_network(n) for n in ("127.0.0.0/8", "::1/128", "10.0.0.0/8")])
    class R:
        def __init__(self, host, headers):
            self.client = type("C", (), {"host": host})()
            self.headers = headers
    assert m.client_ip(R("127.0.0.1", {"cf-connecting-ip": "1.2.3.4"})) == "1.2.3.4"
    assert m.client_ip(R("10.0.0.5", {"x-forwarded-for": "5.6.7.8, 10.0.0.1"})) == "5.6.7.8"
    assert m.client_ip(R("8.8.8.8", {"cf-connecting-ip": "1.2.3.4"})) == "8.8.8.8"
    assert m.client_ip(R("192.168.1.20", {})) == "192.168.1.20"
    # телефон в Wi-Fi подделывает заголовки — не верим
    assert m.client_ip(R("192.168.1.20", {"x-forwarded-for": "9.9.9.9", "cf-connecting-ip": "9.9.9.9"})) == "192.168.1.20"
    # Hugging Face: прокси 10.x, клиент подделал CF-Connecting-IP и левую часть X-Forwarded-For
    assert m.client_ip(R("10.16.34.182", {"cf-connecting-ip": "5.6.7.8", "x-forwarded-for": "1.2.3.4, 104.28.218.252"})) == "104.28.218.252"


def test_seeded_demo_numbers_still_spam():
    r = _client().get("/check-number", params={"phone": "+70000000001"}).json()
    assert r["is_spam"] and r["level"] == "red"
