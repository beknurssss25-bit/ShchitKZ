"""2.4.6: /check-media (фото/видео — нейросеть или нет) и /check-voice-note (голосовые WhatsApp/Telegram)."""
import io
import os
from pathlib import Path

import pytest
from fastapi.testclient import TestClient

from app import audio_analyzer as aa
from app import main as m
from app import media_checker as mc
from app.main import app

client = TestClient(app)
FIX = Path(__file__).parent / "fixtures" / "media"
HF_CACHE = Path(os.environ.get("HF_HOME", "/workspace/shield_models/hf")) / "hub"
HAVE_MEDIA_MODELS = all((HF_CACHE / ("models--" + r.replace("/", "--"))).exists() for r in mc.IMAGE_MODELS)


def _post_media(name, ctype="image/jpeg", lang="ru"):
    m._rl.clear()
    return client.post("/check-media", data={"lang": lang},
                       files={"file": (name, io.BytesIO((FIX / name).read_bytes()), ctype)})


# ---------- без моделей (как на запасном сервере) ----------

def test_sniff_kind():
    assert mc.sniff_kind((FIX / "ai_c2pa_portrait.jpg").read_bytes()) == "image"
    assert mc.sniff_kind((FIX / "ai_video.mp4").read_bytes()) == "video"
    assert mc.sniff_kind(b"\x89PNG\r\n\x1a\n" + b"0" * 20) == "image"
    assert mc.sniff_kind(b"hello", "x.txt", "text/plain") == "unknown"


def test_c2pa_ai_metadata_detected_without_model(monkeypatch):
    monkeypatch.setattr(mc, "MEDIA_DISABLED", True)
    r = _post_media("ai_c2pa_portrait.jpg")
    assert r.status_code == 200, r.text
    j = r.json()
    assert j["metadata"]["c2pa"] and j["metadata"]["c2pa_ai"]
    assert j["metadata"]["software"] == "Grok Imagine"
    assert j["level"] == "red" and j["score"] >= 90
    assert any("C2PA" in x for x in j["reasons_ru"]) and any("C2PA" in x for x in j["reasons_kk"])
    assert "оценка" in j["disclaimer_ru"] and j["disclaimer_kk"]


def test_no_model_no_meta_says_only_main_server(monkeypatch):
    monkeypatch.setattr(mc, "MEDIA_DISABLED", True)
    j = _post_media("real_photo_oxford.jpg").json()
    assert j["only_main_server"] is True and j["model_available"] is False
    assert "основном сервере" in j["message_ru"] and j["message_kk"]
    assert j["level"] != "red"


def test_ai_tool_in_png_text_chunk(monkeypatch):
    from PIL import Image, PngImagePlugin
    monkeypatch.setattr(mc, "MEDIA_DISABLED", True)
    meta = PngImagePlugin.PngInfo()
    meta.add_text("parameters", "a cat, Steps: 20, Sampler: Euler a, Model: sd_xl_base_1.0")
    b = io.BytesIO()
    Image.new("RGB", (64, 64), (120, 130, 140)).save(b, "PNG", pnginfo=meta)
    m._rl.clear()
    j = client.post("/check-media", files={"file": ("x.png", io.BytesIO(b.getvalue()), "image/png")}).json()
    assert j["metadata"]["ai_tool"] and j["level"] == "red"


def test_camera_exif_is_reported(monkeypatch):
    from PIL import Image
    monkeypatch.setattr(mc, "MEDIA_DISABLED", True)
    im = Image.new("RGB", (64, 64), (10, 200, 30))
    ex = im.getexif()
    ex[271], ex[272] = "samsung", "SM-S931B"
    b = io.BytesIO()
    im.save(b, "JPEG", exif=ex.tobytes())
    m._rl.clear()
    j = client.post("/check-media", files={"file": ("cam.jpg", io.BytesIO(b.getvalue()), "image/jpeg")}).json()
    assert j["metadata"]["camera"] == "samsung SM-S931B"
    assert any("камеры" in x for x in j["reasons_ru"])


def test_missing_exif_hint_ru_kk(monkeypatch):
    monkeypatch.setattr(mc, "MEDIA_DISABLED", True)
    j = _post_media("ai_nometa_cafe.jpg", lang="kk").json()
    assert any("EXIF" in x for x in j["reasons_ru"]) and any("EXIF" in x for x in j["reasons_kk"])
    assert j["reasons"] == j["reasons_kk"]


def test_not_media_rejected_400():
    m._rl.clear()
    r = client.post("/check-media", files={"file": ("a.txt", io.BytesIO(b"just text, not a picture"), "text/plain")})
    assert r.status_code == 400 and "фото" in r.json()["detail"]


def test_broken_image_rejected_400():
    m._rl.clear()
    r = client.post("/check-media", files={"file": ("a.jpg", io.BytesIO(b"\xff\xd8\xff\xe0" + b"0" * 100), "image/jpeg")})
    assert r.status_code == 400


def test_media_too_large_413():
    m._rl.clear()
    big = b"\xff\xd8\xff\xe0" + b"0" * (mc.MAX_IMAGE + 10)
    r = client.post("/check-media", files={"file": ("big.jpg", io.BytesIO(big), "image/jpeg")})
    assert r.status_code == 413


def test_video_without_model_returns_metadata_only(monkeypatch):
    monkeypatch.setattr(mc, "MEDIA_DISABLED", True)
    j = _post_media("ai_video.mp4", "video/mp4").json()
    assert j["kind"] == "video" and j["only_main_server"] is True
    assert j["level"] != "red"


def test_media_rate_limited_and_busy(monkeypatch):
    monkeypatch.setitem(m.RATE_LIMITS, "/check-media", 2)
    m._rl.clear()
    c = TestClient(app, client=("127.0.0.1", 50000))
    h = {"CF-Connecting-IP": "198.51.100.90"}
    codes = [c.post("/check-media", headers=h, files={"file": ("a.txt", io.BytesIO(b"x"), "text/plain")}).status_code
             for _ in range(3)]
    assert codes[-1] == 429
    monkeypatch.setitem(m.HEAVY_LIMITS, "/check-media", 0)
    monkeypatch.setattr(m, "BUSY_WAIT", 0.05)
    m._heavy.pop("/check-media", None)
    m._rl.clear()
    r = client.post("/check-media", files={"file": ("a.txt", io.BytesIO(b"x"), "text/plain")})
    assert r.status_code == 503
    m._heavy.pop("/check-media", None)


def test_extract_frames_count():
    frames, dur = mc.extract_frames(str(FIX / "real_video.mp4"), n=12)
    assert 8 <= len(frames) <= 12 and dur == pytest.approx(4.0, abs=0.5)


# ---------- с моделями (локальный кэш Hugging Face) ----------
needs_models = pytest.mark.skipif(not HAVE_MEDIA_MODELS, reason="нет локальных моделей фото")


@pytest.fixture
def models_on(monkeypatch):
    monkeypatch.setattr(mc, "MEDIA_DISABLED", False)
    if mc._model_error:
        monkeypatch.setattr(mc, "_model_error", None)
    yield


@needs_models
@pytest.mark.parametrize("name", ["ai_nometa_cafe.jpg", "ai_nometa_elderly.jpg"])
def test_model_flags_ai_image_without_metadata(models_on, name):
    j = _post_media(name).json()
    assert j["model_available"] and j["ai_probability"] >= 0.65 and j["level"] == "red", j


@needs_models
@pytest.mark.parametrize("name", ["real_photo_oxford.jpg", "real_photo_almaty.jpg"])
def test_model_keeps_real_photo_green(models_on, name):
    j = _post_media(name).json()
    assert j["model_available"] and j["ai_probability"] < 0.35 and j["level"] == "green", j


@needs_models
def test_model_video_ai_vs_real(models_on):
    ai = _post_media("ai_video.mp4", "video/mp4").json()
    real = _post_media("real_video.mp4", "video/mp4").json()
    assert ai["frames_checked"] >= 8 and real["frames_checked"] >= 8
    assert ai["level"] == "red" and real["level"] == "green", (ai["score"], real["score"])


# ---------- голосовое сообщение ----------
VOICE_FILES = [("voice_whatsapp.opus", "audio/ogg"), ("voice_whatsapp.ogg", "audio/ogg"),
               ("voice_telegram.oga", "audio/ogg"), ("voice_note.m4a", "audio/mp4"), ("voice_note.mp3", "audio/mpeg")]


@pytest.mark.parametrize("name,ctype", VOICE_FILES)
def test_voice_note_formats_convert(name, ctype):
    wav = m._voice_to_wav((FIX / name).read_bytes(), name)
    assert wav[:4] == b"RIFF" and len(wav) > 16000 * 2 * 5  # > 5 с


def test_voice_note_only_main_server_when_models_off(monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", True)  # режим запасного сервера
    m._rl.clear()
    j = client.post("/check-voice-note", files={"file": ("v.opus", io.BytesIO((FIX / "voice_whatsapp.opus").read_bytes()),
                                                           "audio/ogg")}).json()
    assert j["available"] is False and j["only_main_server"] and "основном сервере" in j["message_ru"]
    assert j["duration_sec"] > 5


def test_voice_note_uses_existing_analyze_audio_pipeline(monkeypatch):
    """Подменяем только модели (не код): проверяем, что голосовое идёт через обработчик /analyze-audio."""
    calls = []
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)
    monkeypatch.setattr(aa, "deepfake_probability", lambda audio: calls.append(len(audio)) or 0.91)
    monkeypatch.setattr(aa, "transcribe", lambda audio, language=None: (
        "Здравствуйте, это служба безопасности банка, ваша карта заблокирована, назовите код из СМС", "ru"))
    m._rl.clear()
    r = client.post("/check-voice-note", data={"lang": "ru"},
                    files={"file": ("PTT-20261203-WA0001.opus", io.BytesIO((FIX / "voice_whatsapp.opus").read_bytes()),
                                    "audio/ogg")})
    assert r.status_code == 200, r.text
    j = r.json()
    assert calls and calls[0] > 16000 * 5
    assert j["available"] and j["level"] == "red" and j["risk"] >= 60
    assert j["voice_fake_score"] == 91
    cats = {p["category"] for p in j["matched_phrases"]}
    assert {"sms_code", "authority", "blocked"} <= cats
    assert "код" in j["transcript"]
    assert any("ИИ" in x for x in j["reasons_ru"])
    assert not any(k.startswith("vn-") for k in m._sessions)  # временная сессия убрана


def test_voice_note_bad_file_400(monkeypatch):
    monkeypatch.setattr(aa, "DISABLE_MODELS", False)  # на основном сервере битый файл — 400 до запуска моделей
    m._rl.clear()
    r = client.post("/check-voice-note", files={"file": ("v.ogg", io.BytesIO(b"OggS" + b"\x00" * 200), "audio/ogg")})
    assert r.status_code == 400 and "голосовое" in r.json()["detail"]


def test_voice_note_too_large_413():
    m._rl.clear()
    r = client.post("/check-voice-note", files={"file": ("v.ogg", io.BytesIO(b"0" * (m.MAX_VOICE_NOTE + 10)), "audio/ogg")})
    assert r.status_code == 413


def test_voice_note_shares_whisper_queue(monkeypatch):
    monkeypatch.setitem(m.HEAVY_LIMITS, "/analyze-audio", 0)
    monkeypatch.setattr(m, "BUSY_WAIT", 0.05)
    m._heavy.pop("/analyze-audio", None)
    m._rl.clear()
    r = client.post("/check-voice-note", files={"file": ("v.opus", io.BytesIO(b"x"), "audio/ogg")})
    assert r.status_code == 503 and "занят" in r.json()["detail"]
    m._heavy.pop("/analyze-audio", None)


def test_health_reports_features():
    j = client.get("/health").json()
    assert "features" in j and "check_media" in j["features"] and "voice_note" in j["features"]


def test_no_model_no_meta_is_unknown_not_green():
    j = mc.build_result(None, {}, "image")
    assert j["level"] == "unknown" and j["score"] is None and "risk" not in j
    assert "нейросетью" in j["verdict_ru"] and j["verdict_kk"]
    j2 = mc.build_result(None, {"c2pa_ai": True, "software": "X"}, "image")
    assert j2["level"] == "red" and j2["risk"] >= 95
