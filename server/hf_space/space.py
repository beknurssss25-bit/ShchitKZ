"""Gradio + ZeroGPU оболочка: FastAPI-маршруты Shield KZ на корневом URL.

Это app_file Space Beknurrr/shield-kz (см. README.md рядом). В Space копируются: этот файл,
README.md, packages.txt, requirements.txt и папка server/app (как app/).

Docker / cpu-basic для бесплатного аккаунта недоступны (402). ZeroGPU требует
хотя бы одну функцию с @spaces.GPU; API приложения работает на CPU и эту
функцию не вызывает.

Важно: Gradio 5 на Spaces по умолчанию включает Node SSR-прокси на :7860,
который отдаёт HTML для неизвестных путей и не доходит до Python. Поэтому
ssr_mode=False — иначе /health и /check-number возвращают оболочку Gradio.
"""
from __future__ import annotations

import os
import time

# Выключить SSR до импорта Gradio (прокси на :7860 иначе перехватывает API).
os.environ["GRADIO_SSR_MODE"] = "false"
os.environ.setdefault("DISABLE_MODELS", "1")
os.environ["SEED_DEMO"] = "1"  # демо-номера при каждом старте (база в /tmp пустеет после перезапуска)
os.environ.setdefault("WARMUP", "0")
os.environ.setdefault("SHIELD_DB", "/tmp/shield.db")
os.environ.setdefault("PYTHONUNBUFFERED", "1")
# Балансировщик Hugging Face приходит из 10.x и дописывает адрес клиента в X-Forwarded-For (жалобы: IP клиента).
os.environ.setdefault("SHIELD_TRUSTED_PROXIES", "127.0.0.0/8,::1/128,10.0.0.0/8")

import gradio as gr
import spaces

from app import db
from app import url_checker as uc
from app.main import (
    _start_session_janitor,
    client_ip,
    route_guards,
    analyze_audio,
    check_getcontact,
    check_number,
    check_disposable,
    check_receipt_ep,
    check_receipt_url_ep,
    check_media_ep,
    check_voice_note_ep,
    check_text,
    check_url_ep,
    health,
    report,
)
from app.voice_live import voice_live_score
from app import web_demo

db.get_conn()
uc.load_vt_key_into_env()
_start_session_janitor()  # чистка сессий /analyze-audio по таймеру (lifespan FastAPI здесь не запускается)

_API_ROUTES = [
    ("/health", health, ["GET"]),
    ("/check-number", check_number, ["GET"]),
    ("/check-disposable", check_disposable, ["GET"]),
    ("/check-getcontact", check_getcontact, ["GET"]),
    ("/analyze-audio", analyze_audio, ["POST"]),
    ("/report", report, ["POST"]),
    ("/check-text", check_text, ["POST"]),
    ("/check-url", check_url_ep, ["POST"]),
    ("/check-receipt", check_receipt_ep, ["POST"]),
    ("/check-receipt-url", check_receipt_url_ep, ["POST"]),
    # 2.4.6: на запасном сервере нейросетей нет — ответ «только на основном сервере» (+ подсказки по метаданным фото)
    ("/check-media", check_media_ep, ["POST"]),
    ("/check-voice-note", check_voice_note_ep, ["POST"]),
    ("/voice-live/score", voice_live_score, ["POST"]),
]


@spaces.GPU
def _zero_gpu_noop() -> str:
    return "ok"


with gr.Blocks(title="Щит от мошенников KZ") as demo:
    gr.Markdown(
        "# Щит от мошенников KZ\n\n"
        "Запасной API приложения. Кнопка «Проверить соединение» вызывает `GET /health`.\n\n"
        "- `GET /health`\n"
        "- `GET /check-number?phone=`\n"
        "- `GET /check-disposable?phone=`\n"
        "- `GET /check-getcontact?phone=`\n"
        "- `POST /analyze-audio`"
    )
    _status = gr.Textbox(label="ZeroGPU", visible=False)
    gr.Button("warmup", visible=False).click(fn=_zero_gpu_noop, outputs=_status)


def _attach_api(fastapi_app) -> None:
    """Вешает эндпоинты Shield KZ в начало списка маршрутов FastAPI."""
    paths = {p for p, _, _ in _API_ROUTES}
    kept = [r for r in fastapi_app.router.routes if getattr(r, "path", None) not in paths]
    fastapi_app.router.routes[:] = kept
    before = list(fastapi_app.router.routes)
    for path, fn, methods in _API_ROUTES:
        # те же охранники, что и на основном сервере: лимиты по IP, размер чека, session_id, очередь Whisper/OCR
        fastapi_app.add_api_route(path, fn, methods=methods, dependencies=route_guards(path))
    added = list(fastapi_app.router.routes)[len(before):]
    fastapi_app.router.routes[:] = added + before
    # 2.5.2: веб-демо для жюри на корне Space (/, /demo), APK, мост к голосовой проверке основного сервера.
    # Только добавляются новые маршруты, маршруты API приложения выше не меняются.
    web_demo.attach(fastapi_app, client_ip)


def _launch(*args, **kwargs):
    kwargs["ssr_mode"] = False
    kwargs.setdefault("server_name", "0.0.0.0")
    kwargs.setdefault("server_port", int(os.environ.get("PORT", "7860")))
    kwargs.setdefault("show_api", False)
    kwargs.setdefault("prevent_thread_lock", True)
    result = _orig_launch(*args, **kwargs)
    if getattr(demo, "app", None) is not None:
        _attach_api(demo.app)
    return result


_orig_launch = demo.launch
demo.launch = _launch  # type: ignore[method-assign]

if __name__ == "__main__":
    demo.launch()
    # prevent_thread_lock=True: launch() возвращается, процесс должен жить.
    while True:
        time.sleep(3600)
