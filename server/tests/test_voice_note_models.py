"""Голосовое через настоящие модели (Whisper + детектор голоса). RUN_MODELS=1 DISABLE_MODELS=0 pytest ..."""
import io
import os
from pathlib import Path

import pytest

pytestmark = pytest.mark.skipif(os.environ.get("RUN_MODELS") != "1", reason="RUN_MODELS=1 для запуска")

FIX = Path(__file__).parent / "fixtures" / "media"


@pytest.mark.parametrize("name", ["voice_whatsapp.opus", "voice_telegram.oga", "voice_note.m4a"])
def test_real_voice_note_scam_detected(name):
    from fastapi.testclient import TestClient
    from app import main as m
    m._rl.clear()
    c = TestClient(m.app)
    r = c.post("/check-voice-note", data={"lang": "ru"},
               files={"file": (name, io.BytesIO((FIX / name).read_bytes()), "audio/ogg")})
    assert r.status_code == 200, r.text
    j = r.json()
    assert j["available"] and j["transcript"]
    assert j["matched_phrases"], j["transcript"]
    assert j["level"] in ("yellow", "red")
    assert j["voice_fake_score"] is None or 0 <= j["voice_fake_score"] <= 100
