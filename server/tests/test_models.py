"""Интеграционный тест с настоящими моделями (медленно). Запуск: RUN_MODELS=1 pytest tests/test_models.py"""
import os
from pathlib import Path

import pytest

pytestmark = pytest.mark.skipif(os.environ.get("RUN_MODELS") != "1", reason="RUN_MODELS=1 для запуска")


def test_real_models():
    os.environ["DISABLE_MODELS"] = "0"
    import importlib
    from app import audio_analyzer as aa
    importlib.reload(aa)
    audio = aa.load_audio((Path(__file__).parent.parent / "samples" / "scam_ru.wav").read_bytes())
    p = aa.deepfake_probability(audio)
    assert p is not None and 0 <= p <= 1
    text, lang = aa.transcribe(audio)
    assert "код" in text.lower()
