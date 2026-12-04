"""2.5.4: «этот чек уже проверяли» — только проверки с ДРУГИХ устройств; чистый чек без QR — жёлтый, риск ~30."""
import pathlib

from fastapi.testclient import TestClient

from app.main import app

client = TestClient(app)
FIX = pathlib.Path(__file__).parent / "fixtures"
PDF = pathlib.Path(__file__).parent.parent.parent / "android/app/src/test/resources/receipts/receipt_original.pdf"


def _post(path: pathlib.Path, mime: str, cid: str | None):
    data = {"lang": "ru"}
    if cid:
        data["client_id"] = cid
    return client.post("/check-receipt", data=data, files={"file": (path.name, path.read_bytes(), mime)}).json()


def _keys(r):
    return {f["key"] for f in r.get("findings", [])}


def test_same_device_recheck_has_no_dup_warning():
    cid = "dev-A-recheck"
    a = _post(FIX / "receipt_original.png", "image/png", cid)
    b = _post(FIX / "receipt_original.png", "image/png", cid)
    c = _post(FIX / "receipt_original.png", "image/png", cid)
    for r in (a, b, c):
        assert "dup_seen" not in _keys(r) and not r["receipt_db"]["seen_before"]
    assert a["level"] == b["level"] == c["level"] and a["risk"] == b["risk"] == c["risk"]


def test_other_device_gets_dup_warning_without_extra_risk():
    a = _post(FIX / "receipt_original.png", "image/png", "dev-owner")
    b = _post(FIX / "receipt_original.png", "image/png", "dev-shop")
    assert "dup_seen" in _keys(b) and b["receipt_db"]["seen_before"]
    assert b["level"] == a["level"] and b["risk"] == a["risk"]
    # владелец снова — о себе предупреждения нет? (есть другой клиент => предупреждение про «других» остаётся)
    c = _post(FIX / "receipt_original.png", "image/png", "dev-owner")
    assert c["risk"] == a["risk"]


def test_no_client_id_same_ip_is_same_client():
    import io, sys
    sys.path.insert(0, str(pathlib.Path(__file__).parent))
    import receipt_synth as S
    img = S.to_bytes(S.transfer("ru", number="661234500123", amount="12 000"))
    def post():
        return client.post("/check-receipt", data={"lang": "ru"}, files={"file": ("r.png", img, "image/png")}).json()
    a, b = post(), post()
    assert "dup_seen" not in _keys(b) and not b["receipt_db"]["seen_before"]
    assert a["risk"] == b["risk"]


def test_original_receipt_clean_noqr_is_calm_yellow():
    for path, mime in ((FIX / "receipt_original.png", "image/png"), (FIX / "receipt_original_photo1.jpg", "image/jpeg")):
        r = _post(path, mime, "dev-calm-" + path.name)
        assert r["level"] == "yellow" and r["no_qr"]
        assert r["clean_noqr"] is True and r["risk"] == 30, (path.name, r["risk"], _keys(r))


def test_original_pdf_clean_noqr():
    if not PDF.exists():
        return
    r = _post(PDF, "application/pdf", "dev-pdf-calm")
    assert r["level"] == "yellow" and r["clean_noqr"] is True and r["risk"] == 30
