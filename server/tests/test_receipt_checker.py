from pathlib import Path

from app.receipt_checker import (
    FAKE_RE,
    amount_font_mismatch,
    analyze_receipt,
    analyze_receipt_image,
    is_atypical_receipt_number,
)

SAMPLES = Path(__file__).parent.parent / "samples"


def test_atypical_receipt_numbers():
    assert is_atypical_receipt_number("000000")
    assert is_atypical_receipt_number("111111")
    assert is_atypical_receipt_number("AAAAAA")
    assert is_atypical_receipt_number("12")  # слишком короткий
    assert not is_atypical_receipt_number("AB12CD34")
    assert not is_atypical_receipt_number("QR90417735")
    assert not is_atypical_receipt_number("АВ12С034")


def test_all_zero_number_is_red():
    r = analyze_receipt(
        "Чек № 000000\n28.11.2026 14:05\nСумма 1 500 ₸\nПолучатель: Иван\nУспешно",
        "https://kaspi.kz/?amount=1500&date=28.11.2026&receipt=000000",
    )
    assert r["level"] == "red"
    assert any(f["key"] == "number_suspicious" for f in r["findings"])


def test_dates_on_receipt_disagree():
    text = "Чек № AB12CD34\n15.12.2026 09:00\nДата: 28.11.2026 18:42\nСумма 1500 ₸\nПолучатель: Иван\nУспешно"
    r = analyze_receipt(text, "https://kaspi.kz/?amount=1500&date=15.12.2026&receipt=AB12CD34")
    assert r["level"] == "red"
    assert any(f["key"] == "dates_disagree" for f in r["findings"])
    # обе отметки должны попасть в текст причины
    reason = next(f["text_ru"] for f in r["findings"] if f["key"] == "dates_disagree")
    assert "15.12.2026 09:00" in reason and "28.11.2026 18:42" in reason
    assert r["reasons"] != [] and r["reasons_kk"]


def test_close_timestamps_are_tolerated():
    # одна и та же дата, разница меньше двух минут — не считаем расхождением
    text = "Чек № AB12CD34\n28.11.2026 14:05\nДата: 28.11.2026 14:06\nСумма 1500 ₸\nПолучатель: Иван Иванов\nУспешно"
    r = analyze_receipt(text, "https://kaspi.kz/?amount=1500&date=28.11.2026&receipt=AB12CD34")
    assert not any(f["key"] == "dates_disagree" for f in r["findings"])
    assert r["level"] == "green"


def test_fake_re_obrazets_and_ne_chek():
    assert FAKE_RE.search("ТЕСТ / ОБРАЗЕЦ — НЕ ЧЕК")
    assert FAKE_RE.search("это образец квитанции")
    assert FAKE_RE.search("не чек")
    r = analyze_receipt(
        "Чек № AB12CD34\n28.11.2026\nСумма 1500 ₸\nПолучатель: Иван Иванов\nУспешно\nОБРАЗЕЦ — НЕ ЧЕК",
        "https://kaspi.kz/?amount=1500&date=28.11.2026&receipt=AB12CD34",
    )
    assert r["level"] == "red"
    assert any(f["key"] == "fake_words" for f in r["findings"])
    assert any("генератор" in f["text_ru"] or "фейк" in f["text_ru"] or "типичные" in f["text_ru"] for f in r["findings"])
    assert any(f["text_kk"] for f in r["findings"] if f["key"] == "fake_words")


def test_fake_receipt_image_flags_new_signs():
    data = (SAMPLES / "receipt_fake_test.png").read_bytes()
    assert amount_font_mismatch(data)
    r = analyze_receipt_image(data)
    keys = {f["key"] for f in r["findings"]}
    assert r["level"] == "red"
    assert r["risk"] > 85
    assert "font_mismatch" in keys
    assert "dates_disagree" in keys
    assert "number_suspicious" in keys
    assert "date_future" in keys
    # ru и kk формулировки на месте
    font = next(f for f in r["findings"] if f["key"] == "font_mismatch")
    assert "Шрифт суммы" in font["text_ru"]
    assert "қарібі" in font["text_kk"]


def test_ok_receipt_image_stays_green():
    data = (SAMPLES / "receipt_ok.png").read_bytes()
    assert amount_font_mismatch(data) is False
    r = analyze_receipt_image(data)
    keys = {f["key"] for f in r["findings"]}
    assert r["level"] == "green" and r["risk"] == 10
    assert "font_mismatch" not in keys
    assert "dates_disagree" not in keys
    assert "number_suspicious" not in keys
    assert "fake_words" not in keys
