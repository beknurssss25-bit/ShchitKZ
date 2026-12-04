"""2.5.0 /voice-live/score: кусок звука во время разговора. Модели в тестах отключены, детектор подменяется."""
import io
import os
from pathlib import Path

import numpy as np
import pytest
import soundfile as sf
from fastapi.testclient import TestClient

from app import audio_analyzer as aa
from app import main as m
from app import voice_live as vl

SAMPLES = Path(__file__).parent.parent / "samples"


def wav_bytes(audio: np.ndarray, sr: int = 16000) -> bytes:
    b = io.BytesIO()
    sf.write(b, audio, sr, format="WAV", subtype="PCM_16")
    return b.getvalue()


def tone(sec: float, amp: float = 0.1, sr: int = 16000) -> np.ndarray:
    t = np.arange(int(sec * sr)) / sr
    return (amp * np.sin(2 * np.pi * 220 * t) * (1 + 0.5 * np.sin(2 * np.pi * 3 * t))).astype("float32")


@pytest.fixture()
def client():
    m._rl.clear()
    vl._sem = None
    return TestClient(m.app)


def post(c, data: bytes, lang="ru"):
    return c.post("/voice-live/score", data={"lang": lang}, files={"file": ("c.wav", io.BytesIO(data), "audio/wav")})


def test_models_disabled_is_graceful(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", True)
    r = post(client, wav_bytes(tone(3.5)))
    assert r.status_code == 200
    j = r.json()
    assert j["available"] is False and j["only_main_server"] is True and j["level"] == "unknown"
    assert "основном сервере" in j["message"]
    assert "негізгі" in post(client, wav_bytes(tone(3.5)), "kk").json()["message"]


def test_silence_is_not_scored(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    called = []
    monkeypatch.setattr(aa, "deepfake_probability", lambda a: called.append(1) or 0.99)
    j = post(client, wav_bytes(np.zeros(16000 * 4, dtype="float32"))).json()
    assert j["scored"] is False and j["reason"] == "too_quiet" and j["rms"] == 0
    assert not called, "тишину нельзя отдавать детектору"


def test_too_short_not_scored(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    monkeypatch.setattr(aa, "deepfake_probability", lambda a: 0.9)
    assert post(client, wav_bytes(tone(0.6))).json()["reason"] == "too_short"


@pytest.mark.parametrize("p,level", [(0.05, "real"), (0.30, "real"), (0.5, "unsure"), (0.70, "ai"), (0.97, "ai")])
def test_levels(client, monkeypatch, p, level):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    monkeypatch.setattr(aa, "deepfake_probability", lambda a: p)
    j = post(client, wav_bytes(tone(3.5))).json()
    assert j["scored"] is True and j["level"] == level and j["fake_score"] == int(round(p * 100))
    assert j["disclaimer"] == "probabilistic"


def test_model_missing_reports_unavailable(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    monkeypatch.setattr(aa, "deepfake_probability", lambda a: None)
    j = post(client, wav_bytes(tone(3.5))).json()
    assert j["available"] is False and j["reason"] == "model_unavailable" and j["level"] == "unknown"


def test_bad_inputs(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    assert post(client, b"not a wav at all").status_code == 400
    assert post(client, b"").status_code == 400
    assert post(client, wav_bytes(tone(13))).status_code == 413
    assert post(client, b"0" * (vl.MAX_BYTES + 10)).status_code in (413, 400)


def test_resamples_other_rates(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    seen = []
    monkeypatch.setattr(aa, "deepfake_probability", lambda a: seen.append(len(a)) or 0.1)
    assert post(client, wav_bytes(tone(3, sr=8000), 8000)).json()["scored"] is True
    assert abs(seen[0] - 48000) < 5


def test_rate_limit(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", True)
    monkeypatch.setattr(vl, "RATE_PER_MIN", 3)
    codes = [post(client, wav_bytes(tone(3.5))).status_code for _ in range(5)]
    assert codes[:3] == [200, 200, 200] and codes[3] == 429


def test_nothing_written_to_disk(client, monkeypatch, tmp_path):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    monkeypatch.setattr(aa, "deepfake_probability", lambda a: 0.2)
    import tempfile
    before = set(os.listdir(tempfile.gettempdir()))
    post(client, wav_bytes(tone(3.5)))
    new = [f for f in set(os.listdir(tempfile.gettempdir())) - before if f.endswith((".wav", ".bin", ".ogg"))]
    assert not new


def test_existing_routes_untouched():
    paths = {getattr(r, "path", None) for r in m.app.router.routes}
    assert {"/analyze-audio", "/check-voice-note", "/voice-live/score", "/health"} <= paths


@pytest.mark.skipif(os.environ.get("RUN_MODELS") != "1", reason="RUN_MODELS=1 для настоящей модели")
def test_real_model_smoke(client, monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    a, sr = sf.read(SAMPLES / "normal_ru.wav", dtype="float32")
    j = post(client, wav_bytes(a[: 16000 * 4])).json()
    assert j["scored"] is True and 0 <= j["fake_score"] <= 100
