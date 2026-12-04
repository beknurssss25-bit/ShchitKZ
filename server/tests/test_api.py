from pathlib import Path

from fastapi.testclient import TestClient

from app.main import app
from app.phone import normalize_phone
from app.text_analyzer import analyze_text

client = TestClient(app)
SAMPLES = Path(__file__).parent.parent / "samples"


def test_normalize():
    assert normalize_phone("8 (701) 000-00-00") == "+77010000000"
    assert normalize_phone("+7 701 000 00 00") == "+77010000000"
    assert normalize_phone("7010000000") == "+77010000000"
    assert normalize_phone("abc") is None


def test_seeded_spam():
    r = client.get("/check-number", params={"phone": "8 000 000 00 01"}).json()
    assert r["is_spam"] and r["level"] == "red"


def test_report_threshold_independent():
    # через туннель: соединение от 127.0.0.1, IP клиента — в CF-Connecting-IP
    proxied = TestClient(app, client=("127.0.0.1", 50000))
    phone = "+7 000 555 00 99"
    for _ in range(3):  # один и тот же репортёр — считается один раз
        proxied.post("/report", json={"phone": phone, "reporter_id": "dev-a"}, headers={"CF-Connecting-IP": "203.0.113.1"})
    assert client.get("/check-number", params={"phone": phone}).json()["reports"] == 1
    proxied.post("/report", json={"phone": phone, "reporter_id": "dev-b"}, headers={"CF-Connecting-IP": "203.0.113.2"})
    r = proxied.post("/report", json={"phone": "8" + "0005550099", "reporter_id": "dev-c"},
                     headers={"CF-Connecting-IP": "203.0.113.3"}).json()
    assert r["reports"] == 3 and r["is_spam"]


def test_bad_phone():
    assert client.get("/check-number", params={"phone": "12"}).status_code == 400


def test_text_scam_ru():
    r = client.post("/check-text", json={"text": "Это служба безопасности банка, ваш счёт заблокирован. Назовите код из СМС"}).json()
    assert r["level"] == "red" and "sms_code" in r["categories"]


def test_text_scam_kk():
    r = analyze_text("Бұл банктің қауіпсіздік қызметі. Шотыңыз бұғатталды, СМС кодты айтыңыз", "kk")
    assert r["level"] == "red"
    assert any("банк" in x for x in r["reasons"])


def test_text_safe():
    assert client.post("/check-text", json={"text": "Привет, купи хлеб по дороге"}).json()["level"] == "green"


def test_relative():
    r = analyze_text("Мама, я попал в аварию, срочно переведи деньги")
    assert r["relative_claim"] and r["level"] == "red"


def test_drop():
    assert analyze_text("Подработка: сдай карту в аренду, 10% с каждого перевода")["level"] in ("yellow", "red")


def test_urls():
    def lvl(u):
        return client.post("/check-url", json={"url": u}).json()["level"]
    assert lvl("https://kaspi.kz") == "green"
    assert lvl("https://egov.kz/cms/ru") == "green"
    assert lvl("http://kaspi-bonus.xyz/login") == "red"
    assert lvl("https://kaspl.kz") == "red"
    assert lvl("https://xn--kspi-7ua.kz") in ("yellow", "red")
    assert lvl("http://185.22.1.4/egov") in ("yellow", "red")
    assert lvl("https://bit.ly/x") == "yellow"
    kk = client.post("/check-url", json={"url": "http://kaspi-bonus.xyz", "lang": "kk"}).json()
    assert kk["reasons"] == kk["reasons_kk"]


def test_analyze_audio_fallback():
    with open(SAMPLES / "scam_ru.wav", "rb") as f:
        r = client.post("/analyze-audio", files={"file": ("a.wav", f, "audio/wav")},
                        data={"session_id": "t1", "phone": "+70000000001"}).json()
    assert r["level"] == "red"  # номер из базы спама
    assert r["number"]["is_spam"]
    assert r["notes"]  # модели отключены — честная пометка


def test_analyze_audio_garbage():
    r = client.post("/analyze-audio", files={"file": ("a.wav", b"not audio", "audio/wav")})
    assert r.status_code == 400


def test_receipt_official_and_consistent():
    from app.receipt_checker import analyze_receipt
    text = "Чек № AB12CD34\n28.11.2026 14:05\nСумма 1 500 ₸\nПолучатель: Иван Иванов\nСтатус: Успешно"
    r = analyze_receipt(text, "https://kaspi.kz/pay?amount=1500&date=28.11.2026&receipt=AB12CD34")
    assert r["level"] == "green"
    assert r["official_url"].startswith("https://kaspi.kz")
    assert r["heuristic"] and not r["mismatch"]
    assert any("не подтверждение банка" in x or "банктің растауы емес" in x for x in r["reasons_ru"])


def test_receipt_lookalike_qr_is_red():
    from app.receipt_checker import analyze_receipt
    text = "Чек № AB12CD34\n28.11.2026\nСумма 1500 ₸\nПолучатель: Иван\nУспешно"
    r = analyze_receipt(text, "https://kaspi-pay.xyz/r?amount=1500")
    assert r["level"] == "red"
    assert r["official_url"] is None
    assert any(f["key"] == "qr_lookalike" for f in r["findings"])


def test_receipt_other_domain_is_red():
    from app.receipt_checker import analyze_receipt
    r = analyze_receipt("Сумма 100 ₸ 28.11.2026 Чек № 111111 Получатель: A Успешно",
                        "https://example.com/receipt")
    assert r["level"] == "red"
    assert any(f["key"] == "qr_other" for f in r["findings"])


def test_receipt_amount_mismatch_is_red():
    from app.receipt_checker import analyze_receipt
    text = "Чек № AB12CD34\n28.11.2026\nСумма 9 000 ₸\nПолучатель: Иван\nУспешно"
    r = analyze_receipt(text, "https://kaspi.kz/?amount=1500&date=28.11.2026&receipt=AB12CD34")
    assert r["level"] == "red" and r["mismatch"]
    assert any(f["key"] == "amt_mismatch" for f in r["findings"])


def test_receipt_date_mismatch_is_red():
    from app.receipt_checker import analyze_receipt
    text = "Чек № AB12CD34\n01.01.2020\nСумма 1500 ₸\nПолучатель: Иван\nУспешно"
    r = analyze_receipt(text, "https://kaspi.kz/?amount=1500&date=28.11.2026&receipt=AB12CD34")
    assert r["level"] == "red" and r["mismatch"]


def test_receipt_missing_qr_is_yellow():
    from app.receipt_checker import analyze_receipt
    text = "Чек № AB12CD34\n28.11.2026\nСумма 1500 ₸\nПолучатель: Иван\nУспешно"
    r = analyze_receipt(text, None)
    assert r["level"] == "yellow"
    assert any(f["key"] == "no_qr" for f in r["findings"])


def test_receipt_subdomain_is_official():
    from app.receipt_checker import analyze_receipt, is_official_kaspi
    assert is_official_kaspi("pay.kaspi.kz")
    assert not is_official_kaspi("kaspi.kz.evil.com")
    assert not is_official_kaspi("kaspi-kz.com")
    r = analyze_receipt(
        "Чек № AB12CD34\n28.11.2026\nСумма 1500 ₸\nПолучатель: Иван Иванов\nУспешно",
        "https://pay.kaspi.kz/app?amount=1500&date=28.11.2026&receipt=AB12CD34",
    )
    assert r["level"] == "green" and r["official_url"].startswith("https://pay.kaspi.kz")


def test_receipt_kk_reasons():
    from app.receipt_checker import analyze_receipt
    r = analyze_receipt("Чек № 111111\n28.11.2026\nСумма 100 ₸\nПолучатель: A\nУспешно", None, "kk")
    assert r["reasons"] == r["reasons_kk"]
    assert any("мәтін бойынша оқылды" in x for x in r["reasons"])


def test_check_url_kaspi_subdomain_and_share_like():
    # покрытие тех же случаев, что и в приложении: официальный чек-домен, подделка, шаринг
    assert client.post("/check-url", json={"url": "https://kaspi.kz/pay/some"}).json()["level"] == "green"
    assert client.post("/check-url", json={"url": "https://id.kaspi.kz/"}).json()["level"] == "green"
    assert client.post("/check-url", json={"url": "https://kaspi.kz.secure-verify.top/a"}).json()["level"] == "red"


def test_check_receipt_endpoint_with_qr_text():
    # Без картинки: анализируем переданный QR + пустой OCR (как «только QR»).
    r = client.post("/check-receipt", data={"qr_text": "https://kaspi.kz/pay", "lang": "ru"}).json()
    assert r["level"] in ("yellow", "green")
    assert r["official_url"].startswith("https://kaspi.kz")
    assert r["heuristic"]


def test_receipt_ocr_script_mix_is_not_mismatch():
    from app.receipt_checker import analyze_receipt
    # OCR часто читает латинские A/B/C/D как кириллицу и D как 0
    text = "Чек № АВ12С034\n28.11.2026\nСумма 1500 ₸\nПолучатель: Иван Иванов\nУспешно"
    r = analyze_receipt(text, "https://kaspi.kz/?amount=1500&date=28.11.2026&receipt=AB12CD34")
    assert r["level"] == "green" and not r["mismatch"]


def test_check_receipt_pdf_upload():
    from pathlib import Path
    pdf = Path(__file__).parent.parent / "samples" / "receipt_kaspi_sample.pdf"
    r = client.post(
        "/check-receipt",
        data={"lang": "ru"},
        files={"file": ("receipt.pdf", pdf.read_bytes(), "application/pdf")},
    ).json()
    assert r["file_kind"] == "pdf-text"
    f = r["fields"]
    assert f["amount"] == 414500
    assert f["recipient"] == "Нурлан Т."
    assert f["sender"] == "Сериков А. К."
    assert f["receipt_number"] == "123456789012345678"
    assert "27.11.2026" in (f.get("date_raw") or "")
