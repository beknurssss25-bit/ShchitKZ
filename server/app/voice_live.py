"""2.5.0 «Живой голос»: оценка короткого куска (3–4 с) звука, снятого микрофоном во время разговора.

НОВЫЙ файл. Существующий детектор голоса (wav2vec2, mo-thecreator/Deepfake-audio-detection) только ЧИТАЕТСЯ:
вызывается audio_analyzer.deepfake_probability — тот же загруженный pipeline и тот же замок вывода,
поэтому память не растёт. Обработчики /analyze-audio и /check-voice-note не затронуты.

Приватность: кусок не пишется на диск и не хранится — разбирается из памяти, после ответа исчезает.
Ответ — вероятностная оценка, не доказательство. Итоговую метку с гистерезисом строит приложение.
"""
from __future__ import annotations

import asyncio
import io
import os
import time

import numpy as np
from fastapi import File, Form, HTTPException, Request, UploadFile

from . import audio_analyzer as aa

SR = aa.SR
MAX_BYTES = 512 * 1024            # ~16 с WAV 16 кГц/16 бит; приложение шлёт 3–4 с (~128 КБ)
MAX_SECONDS = 12.0
MIN_SECONDS = 1.5
MIN_RMS = float(os.environ.get("VOICE_LIVE_MIN_RMS", "0.004"))   # тише — не оцениваем (шум/тишина)
RATE_PER_MIN = int(os.environ.get("RL_VOICE_LIVE", "40"))        # 1 кусок/4 с = 15/мин на звонок
BUSY_WAIT = 0.4

ONLY_MAIN_RU = "Проверка голоса во время разговора работает только на основном сервере."
ONLY_MAIN_KK = "Әңгіме кезіндегі дауыс тексеруі тек негізгі серверде жұмыс істейді."

_sem: asyncio.Semaphore | None = None


def _stats(audio: np.ndarray) -> tuple[float, float]:
    if audio.size == 0:
        return 0.0, 0.0
    return float(np.sqrt(np.mean(np.square(audio)))), float(np.max(np.abs(audio)))


def classify_chunk(fake_prob: float) -> str:
    """Подсказка уровня для одного куска. Окончательный уровень — сглаживание по нескольким кускам в приложении."""
    if fake_prob >= 0.70:
        return "ai"
    if fake_prob <= 0.30:
        return "real"
    return "unsure"


def score_audio(audio: np.ndarray) -> dict:
    """Чистая функция (без HTTP): оценка уже декодированного куска 16 кГц моно."""
    secs = round(len(audio) / SR, 2)
    rms, peak = _stats(audio)
    base = {"available": True, "seconds": secs, "rms": round(rms, 5), "peak": round(peak, 4)}
    if secs < MIN_SECONDS:
        return {**base, "scored": False, "reason": "too_short", "level": "unknown"}
    if rms < MIN_RMS:
        return {**base, "scored": False, "reason": "too_quiet", "level": "unknown"}
    p = aa.deepfake_probability(audio)
    if p is None:
        return {**base, "available": False, "scored": False, "reason": "model_unavailable", "level": "unknown"}
    return {**base, "scored": True, "reason": "ok", "fake_score": int(round(p * 100)), "level": classify_chunk(p)}


async def voice_live_score(request: Request, file: UploadFile = File(...), lang: str = Form("ru")):
    """POST /voice-live/score — WAV (16 кГц, моно, 16 бит), 1.5–12 с. Ответ: fake_score 0..100 и уровень куска."""
    global _sem
    from . import main as m  # поздний импорт: main подключает этот модуль
    if not m._rate_ok([(f"rl:/voice-live/score:{m.client_ip(request)}", RATE_PER_MIN)], time.time(), 60):
        raise HTTPException(429, "Слишком много запросов. Подождите минуту.")
    try:
        n = int(request.headers.get("content-length") or 0)
    except ValueError:
        n = 0
    if n > MAX_BYTES + 64 * 1024:
        raise HTTPException(413, "Кусок слишком большой")
    data = await file.read(MAX_BYTES + 1)
    if not data or len(data) > MAX_BYTES:
        raise HTTPException(400 if not data else 413, "Пустой или слишком большой кусок")
    if aa.DISABLE_MODELS:
        return {"available": False, "only_main_server": True, "scored": False, "reason": "only_main_server",
                "level": "unknown", "message": ONLY_MAIN_KK if lang == "kk" else ONLY_MAIN_RU}
    try:
        import soundfile as sf
        audio, sr = sf.read(io.BytesIO(data), dtype="float32", always_2d=True)
        audio = audio.mean(axis=1)
        if sr != SR:
            k = int(len(audio) * SR / sr)
            audio = np.interp(np.linspace(0, len(audio), k, endpoint=False), np.arange(len(audio)), audio).astype("float32")
    except Exception:
        raise HTTPException(400, "Нужен WAV 16 кГц, моно")
    if len(audio) / SR > MAX_SECONDS:
        raise HTTPException(413, "Кусок длиннее 12 с")
    if _sem is None:
        _sem = asyncio.Semaphore(1)
    try:
        await asyncio.wait_for(_sem.acquire(), timeout=BUSY_WAIT)
    except asyncio.TimeoutError:
        return {"available": True, "busy": True, "scored": False, "reason": "busy", "level": "unknown"}
    try:
        res = await asyncio.to_thread(score_audio, audio)
    except Exception:
        return {"available": False, "scored": False, "reason": "error", "level": "unknown"}
    finally:
        _sem.release()
    res["disclaimer"] = "probabilistic"
    return res
