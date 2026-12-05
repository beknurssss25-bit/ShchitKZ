"""Анализ аудио: wav2vec2-детектор синтетического голоса (mo-thecreator/Deepfake-audio-detection) + Whisper + анализ текста.

Модели загружаются лениво. Если модель не скачалась/не загрузилась — сервер
продолжает работать (graceful fallback), а в ответе это честно указано.
"""
import io
import logging
import os
import subprocess
import tempfile
import threading

import numpy as np

log = logging.getLogger("shield.audio")

DEEPFAKE_MODEL = os.environ.get("DEEPFAKE_MODEL", "mo-thecreator/Deepfake-audio-detection")
WHISPER_MODEL = os.environ.get("WHISPER_MODEL", "base")  # tiny / base / small
# 2.5.12: для казахского base слишком слаб — отдельная модель (лениво). При сбое загрузки остаёмся на base.
WHISPER_MODEL_KK = os.environ.get("WHISPER_MODEL_KK", "medium")  # small быстрее (~1.3 с на 5 с звука), medium точнее (~3.3 с)
KK_RU_SWITCH_PROB = float(os.environ.get("KK_RU_SWITCH_PROB", "0.8"))
DISABLE_MODELS = os.environ.get("DISABLE_MODELS", "0") == "1"
SR = 16000

_lock = threading.Lock()
_infer_lock = threading.Lock()  # faster-whisper/transformers не потокобезопасны
_df_pipe = None
_df_error: str | None = None
_whisper = None
_wh_error: str | None = None
_whisper_kk = None
_wh_kk_error: str | None = None


def load_audio(data: bytes) -> np.ndarray:
    """Байты (WAV/OGG/MP3/M4A...) -> mono float32 16 кГц."""
    try:
        import soundfile as sf
        audio, sr = sf.read(io.BytesIO(data), dtype="float32", always_2d=True)
        audio = audio.mean(axis=1)
        if sr != SR:
            n = int(len(audio) * SR / sr)
            audio = np.interp(np.linspace(0, len(audio), n, endpoint=False), np.arange(len(audio)), audio).astype("float32")
        return audio
    except Exception:
        pass
    # запасной путь через ffmpeg (OGG/Opus из WhatsApp/Telegram, m4a и т.д.)
    with tempfile.NamedTemporaryFile(suffix=".bin") as f:
        f.write(data); f.flush()
        out = subprocess.run(["ffmpeg", "-v", "quiet", "-i", f.name, "-f", "f32le", "-ac", "1", "-ar", str(SR), "-"],
                             capture_output=True, check=True).stdout
    return np.frombuffer(out, dtype="float32").copy()


def _get_deepfake():
    global _df_pipe, _df_error
    if DISABLE_MODELS:
        _df_error = "модели отключены (DISABLE_MODELS=1)"
        return None
    with _lock:
        if _df_pipe is None and _df_error is None:
            try:
                from transformers import pipeline
                _df_pipe = pipeline("audio-classification", model=DEEPFAKE_MODEL, device=-1)
                log.info("deepfake model loaded: %s", DEEPFAKE_MODEL)
            except Exception as e:  # нет сети / нет места / несовместимая версия
                _df_error = f"детектор голоса недоступен: {type(e).__name__}"
                log.exception("deepfake model load failed")
    return _df_pipe


def _get_whisper():
    global _whisper, _wh_error
    if DISABLE_MODELS:
        _wh_error = "модели отключены (DISABLE_MODELS=1)"
        return None
    with _lock:
        if _whisper is None and _wh_error is None:
            try:
                from faster_whisper import WhisperModel
                _whisper = WhisperModel(WHISPER_MODEL, device="cpu", compute_type="int8",
                                        download_root=os.environ.get("WHISPER_DIR"))
                log.info("whisper loaded: %s", WHISPER_MODEL)
            except Exception as e:
                _wh_error = f"распознавание речи недоступно: {type(e).__name__}"
                log.exception("whisper load failed")
    return _whisper


def _get_whisper_kk():
    """Казахская модель (faster-whisper medium по умолчанию, small через WHISPER_MODEL_KK=small). None — не загрузилась: вызывающий берёт base."""
    global _whisper_kk, _wh_kk_error
    if DISABLE_MODELS:
        return None
    with _lock:
        if _whisper_kk is None and _wh_kk_error is None:
            try:
                from faster_whisper import WhisperModel
                _whisper_kk = WhisperModel(WHISPER_MODEL_KK, device="cpu", compute_type="int8",
                                           download_root=os.environ.get("WHISPER_DIR"))
                log.info("whisper (kk) loaded: %s", WHISPER_MODEL_KK)
            except Exception as e:
                _wh_kk_error = f"казахская модель недоступна, используется {WHISPER_MODEL}: {type(e).__name__}"
                log.exception("whisper kk load failed")
    return _whisper_kk


def deepfake_probability(audio: np.ndarray) -> float | None:
    """Вероятность (0..1), что голос синтетический. None — если модель недоступна."""
    pipe = _get_deepfake()
    if pipe is None or len(audio) < SR // 2:
        return None
    # модель обучена на коротких фрагментах: усредняем по окнам до 4 с
    win = 4 * SR
    probs = []
    with _infer_lock:
        for start in range(0, max(1, len(audio) - SR // 2), win):
            chunk = audio[start:start + win]
            if len(chunk) < SR // 2:
                continue
            res = pipe({"raw": chunk, "sampling_rate": SR}, top_k=None)
            scores = {r["label"].lower(): r["score"] for r in res}
            fake = scores.get("fake", scores.get("spoof", scores.get("label_0")))
            if fake is None:
                fake = 1.0 - scores.get("real", scores.get("bonafide", 0.5))
            probs.append(float(fake))
    return round(float(np.mean(probs)), 3) if probs else None


def _transcript_too_short(text: str, audio: np.ndarray) -> bool:
    """Обрезанная расшифровка (как «Здравствуйте, это служба безопас» на 13 с) — повод повторить."""
    dur = len(audio) / SR
    words = [w for w in text.replace(",", " ").split() if w]
    return dur >= 4.0 and len(words) < max(4, int(dur * 0.6))


PROMPT_RU = "Разговор по телефону. Банк, код, СМС, перевод, Kaspi."
PROMPT_KK = "Телефон арқылы сөйлесу. Банк, код, СМС, аударым, Kaspi."


def transcribe(audio: np.ndarray, language: str | None = None) -> tuple[str, str | None]:
    """language='kk' -> казахская модель (small) с language=kk; переключаемся на русский (base) только если
    детектор языка уверенно (>= KK_RU_SWITCH_PROB) слышит русский. Нет kk-модели -> base. ru/None -> как раньше."""
    if len(audio) < SR // 2:
        return "", None
    lang = language if language in ("ru", "kk") else None
    model = None
    with _infer_lock:
        if lang == "kk":
            kk = _get_whisper_kk()
            if kk is not None:
                try:
                    # язык определяем дешёвой моделью base (≈0.2 с); на крупной kk-модели это стоило бы ещё 0.6-1.6 с на кусок
                    det, prob, _ = (_get_whisper() or kk).detect_language(audio, vad_filter=False)
                    if det == "ru" and prob >= KK_RU_SWITCH_PROB:
                        lang = "ru"   # человек говорит по-русски, хотя в приложении выбран казахский
                    else:
                        model = kk
                except Exception:
                    log.exception("language detection failed — keep kk")
                    model = kk
    if model is None:
        model = _get_whisper()
        if model is None:
            return "", None
    prompt = PROMPT_KK if (lang == "kk" and model is _whisper_kk) else PROMPT_RU

    def run(vad: bool, language: str | None):
        segments, info = model.transcribe(
            audio, language=language, beam_size=1, vad_filter=vad,
            condition_on_previous_text=False, initial_prompt=prompt,
        )
        text = " ".join(s.text.strip() for s in segments).strip()
        return text, info

    with _infer_lock:
        text, info = run(True, lang)
        detected = info.language
        # Whisper иногда путает казахский/русский с другими — переразбираем как русский
        if lang is None and detected not in ("ru", "kk", "uk", "be") and text:
            text, info = run(True, "ru")
            detected = "ru"
        if _transcript_too_short(text, audio):
            log.warning("whisper transcript too short (%r, dur=%.1fs) — retry without VAD",
                        text, len(audio) / SR)
            text2, info2 = run(False, lang or "ru")
            if len(text2) > len(text):
                text, detected = text2, (detected if lang else (info2.language or "ru"))
    return text, detected


def model_status() -> dict:
    return {"deepfake_model": DEEPFAKE_MODEL, "deepfake_arch": "wav2vec2",
            "deepfake_loaded": _df_pipe is not None, "deepfake_error": _df_error,
            "whisper_model": WHISPER_MODEL, "whisper_loaded": _whisper is not None, "whisper_error": _wh_error,
            "whisper_kk_model": WHISPER_MODEL_KK, "whisper_kk_loaded": _whisper_kk is not None, "whisper_kk_error": _wh_kk_error,
            "models_disabled": DISABLE_MODELS}


def warmup():
    _get_deepfake(); _get_whisper(); _get_whisper_kk()
