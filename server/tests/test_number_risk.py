"""Те же примеры, что и NumberRiskTest.kt — классификатор на сервере должен совпадать."""
import time

from app.number_risk import assess


def test_confident_spam_russian_mobile_at_night():
    r = assess("+79166418502", in_contacts=False, hour=2)
    assert r["score"] == 90 and r["band"] == "high" and r["confident"]
    assert any("9XX" in x for x in r["reasons_ru"])
    assert any("ночное" in x for x in r["reasons_ru"])


def test_confident_spam_satellite():
    r = assess("+870641850221", in_contacts=False, hour=14)
    assert r["score"] == 93 and r["confident"] and r["band"] == "high"
    assert any("Спутниковый" in x or "премиум" in x for x in r["reasons_ru"])


def test_confident_safe_known_contact():
    r = assess("+77016418502", in_contacts=True, hour=14, reports=0)
    assert r["score"] == 0 and r["band"] == "low" and r["confident"]
    assert any("нумерации" in x for x in r["reasons_ru"])


def test_uncertain_ordinary_kz_mobile():
    r = assess("+77016418502", in_contacts=False, hour=14)
    assert r["score"] == 28 and r["band"] == "mid" and not r["confident"]


def test_voip_751():
    r = assess("+77516418502", in_contacts=False, hour=14)
    assert r["score"] == 73 and r["confident"]
    assert any("VoIP" in x for x in r["reasons_ru"])


def test_unassigned_703():
    r = assess("+77036418502", in_contacts=False, hour=14)
    assert r["score"] == 73 and any("703" in x for x in r["reasons_ru"])


def test_almaty_landline():
    r = assess("+77276418502", in_contacts=False, hour=14)
    assert r["score"] == 43 and not r["confident"]
    assert any("городской" in x for x in r["reasons_ru"])


def test_reports_raise_score():
    base = assess("+77016418502", in_contacts=False, hour=14)
    spam = assess("+77016418502", in_contacts=False, hour=14, reports=3, report_threshold=3)
    assert spam["score"] >= 70 and spam["score"] > base["score"]


def test_check_number_includes_risk():
    from fastapi.testclient import TestClient
    from app.main import app
    client = TestClient(app)
    r = client.get("/check-number", params={"phone": "+77016418502"}).json()
    assert "risk" in r
    assert r["risk"]["estimate"] is True
    assert r["risk"]["score"] == assess("+77016418502", reports=r["reports"], report_threshold=r["threshold"])["score"]
    assert 0 <= r["risk"]["score"] <= 100


def test_classifier_latency():
    # прогрев
    for _ in range(50):
        assess("+77016418502", hour=14)
    samples = []
    nums = ["+77016418502", "+79166418502", "+870641850221"]
    for i in range(3000):
        t0 = time.perf_counter()
        assess(nums[i % 3], in_contacts=(i % 5 == 0), hour=14)
        samples.append((time.perf_counter() - t0) * 1000)
    avg, mx = sum(samples) / len(samples), max(samples)
    print(f"number_risk latency: avg={avg:.3f} ms, max={mx:.3f} ms, n={len(samples)}")
    assert mx < 50
    assert avg < 5
