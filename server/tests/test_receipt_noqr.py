"""2.5.2: чеки без QR — разбор полей, честный жёлтый вердикт, красный при явных признаках подделки,
база повторов номера квитанции, request_id в ответе. QR-путь не меняется."""
import sys
from datetime import datetime, timedelta
from pathlib import Path

import pytest
from fastapi.testclient import TestClient
from PIL import ImageDraw, ImageFont

sys.path.insert(0, str(Path(__file__).parent))
import receipt_synth as S  # noqa: E402

from app import receipt_parse as rp  # noqa: E402
from app.main import app  # noqa: E402
from app.receipt_checker import analyze_receipt, analyze_receipt_image  # noqa: E402

client = TestClient(app)
SAMPLES = Path(__file__).parent.parent / "samples"


def _keys(r, status=None):
    return {f["key"] for f in r["findings"] if status is None or f["status"] == status}


# ---------- таблица разбора ----------

def test_parse_tenge_misreads_and_glued_seven():
    assert rp._amount_in("15 000 ₸") == 1500000
    assert rp._amount_in("15 000 т") == 1500000
    assert rp._amount_in("15 0007") == 1500000
    assert rp._amount_in("4 145 тг") == 414500
    assert rp._amount_in("1 500,50 KZT") == 150050


def test_parse_dates_numeric_and_words_ru_kk():
    dt, has_time, _ = rp.parse_dt("Дата и время 03.12.2026 14:37")
    assert dt == datetime(2026, 12, 3, 14, 37) and has_time
    dt, _, _ = rp.parse_dt("4 декабря 2026, 15:30")
    assert dt == datetime(2026, 12, 4, 15, 30)
    dt, _, _ = rp.parse_dt("4 желтоқсан 2026 15:30")
    assert dt == datetime(2026, 12, 4, 15, 30)
    # секунды не принимаем за «время 37:12»
    assert rp.invalid_date_like("03.12.2026 14:37:12") is None
    assert rp.invalid_date_like("31.02.2026") == "31.02.2026"
    assert rp.invalid_date_like("03.12.2026 25:40") == "25:40"


def test_parse_two_column_kaspi_layout_and_labels_kk():
    text = ("Аударым сәтті орындалды\n15 000 ₸\nАйгерим С.\nАударым түрі\nТүбіртек №\nКүні мен уақыты\n"
            "Жіберуші\nKaspi клиентіне\n128734650912\n03.12.2026 14:37\nНуржан Б.")
    p = rp.parse_text(text)
    assert p["amount"] == 1500000
    assert p["receipt_number"] == "128734650912"
    assert p["date"] == "2026-12-03" and p["time"] == "14:37"
    assert p["sender"] == "Нуржан Б." and p["recipient"] == "Айгерим С."
    assert p["status_ok"]


def test_parse_paper_items_and_total():
    text = ("ТОО \"SMALL\"\nБИН 180940012345\nЧЕК № 0000487\nДата: 03.12.2026 Время: 14:37\n"
            "Молоко 1л\n  1 x 690.00   =690.00\nХлеб\n  2 x 250.00   =500.00\nИТОГО: 1190.00\nФП: 3820449175")
    p = rp.parse_text(text)
    assert p["amount"] == 119000 and p["items_total"] == 119000
    assert len(p["items"]) == 2 and p["items"][0]["name"] == "Молоко 1л"
    assert p["merchant"].startswith("ТОО") and p["fiscal_sign"] == "3820449175"
    assert p["receipt_number"] == "0000487" and p["time"] == "14:37"


# ---------- картинки без QR: жёлтый с полями, никогда не зелёный ----------

CASES = {
    "transfer_ru": lambda: S.to_bytes(S.transfer("ru")),
    "transfer_kk": lambda: S.to_bytes(S.transfer("kk")),
    "payment_ru": lambda: S.to_bytes(S.payment()),
    "paper_ru": lambda: S.to_bytes(S.paper()[0]),
    "photo_transfer": lambda: S.to_bytes(S.photo(S.transfer("ru")), "JPEG"),
    "photo_paper": lambda: S.to_bytes(S.photo(S.paper()[0], angle=-6), "JPEG"),
}
EXPECT_AMOUNT = {"transfer_ru": 1500000, "transfer_kk": 1500000, "payment_ru": 745000, "paper_ru": 408000,
                 "photo_transfer": 1500000, "photo_paper": 408000}


@pytest.mark.parametrize("name", list(CASES))
def test_noqr_receipt_is_yellow_with_fields(name):
    r = analyze_receipt_image(CASES[name]())
    assert r["level"] == "yellow", (name, r["findings"])
    assert r["no_qr"] and "no_qr" in _keys(r)
    assert r["verdict_title"].startswith("Чек прочитан по тексту")
    f = r["fields"]
    assert f["amount"] == EXPECT_AMOUNT[name]
    assert f["date"] == (datetime.now() - timedelta(days=1)).date().isoformat()
    assert f["receipt_number"]
    assert not _keys(r, "red")


def test_noqr_payment_has_merchant_not_label_as_recipient():
    r = analyze_receipt_image(CASES["payment_ru"]())
    assert r["fields"].get("merchant")
    assert r["fields"].get("recipient") != "Продавец"
    assert "merchant_ok" in _keys(r)


def test_noqr_kk_texts():
    r = analyze_receipt_image(CASES["transfer_kk"](), lang="kk")
    assert r["reasons"] == r["reasons_kk"]
    assert any("мәтін бойынша оқылды" in x and "Kaspi" in x for x in r["reasons"])


def test_noqr_future_date_is_red():
    b = S.to_bytes(S.transfer("ru", when=datetime.now() + timedelta(days=5)))
    r = analyze_receipt_image(b)
    assert r["level"] == "red" and "date_future" in _keys(r, "red")


def test_noqr_impossible_time_is_red():
    b = S.to_bytes(S.transfer("ru", extra_lines=[("Время", "25:40")]))
    r = analyze_receipt_image(b)
    assert r["level"] == "red" and "invalid_date" in _keys(r, "red")


def test_noqr_edited_amount_font_is_red():
    img, _ = S.paper()
    d = ImageDraw.Draw(img)
    y = 30 + 34 * 15
    d.rectangle([30, y, 580, y + 30], fill=(250, 250, 246))
    d.text((30, y - 4), "ИТОГО:", font=ImageFont.truetype(S.DV + "DejaVuSansMono.ttf", 22), fill=(25, 25, 25))
    d.text((400, y - 8), "14080.00", font=ImageFont.truetype(S.DV + "DejaVuSans-Bold.ttf", 30), fill=(25, 25, 25))
    r = analyze_receipt_image(S.to_bytes(img))
    assert r["level"] == "red" and "font_mismatch" in _keys(r, "red")


def test_noqr_text_only_is_never_green():
    text = "Чек № AB12CD99\n28.11.2026 14:05\nСумма 1500 ₸\nПолучатель: Иван Иванов\nУспешно"
    r = analyze_receipt(text, None)
    assert r["level"] == "yellow" and r["risk"] <= 60  # 2.5.4: чистый чек без QR — спокойный жёлтый (30)


# ---------- база чеков (через эндпоинт) ----------

def _post(b, name="r.png", cid=None):
    data = {"lang": "ru"}
    if cid:
        data["client_id"] = cid
    return client.post("/check-receipt", data=data, files={"file": (name, b, "image/png")}).json()


def test_endpoint_noqr_has_request_id_and_db_conflict():
    num = "771234509876"
    r1 = _post(S.to_bytes(S.transfer("ru", number=num, amount="12 000")))
    assert r1["level"] == "yellow" and r1["request_id"] and r1["processing_ms"] >= 0
    assert r1["receipt_db"]["checked"] and not r1["receipt_db"]["conflict"]
    # тот же чек с ДРУГОГО устройства — жёлтое предупреждение «уже проверяли»
    r2 = _post(S.to_bytes(S.transfer("ru", number=num, amount="12 000")), cid="other-device")
    assert r2["level"] == "yellow" and "dup_seen" in _keys(r2)
    # тот же номер квитанции, но другая сумма — отредактированная копия
    r3 = _post(S.to_bytes(S.transfer("ru", number=num, amount="92 000")))
    assert r3["level"] == "red" and "dup_conflict" in _keys(r3, "red")
    assert r1["request_id"] != r2["request_id"]
    # тот же номер, другое имя (OCR имён шумный) — не красный, а «сверьте получателя»
    r4 = _post(S.to_bytes(S.transfer("ru", number=num, amount="12 000", recipient="Мадина Ж.")))
    assert r4["level"] == "yellow" and "dup_name" in _keys(r4)


def test_qr_path_unchanged_via_endpoint():
    ok = (SAMPLES / "receipt_ok.png").read_bytes()
    fake = (SAMPLES / "receipt_fake_test.png").read_bytes()
    for _ in range(2):  # повторная проверка того же настоящего чека не портит зелёный
        r = _post(ok)
        assert r["level"] == "green" and r["risk"] == 10 and not r["no_qr"]
    r = _post(fake)
    assert r["level"] == "red"
    assert _post(ok)["level"] == "green"
