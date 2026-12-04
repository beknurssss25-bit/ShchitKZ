from pathlib import Path

from app.receipt_checker import (
    analyze_receipt,
    analyze_receipt_file,
    extract_fields,
    extract_pdf_text,
    is_pdf,
)

SAMPLES = Path(__file__).parent.parent / "samples"
PDF = SAMPLES / "receipt_kaspi_sample.pdf"

# Текст, как его отдаёт pypdf с этого макета (подпись и значение иногда без пробела).
KASPI_TEXT = (
    "Kaspi\n"
    "Перевод успешно совершен\n"
    "4 145 ₸\n"
    "Нурлан Т.\n"
    "Тип переводаПеревод клиенту Kaspi\n"
    "№ квитанции 123456789012345678\n"
    "Дата и время по Астане27.11.2026 20:57\n"
    "Комиссия 0 ₸\n"
    "Отправитель Сериков А. К.\n"
    "Откуда Kaspi Gold"
)


def test_is_pdf_magic():
    assert is_pdf(PDF.read_bytes())
    assert not is_pdf(b"\x89PNG\r\n")
    assert not is_pdf(b"")
    assert not is_pdf(None)


def test_kaspi_layout_fields_from_text():
    f = extract_fields(KASPI_TEXT)
    assert f["amount"] == 414500
    assert f["amount_raw"].endswith("₸") and "4145" in f["amount_raw"].replace(" ", "")
    assert f["recipient"] == "Нурлан Т."
    assert f["sender"] == "Сериков А. К."
    assert f["receipt_number"] == "123456789012345678"
    assert f["date"] == "2026-11-27"
    assert f["date_raw"] == "27.11.2026 20:57"
    assert f["success"]
    # комиссия 0 ₸ не должна подменить сумму перевода
    assert f["amount"] != 0


def test_classic_labeled_receipt_still_parses():
    f = extract_fields("Чек № AB12CD34\n28.11.2026 14:05\nСумма 1 500 ₸\nПолучатель: Иван\nУспешно")
    assert f["amount"] == 150000
    assert f["recipient"] == "Иван"
    assert f["receipt_number"] == "AB12CD34"
    assert f["sender"] is None
    assert f["success"]


def test_embedded_pdf_text_and_analyze():
    data = PDF.read_bytes()
    text = extract_pdf_text(data)
    assert "Нурлан Т." in text
    assert "123456789012345678" in text
    r = analyze_receipt_file(data)
    assert r["file_kind"] == "pdf-text"
    f = r["fields"]
    assert f["amount"] == 414500
    assert f["recipient"] == "Нурлан Т."
    assert f["sender"] == "Сериков А. К."
    assert f["receipt_number"] == "123456789012345678"
    assert f["date_raw"] == "27.11.2026 20:57"
    keys = {x["key"] for x in r["findings"]}
    assert "amount_ok" in keys and "recipient_ok" in keys and "sender_ok" in keys
    assert "number_ok" in keys and "date_ok" in keys
    # без официального QR это эвристика, не «подтверждение банка»
    assert r["heuristic"] and r["level"] in ("yellow", "green")


def test_analyze_receipt_includes_sender():
    r = analyze_receipt(KASPI_TEXT, None)
    assert r["fields"]["sender"] == "Сериков А. К."
    assert any(f["key"] == "sender_ok" for f in r["findings"])
