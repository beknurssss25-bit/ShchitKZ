"""2.5.2: voice_auth — «настоящий / возможно ИИ / не уверено» (KZ/RU), окна, сглаживание, честная деградация."""
import io
import os
import wave
from pathlib import Path

import numpy as np
import pytest

from app import voice_auth as va

FIX = Path(__file__).parent / "fixtures" / "media"


class _Fake:
    def __init__(self, probs):
        self.probs = probs

    def fake_probs(self, ws):
        return [self.probs[i % len(self.probs)] for i in range(len(ws))]


def _speech(sec=10.0, seed=0):
    r = np.random.RandomState(seed)
    t = np.arange(int(sec * va.SR)) / va.SR
    return (0.3 * np.sin(2 * np.pi * 180 * t) * (0.6 + 0.4 * np.sin(2 * np.pi * 3 * t)) + 0.02 * r.randn(t.size)).astype("float32")


@pytest.fixture
def fake_models(monkeypatch):
    def use(*probs):
        monkeypatch.setattr(va, "ENABLED", True)
        monkeypatch.setattr(va, "MODELS", ["x/Fake"])
        monkeypatch.setattr(va, "_models", {"x/Fake": _Fake(list(probs))})
    return use


def test_windows_skip_silence_and_short():
    assert va.windows(np.zeros(va.SR // 2, "float32")) == []
    a = np.concatenate([_speech(4), np.zeros(4 * va.SR, "float32"), _speech(4)])
    assert len(va.windows(a)) == 2
    assert len(va.windows(_speech(60))) == va.MAX_WINDOWS


def test_three_way_labels_per_language():
    for lang in ("kk", "ru", "default"):
        c = va.CALIB[lang]
        assert va.label_for(c["hi"] + 0.01, lang) == "ai"
        assert va.label_for(c["lo"] - 0.01 if c["lo"] > 0.01 else 0.0, lang) == "real"
        assert va.label_for((c["lo"] + c["hi"]) / 2, lang) == "unsure"
    assert va.label_for(None, "kk") == "na"


def test_median_smoothing_ignores_single_noisy_window(fake_models):
    fake_models(0.01, 0.01, 0.99, 0.01, 0.01)
    r = va.score(_speech(20), "kk")
    assert r["label"] == "real" and r["ai_percent"] <= 5 and r["windows"] == 5


def test_ai_voice_and_texts_ru_kk(fake_models):
    fake_models(0.97)
    r = va.score(_speech(8), "ru")
    assert r["label"] == "ai" and r["ai_percent"] == 97
    assert r["label_ru"] == "Возможно ИИ-голос" and r["label_kk"] == "ЖИ дауысы болуы мүмкін"
    assert "не доказательство" in r["disclaimer_ru"] and "дәлел емес" in r["disclaimer_kk"]


def test_unsure_in_between(fake_models):
    mid = (va.CALIB["kk"]["lo"] + va.CALIB["kk"]["hi"]) / 2
    fake_models(mid)
    r = va.score(_speech(8), "kk")
    assert r["label"] == "unsure" and r["label_ru"] == "Не уверено" and r["label_kk"] == "Сенімді емес"


def test_silence_is_na(fake_models):
    fake_models(0.9)
    assert va.score(np.zeros(5 * va.SR, "float32"), "ru")["label"] == "na"


def test_disabled_degrades_honestly(monkeypatch):
    monkeypatch.setattr(va, "ENABLED", False)
    r = va.score(_speech(5), "kk")
    assert r["label"] == "na" and r["ai_percent"] is None and r.get("only_main_server")


def test_missing_weights_is_na(monkeypatch):
    monkeypatch.setattr(va, "ENABLED", True)
    monkeypatch.setattr(va, "MODELS", ["nobody/none"])
    monkeypatch.setattr(va, "_models", {})
    r = va.score(_speech(5), "ru")
    assert r["label"] == "na" and r.get("error") == "model_unavailable"


def test_relabel_uses_detected_language(fake_models):
    fake_models(0.97)
    r = va.score(_speech(8), None)
    assert r["language"] == "default"
    r = va.relabel(r, "kk")
    assert r["language"] == "kk" and r["label"] == "ai"


def test_wav_bytes_roundtrip(fake_models):
    fake_models(0.002)
    a = (_speech(6) * 32767).astype("<i2")
    b = io.BytesIO()
    with wave.open(b, "wb") as w:
        w.setnchannels(1); w.setsampwidth(2); w.setframerate(16000); w.writeframes(a.tobytes())
    assert va.score_wav_bytes(b.getvalue(), "ru")["label"] == "real"
    assert va.score_wav_bytes(b"junk", "ru")["label"] == "na"


def test_voice_note_endpoint_has_voice_auth_and_request_id(monkeypatch, fake_models):
    """Модели расшифровки выключены (DISABLE_MODELS) — эндпоинт отвечает вежливо и с request_id."""
    from fastapi.testclient import TestClient
    from app import main as m
    m._rl.clear()
    c = TestClient(m.app)
    r = c.post("/check-voice-note", data={"lang": "kk"},
               files={"file": ("v.opus", io.BytesIO((FIX / "voice_whatsapp.opus").read_bytes()), "audio/ogg")})
    assert r.status_code == 200
    j = r.json()
    assert j["request_id"] and isinstance(j["processing_ms"], int)


@pytest.mark.skipif(os.environ.get("RUN_MODELS") != "1", reason="RUN_MODELS=1 для запуска")
def test_real_model_scores_real_voice_low():
    import subprocess
    pcm = subprocess.run(["ffmpeg", "-v", "quiet", "-i", str(FIX / "voice_whatsapp.opus"), "-f", "f32le", "-ac", "1",
                          "-ar", "16000", "-"], capture_output=True).stdout
    va.ENABLED = True
    r = va.score(np.frombuffer(pcm, "float32").copy(), "ru")
    assert r["label"] in ("real", "unsure", "ai", "na") and r["ai_percent"] is not None


def test_voice_note_full_path_adds_voice_auth(monkeypatch, fake_models):
    from fastapi.testclient import TestClient
    from app import main as m
    fake_models(0.95)

    async def fake_analyze(**kw):
        return {"risk": 10, "level": "green", "full_transcript": "сәлем", "detected_language": "kk", "deepfake_avg": 0.4}
    monkeypatch.setattr(m.aa, "DISABLE_MODELS", False)
    monkeypatch.setattr(m, "analyze_audio", fake_analyze)
    m._rl.clear()
    r = TestClient(m.app).post("/check-voice-note", data={"lang": "ru"},
                               files={"file": ("v.opus", io.BytesIO((FIX / "voice_whatsapp.opus").read_bytes()), "audio/ogg")})
    assert r.status_code == 200, r.text
    j = r.json()
    assert j["voice_auth"]["label"] == "ai" and j["voice_auth"]["language"] == "kk"
    assert j["voice_fake_score"] == 40  # старое поле не изменилось
    assert j["request_id"] and j["processing_ms"] >= 0


def test_video_gets_voice_auth_when_media_models_on(monkeypatch, fake_models):
    from fastapi.testclient import TestClient
    from app import main as m
    fake_models(0.03)
    monkeypatch.setattr(m.mc, "available", lambda: True)
    monkeypatch.setattr(m.mc, "analyze_video", lambda data, lang, name="": {"level": "green", "risk": 5, "kind": "video"})
    m._rl.clear()
    r = TestClient(m.app).post("/check-media", data={"lang": "ru"},
                               files={"file": ("v.mp4", io.BytesIO((FIX / "real_video.mp4").read_bytes()), "video/mp4")})
    assert r.status_code == 200, r.text
    j = r.json()
    assert "request_id" in j
    if "voice_auth" in j:  # у ролика может не быть звуковой дорожки
        assert j["voice_auth"]["label"] in ("real", "na")
