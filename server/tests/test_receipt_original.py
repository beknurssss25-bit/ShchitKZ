"""2.5.2: регрессия на ОРИГИНАЛЬНОМ чеке пользователя (оплата в магазине, без QR-кода, 500 ₸, 02.12.2026 11:31).
PDF (текстовый слой), PNG-рендер и два «фото телефоном» должны давать одни и те же поля и честный жёлтый,
без ложного красного — даже если один и тот же чек проверяют несколько раз."""
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app import main as m
from app import receipt_store as rs
from app.receipt_parse import _fix_payment, _hero_amount

HERE = Path(__file__).parent
FILES = [
    (HERE.parent / "samples" / "receipt_original.pdf", "application/pdf"),
    (HERE / "fixtures" / "receipt_original.png", "image/png"),
    (HERE / "fixtures" / "receipt_original_photo1.jpg", "image/jpeg"),
    (HERE / "fixtures" / "receipt_original_photo2.jpg", "image/jpeg"),
]
client = TestClient(m.app)


def _post(path, mime, lang="ru"):
    m._rl.clear()
    return client.post("/check-receipt", data={"lang": lang},
                       files={"file": (path.name, path.read_bytes(), mime)}).json()


@pytest.mark.parametrize("path,mime", FILES, ids=[p.name for p, _ in FILES])
def test_original_receipt_fields_and_honest_yellow(path, mime):
    j = _post(path, mime)
    f = j["fields"]
    assert j["level"] == "yellow", j.get("findings")
    assert j["no_qr"] is True
    assert not [x for x in j["findings"] if x.get("status") == "red"]
    assert f["amount"] == 50000 and f["amount_raw"] == "500 ₸"
    assert f["date"] == "2026-12-02" and f["time"] == "11:31"
    assert f["receipt_number"] == "QR18904898020"
    assert f["merchant"].startswith("ИП БАЛ")
    assert f["shop_name"] == "Магжан"
    assert f["seller_bin"] == "580318401489"
    assert f["buyer"].startswith("Бекн")
    assert f.get("payment_method", "").startswith("с Kaspi")
    assert "Жосалы" in f["address"]
    assert j["request_id"] and j["processing_ms"] >= 0


def test_original_receipt_kazakh_verdict():
    j = _post(*FILES[0], lang="kk")
    assert j["level"] == "yellow" and j["verdict_title"].startswith("Чек мәтін бойынша оқылды")


def test_rechecking_same_receipt_never_red():
    for _ in range(2):
        for p, mime in FILES:
            assert _post(p, mime)["level"] == "yellow"


def test_calibration_helpers():
    assert _hero_amount("5007") == 50000 and _hero_amount("500 7") == 50000
    assert _hero_amount("15 000 ₸") == 1500000
    assert _fix_payment("с Казр! бо!а") == "с Kaspi Gold" and _fix_payment("сКаврі бо!а") == "с Kaspi Gold"
    assert rs._ocr_like(50000, 500700) and not rs._ocr_like(50000, 920000)
