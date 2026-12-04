"""Проверка ссылок на чеки Kaspi. Сеть не используется: http_get подменяется."""
import pytest
from fastapi.testclient import TestClient

from app import receipt_url as ru
from app.main import app

PAGE = """<html><head><title>Чек</title></head><body>
<div>Перевод выполнен успешно</div><div>Сумма 15 000 ₸</div><div>Дата 28.11.2026 14:05</div>
<div>Номер операции: QR12345678</div><div>Получатель: Айгерим С.</div><div>Отправитель: Ержан Т.</div>
</body></html>"""
SPA = """<html><head><title>Kaspi.kz</title></head><body><noscript>Включите JavaScript</noscript><div id="root"></div>
<script src="/app.js"></script></body></html>"""


@pytest.fixture
def calls(monkeypatch):
    seen = []

    def fake(pages):
        def get(url):
            seen.append(url)
            v = pages.get(url)
            if v is None:
                raise TimeoutError("timeout")
            if isinstance(v, Exception):
                raise v
            return v
        monkeypatch.setattr(ru, "http_get", get)
    return seen, fake


def test_extracts_link_from_sms_text():
    sms = "Kaspi.kz: Вам перевели 15 000 ₸. Чек: https://kaspi.kz/receipt/abc?x=1. Не сообщайте коды."
    assert ru.extract_url(sms) == "https://kaspi.kz/receipt/abc?x=1"
    assert ru.extract_url("чек тут: kaspi.kz/r/123") == "https://kaspi.kz/r/123"
    assert ru.extract_url("смотри www.example.com и kaspi-pay.top/x") == "https://kaspi-pay.top/x"
    assert ru.extract_url("нет ссылок, только 15.000 тг") is None


@pytest.mark.parametrize("host", ["kaspi-kz.com", "kaspl.kz", "kasp1.kz", "kaspi.kz.secure-pay.top", "my-kaspi.xyz",
                                  "kaspii.kz", "xn--kspi-5ve.kz", "kаspi.kz", "kaspi.com"])
def test_lookalikes(host):
    assert ru.classify(f"https://{host}/receipt/1")["verdict"] == "lookalike"


@pytest.mark.parametrize("url", ["https://kaspi.kz/r/1", "https://pay.kaspi.kz/x", "https://KASPI.KZ/a"])
def test_official(url):
    assert ru.classify(url)["verdict"] == "official"


def test_official_host_with_tricks_is_not_official():
    assert ru.classify("https://kaspi.kz@evil.top/x")["verdict"] != "official"
    assert ru.classify("https://kaspi.kz:8443/x")["verdict"] == "lookalike"


def test_parses_official_page(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/receipt/abc": (200, {}, PAGE.encode())})
    r = ru.check_receipt_url("Чек: https://kaspi.kz/receipt/abc")
    assert r["verdict"] == "official" and r["level"] == "green" and r["fetch"]["status"] == "ok"
    f = r["fields"]
    assert f["amount_raw"] == "15 000 ₸" and f["date_raw"] == "28.11.2026 14:05"
    assert f["receipt_number"] == "QR12345678" and f["recipient"] == "Айгерим С." and f["sender"] == "Ержан Т."


def test_js_only_page_returns_no_fake_fields(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/receipt/abc": (200, {}, SPA.encode())})
    r = ru.check_receipt_url("https://kaspi.kz/receipt/abc")
    assert r["level"] == "yellow" and r["verdict"] == "official"
    assert all(r["fields"][k] is None for k in ("amount_raw", "date_raw", "receipt_number", "recipient", "sender"))
    assert "JavaScript" in " ".join(r["reasons"])


def test_unreachable_kaspi_keeps_domain_verdict(calls):
    seen, fake = calls
    fake({})
    r = ru.check_receipt_url("https://kaspi.kz/receipt/abc")
    assert r["verdict"] == "official" and r["level"] == "yellow" and r["fetch"]["status"] == "timeout"
    assert r["url"] == "https://kaspi.kz/receipt/abc" and r["fields"]["amount_raw"] is None


def test_lookalike_is_never_fetched(calls):
    seen, fake = calls
    fake({})
    r = ru.check_receipt_url("Ваш чек: https://kaspi-kz.top/receipt/abc")
    assert r["level"] == "red" and r["verdict"] == "lookalike" and seen == []


def test_other_site_not_fetched(calls):
    seen, fake = calls
    fake({})
    r = ru.check_receipt_url("https://bit.ly/abc")
    assert r["verdict"] == "other" and r["level"] == "yellow" and seen == []


def test_redirect_to_other_host_is_stopped(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/r/1": (302, {"location": "https://evil.top/steal"}, b"")})
    r = ru.check_receipt_url("https://kaspi.kz/r/1")
    assert r["level"] == "red" and r["fetch"]["status"] == "redirect_offsite"
    assert seen == ["https://kaspi.kz/r/1"]  # на чужой сайт не ходили


def test_redirect_within_kaspi_is_followed(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/r/1": (301, {"location": "/receipt/1"}, b""),
          "https://kaspi.kz/receipt/1": (200, {}, PAGE.encode())})
    r = ru.check_receipt_url("https://kaspi.kz/r/1")
    assert r["level"] == "green" and len(seen) == 2


def test_too_many_redirects(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/a": (302, {"location": "/a"}, b"")})
    r = ru.check_receipt_url("https://kaspi.kz/a")
    assert r["fetch"]["status"] == "redirects" and len(seen) == ru.MAX_REDIRECTS + 1


def test_too_large(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/a": OverflowError("too large")})
    r = ru.check_receipt_url("https://kaspi.kz/a")
    assert r["fetch"]["status"] == "too_large" and r["level"] == "yellow"


def test_http_link_is_upgraded_to_https(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/receipt/abc": (200, {}, PAGE.encode())})
    r = ru.check_receipt_url("http://kaspi.kz/receipt/abc")
    assert seen == ["https://kaspi.kz/receipt/abc"] and r["level"] == "green"


def test_http_error_code(calls):
    seen, fake = calls
    fake({"https://kaspi.kz/a": (404, {}, b"nf")})
    r = ru.check_receipt_url("https://kaspi.kz/a")
    assert r["fetch"]["status"] == "http" and "HTTP 404" in " ".join(r["reasons"])


def test_json_embedded_fields(calls):
    seen, fake = calls
    page = '<html><body><div id="root"></div><script type="application/json">{"receipt":{"amount":2500,"operationId":"OP998877","date":"2026-11-27"}}</script></body></html>'
    fake({"https://kaspi.kz/a": (200, {}, page.encode())})
    r = ru.check_receipt_url("https://kaspi.kz/a")
    assert r["fields"]["amount_raw"] == "2 500 ₸" and r["fields"]["receipt_number"] == "OP998877" and r["level"] == "green"


def test_no_link():
    r = ru.check_receipt_url("Привет, как дела?")
    assert r["verdict"] == "no_link" and r["level"] == "yellow"


def test_kazakh_texts(calls):
    seen, fake = calls
    fake({})
    r = ru.check_receipt_url("https://kaspl.kz/x", "kk")
    assert "жалған" in r["reasons"][0]


def test_endpoint(calls):
    seen, fake = calls
    fake({})
    c = TestClient(app)
    r = c.post("/check-receipt-url", json={"url": "СМС: https://kaspi-bonus.top/r/1", "lang": "ru", "source": "sms"})
    assert r.status_code == 200
    j = r.json()
    assert j["level"] == "red" and j["source"] == "sms" and j["official_url"] is None
