"""Чеки Halyk / Homebank: доверенные QR-домены, определение банка, частичный разбор (синтетические данные,
настоящих образцов Halyk в проекте нет — поэтому результат помечается partial)."""
import pytest

from app import receipt_parse as rp
from app.receipt_checker import analyze_receipt, is_official_bank, is_official_kaspi, official_bank, parse_qr

HALYK_TEXT = """Halyk Bank
Квитанция об оплате
Номер чека: HB48120377
Дата и время операции: 03.12.2026 14:37
Сумма: 4 080,00 ₸
Сумма комиссии: 0,00 ₸
Наименование получателя: ТОО "Демо Магазин"
Плательщик: Иван И.
Успешно"""


def _keys(r, status=None):
    return {f["key"] for f in r["findings"] if status is None or f["status"] == status}


@pytest.mark.parametrize("host", [
    "kaspi.kz", "pay.kaspi.kz", "halykbank.kz", "www.halykbank.kz", "homebank.kz", "pay.homebank.kz", "HOMEBANK.KZ.",
])
def test_official_hosts(host):
    assert is_official_bank(host)


@pytest.mark.parametrize("host", [
    "halykbank.kz.evil.com", "evilhalykbank.kz", "halykbank.com", "homebank.kz.pay-secure.top",
    "halyk-bank.kz", "xhomebank.kz", "kaspi.kz.evil.top", "", None,
])
def test_not_official_hosts(host):
    assert not is_official_bank(host)


def test_official_bank_names_and_kaspi_function_unchanged():
    assert official_bank("pay.kaspi.kz") == "kaspi"
    assert official_bank("homebank.kz") == "halyk"
    assert is_official_kaspi("kaspi.kz") and not is_official_kaspi("halykbank.kz")


def test_qr_halyk_domain_is_official():
    q = parse_qr("https://homebank.kz/check?amount=4080&receipt=HB48120377")
    assert q["official"] and q["bank"] == "halyk"
    q = parse_qr("halykbank.kz/r/HB48120377")  # без схемы
    assert q["is_url"] and q["official"]


def test_qr_halyk_lookalike_is_red():
    r = analyze_receipt(HALYK_TEXT, "https://halykbank.kz.pay-secure.top/r/HB48120377")
    assert r["level"] == "red" and "qr_lookalike" in _keys(r, "red")
    r = analyze_receipt(HALYK_TEXT, "https://halyk-bank.kz/r/HB48120377")
    assert r["level"] == "red"


def test_qr_foreign_host_still_red():
    r = analyze_receipt(HALYK_TEXT, "https://example.com/r/HB48120377")
    assert r["level"] == "red" and "qr_other" in _keys(r, "red")


def test_halyk_qr_not_red_for_domain_and_partial():
    r = analyze_receipt(HALYK_TEXT, "https://homebank.kz/check?amount=4080&date=03.12.2026&receipt=HB48120377")
    assert r["level"] == "yellow"  # Halyk разбирается частично — зелёным не делаем
    assert "qr_official" in _keys(r, "green")
    assert "halyk_partial" in _keys(r, "yellow")
    assert r["bank"] == "halyk" and r["partial"] is True


def test_kaspi_qr_unchanged_green():
    text = "Kaspi.kz\nЧек № AB12CD34\n03.12.2026 14:37\nСумма 4 080 ₸\nПолучатель: Иван И.\nУспешно"
    r = analyze_receipt(text, "https://kaspi.kz/?amount=4080&date=03.12.2026&receipt=AB12CD34")
    assert r["level"] == "green" and r["bank"] == "kaspi" and r["partial"] is False
    assert "halyk_partial" not in _keys(r)


def test_halyk_parser_fields():
    p = rp.parse_text(HALYK_TEXT)
    assert p["bank"] == "halyk" and p["partial"] is True and p["halyk_mark"]
    assert p["amount"] == 408000
    assert p["date"] == "2026-12-03" and p["time"] == "14:37"
    assert p["receipt_number"] == "HB48120377"
    assert p["merchant"] and "Демо Магазин" in p["merchant"]
    assert p["status_ok"]


def test_halyk_no_qr_is_honest_yellow():
    r = analyze_receipt(HALYK_TEXT, None)
    assert r["no_qr"] and r["level"] == "yellow" and 35 <= r["risk"] <= 60
    assert r["bank"] == "halyk" and r["fields"]["bank"] == "halyk"
    assert "halyk_partial" in _keys(r, "yellow") and "no_qr" in _keys(r, "yellow")
    assert r["fields"]["amount"] == 408000 and r["fields"]["date"] == "2026-12-03"


def test_halyk_no_qr_fake_words_still_red():
    r = analyze_receipt(HALYK_TEXT + "\nОбразец", None)
    assert r["level"] == "red"


def test_kaspi_text_not_marked_halyk():
    r = analyze_receipt("Kaspi.kz\nКвитанция\nНомер квитанции: QR12345678901\n03.12.2026 14:37\n4 080 ₸\nУспешно", None)
    assert r["bank"] == "kaspi" and r["partial"] is False and "halyk_partial" not in _keys(r)


def test_bank_marker_survives_ocr_noise():
    from app.receipt_checker import detect_bank
    assert detect_bank("На!укК ВапК\nКвитанция об оплате") == "halyk"
    assert detect_bank("Homebank\nЧек") == "halyk"
    assert detect_bank("Вапк\nЧек") is None  # без маркера банк не выдумываем
