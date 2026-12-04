"""Веб-демо для жюри (INNOFEST 2026): страница на корне Hugging Face Space + мост к голосовой проверке.

Новый файл. Защищённые audio_analyzer.py / text_analyzer.py / LocalAnalyzer.kt / CallMonitorService.kt и обработчик
/analyze-audio НЕ затронуты; существующие маршруты API не меняются — здесь только добавляются:
  GET  /, /demo                 — страница (казахский по умолчанию, переключатель RU)
  GET  /demo/info               — версия, SHA-256 APK
  GET  /demo/voice-status       — доступен ли основной сервер (адрес берём из подписанного объявления ntfy)
  POST /demo/voice              — голосовое → основной сервер /check-voice-note (на Space тяжёлых моделей нет)
  GET  /demo/sample/{name}      — примеры чеков и голоса для «в одно касание»
  GET  /download/ShieldKZ-2.5.2.apk, -2.5.3.apk, -2.5.4.apk (последняя — кнопка на лендинге) — APK на самом Space

Адрес основного сервера (туннель Cloudflare) не вшит: Space читает объявление в ntfy (тема — секрет Space
SHIELD_NTFY_TOPIC), проверяет подпись ECDSA P-256 тем же публичным ключом, что и приложение (AutoServer.kt),
и пересылает файл только на проверенный адрес *.trycloudflare.com. Нет секрета / нет связи — честное сообщение.
"""
from __future__ import annotations

import base64
import hashlib
import logging
import os
import threading
import time
from pathlib import Path

import httpx
from fastapi import File, Form, Request, UploadFile
from fastapi.responses import FileResponse, HTMLResponse, JSONResponse

log = logging.getLogger("shield.web_demo")

HERE = Path(__file__).parent / "static"
APK_NAME = "ShieldKZ-2.5.2.apk"
APK_PATH = HERE / "ShieldKZ-v2.5.2.apk"
APK_253_NAME = "ShieldKZ-2.5.3.apk"
APK_253_PATH = HERE / "ShieldKZ-v2.5.3.apk"
APK_254_NAME = "ShieldKZ-2.5.4.apk"
APK_254_PATH = HERE / "ShieldKZ-v2.5.4.apk"
APK_255_NAME = "ShieldKZ-2.5.5.apk"
APK_255_PATH = HERE / "ShieldKZ-v2.5.5.apk"
APK_255D_NAME = "ShieldKZ-2.5.5-debug.apk"
APK_255D_PATH = HERE / "ShieldKZ-v2.5.5-debug.apk"
APK_254D_NAME = "ShieldKZ-2.5.4-debug.apk"
APK_254D_PATH = HERE / "ShieldKZ-v2.5.4-debug.apk"
APK_256_NAME = "ShieldKZ-2.5.6.apk"
APK_256_PATH = HERE / "ShieldKZ-v2.5.6.apk"
APK_256D_NAME = "ShieldKZ-2.5.6-debug.apk"
APK_256D_PATH = HERE / "ShieldKZ-v2.5.6-debug.apk"
SRC_256_NAME = "ShieldKZ-2.5.6-source.zip"
SRC_256_PATH = HERE / "ShieldKZ-v2.5.6-source.zip"
APK_257F_NAME = "ShieldKZ-2.5.7-full.apk"
APK_257F_PATH = HERE / "ShieldKZ-v2.5.7-full.apk"
LATEST_VERSION, LATEST_NAME, LATEST_PATH = "2.5.7 (полная, офлайн)", APK_257F_NAME, APK_257F_PATH   # на лендинге — всегда последняя
LATEST_DEBUG_NAME, LATEST_DEBUG_PATH = APK_256D_NAME, APK_256D_PATH
APK_DEBUG_NAME = "ShieldKZ-2.5.2-debug.apk"
APK_DEBUG_PATH = HERE / "ShieldKZ-v2.5.2-debug.apk"
SAMPLES = {
    "receipt_qr_ok.png": "image/png", "receipt_fake.png": "image/png", "receipt_noqr.png": "image/png",
    "voice_scam_ru.wav": "audio/wav",
}
# ПУБЛИЧНЫЙ ключ ECDSA P-256 (X.509 DER, base64) — тот же, что в приложении (channel.properties). Приватный — только у владельца.
PUBKEY_B64 = os.environ.get("SHIELD_NTFY_PUBKEY") or (
    "MFkwEwYHKoZIzj0CAQYIKoZIzj0DAQcDQgAE1ZIUGkEmXIAJduUizPNMO2CTfRkJFCHXe9oeF0/JNuMpCmY3ZWqIWxZbkxHY4C5gfvNSI/szBpVY3HWgYCTNkg=="
)
NTFY_BASE = "https://ntfy.sh"
MAX_VOICE_BYTES = 12 * 1024 * 1024
VOICE_TIMEOUT = 110.0

_addr_lock = threading.Lock()
_addr_cache: dict = {"ts": 0.0, "url": None, "why": "not_checked"}
_rl: dict[str, list[float]] = {}
_rl_lock = threading.Lock()
_voice_sem = threading.Semaphore(2)


def _verify(msg: str, topic: str) -> str | None:
    """То же, что AutoServer.parseMessage / addr_sign.verify_message: возвращает URL или None."""
    try:
        from cryptography.hazmat.primitives import hashes, serialization
        from cryptography.hazmat.primitives.asymmetric import ec
    except Exception:
        return None
    p = msg.strip().split()
    if len(p) != 5 or p[0] != "v2":
        return None
    try:
        ts, exp = int(p[2]), int(p[3])
        sig = base64.urlsafe_b64decode(p[4] + "=" * (-len(p[4]) % 4))
        pub = serialization.load_der_public_key(base64.b64decode(PUBKEY_B64))
        pub.verify(sig, f"shield-kz-addr|v2|{topic}|{p[1]}|{ts}|{exp}".encode(), ec.ECDSA(hashes.SHA256()))
    except Exception:
        return None
    now = int(time.time())
    if exp < ts or exp - ts > 3600 or now > exp + 600 or ts > now + 3600:
        return None
    url = p[1].rstrip("/")
    host = url[len("https://"):].split("/")[0].lower() if url.startswith("https://") else ""
    if not host.endswith(".trycloudflare.com") or len(host) <= len(".trycloudflare.com"):
        return None
    return url


def _fetch_addr() -> tuple[str | None, str]:
    topic = (os.environ.get("SHIELD_NTFY_TOPIC") or "").strip()
    if not topic:
        return None, "no_topic"
    try:
        r = httpx.get(f"{NTFY_BASE}/{topic}/json", params={"poll": "1", "since": "3h"}, timeout=8.0,
                      headers={"User-Agent": "shield-web-demo"})
        r.raise_for_status()
        import json as _json
        events = []
        for line in r.text.splitlines():
            try:
                e = _json.loads(line)
            except ValueError:
                continue
            if e.get("event") == "message" and e.get("message"):
                events.append(e)
        events.sort(key=lambda e: e.get("time", 0), reverse=True)
        for e in events[:10]:
            u = _verify(e["message"], topic)
            if u:
                return u, "ok"
        return None, "no_valid_announcement"
    except Exception as ex:  # noqa: BLE001
        log.warning("ntfy fetch failed: %s", type(ex).__name__)
        return None, "ntfy_unreachable"


def main_server(force: bool = False) -> tuple[str | None, str]:
    with _addr_lock:
        now = time.time()
        if not force and now - _addr_cache["ts"] < 45:
            return _addr_cache["url"], _addr_cache["why"]
    url, why = _fetch_addr()
    if url:  # проверим, что отвечает
        try:
            ok = httpx.get(url + "/health", timeout=6.0).status_code == 200
        except Exception:  # noqa: BLE001
            ok = False
        if not ok:
            url, why = None, "main_unreachable"
    with _addr_lock:
        _addr_cache.update(ts=time.time(), url=url, why=why)
    return url, why


_sha_cache: dict[str, str] = {}


def _apk_sha(path: Path = APK_PATH) -> str:
    k = str(path)
    if k not in _sha_cache:
        try:
            _sha_cache[k] = hashlib.sha256(path.read_bytes()).hexdigest()
        except OSError:
            return ""
    return _sha_cache[k]


def _reseed_demo() -> None:
    """Демо-номера (+7 000 000 00 01/02/03 — спам, 10 — подозрительный) — идемпотентно (INSERT OR IGNORE).
    Вызывается при старте и при каждой загрузке страницы: после перезапуска Space база в /tmp пустая."""
    try:
        from . import db
        db.get_conn()
        db.seed_demo()
    except Exception as ex:  # noqa: BLE001
        log.warning("demo reseed failed: %s", type(ex).__name__)


def _rate_ok(ip: str, limit: int = 6, window: float = 600.0) -> bool:
    now = time.time()
    with _rl_lock:
        q = [t for t in _rl.get(ip, []) if now - t < window]
        ok = len(q) < limit
        if ok:
            q.append(now)
        _rl[ip] = q
        return ok


def attach(fastapi_app, client_ip) -> None:
    """Добавляет страницу и мост в НАЧАЛО списка маршрутов (как делает space.py для API)."""
    import asyncio

    def page():
        _reseed_demo()
        html = (HERE / "demo.html").read_text(encoding="utf-8")
        return HTMLResponse(html, headers={"Cache-Control": "no-cache"})

    def info():
        return {"version": LATEST_VERSION, "apk": f"/download/{LATEST_NAME}", "apk_sha256": _apk_sha(LATEST_PATH),
                "apk_size": LATEST_PATH.stat().st_size if LATEST_PATH.exists() else 0,
                "apk_debug": f"/download/{LATEST_DEBUG_NAME}", "apk_debug_sha256": _apk_sha(LATEST_DEBUG_PATH),
                "apk_debug_size": LATEST_DEBUG_PATH.stat().st_size if LATEST_DEBUG_PATH.exists() else 0}

    async def voice_status():
        url, why = await asyncio.to_thread(main_server)
        return {"available": bool(url), "why": why}

    async def voice(request: Request, file: UploadFile = File(...), lang: str = Form("kk")):
        ip = client_ip(request)
        if not _rate_ok(ip):
            return JSONResponse({"available": False, "why": "rate", "message": "rate"}, status_code=429)
        data = await file.read()
        if len(data) > MAX_VOICE_BYTES:
            return JSONResponse({"available": False, "why": "too_big"}, status_code=413)
        if not data:
            return JSONResponse({"available": False, "why": "empty"}, status_code=400)
        url, why = await asyncio.to_thread(main_server)
        if not url:
            return {"available": False, "why": why}
        if not _voice_sem.acquire(blocking=False):
            return {"available": False, "why": "busy"}
        try:
            async with httpx.AsyncClient(timeout=VOICE_TIMEOUT) as c:
                r = await c.post(url + "/check-voice-note", data={"lang": lang if lang in ("kk", "ru") else "kk"},
                                 files={"file": (file.filename or "voice.ogg", data, file.content_type or "application/octet-stream")})
            if r.status_code == 429:
                return {"available": False, "why": "main_busy"}
            if r.status_code != 200:
                return {"available": False, "why": f"main_http_{r.status_code}"}
            res = r.json()
            res["via"] = "main_server"
            return res
        except Exception as ex:  # noqa: BLE001
            log.warning("voice proxy failed: %s", type(ex).__name__)
            _addr_cache["ts"] = 0.0
            return {"available": False, "why": "main_unreachable"}
        finally:
            _voice_sem.release()

    def sample(name: str):
        if name not in SAMPLES:
            return JSONResponse({"detail": "not found"}, status_code=404)
        return FileResponse(HERE / "demo_samples" / name, media_type=SAMPLES[name])

    def apk():
        if not APK_PATH.exists():
            return JSONResponse({"detail": "apk not found"}, status_code=404)
        return FileResponse(APK_PATH, media_type="application/vnd.android.package-archive", filename=APK_NAME)

    def apk_debug():
        if not APK_DEBUG_PATH.exists():
            return JSONResponse({"detail": "apk not found"}, status_code=404)
        return FileResponse(APK_DEBUG_PATH, media_type="application/vnd.android.package-archive", filename=APK_DEBUG_NAME)

    def apk253():
        if not APK_253_PATH.exists():
            return JSONResponse({"detail": "apk not found"}, status_code=404)
        return FileResponse(APK_253_PATH, media_type="application/vnd.android.package-archive", filename=APK_253_NAME)

    def apk254():
        if not APK_254_PATH.exists():
            return JSONResponse({"detail": "apk not found"}, status_code=404)
        return FileResponse(APK_254_PATH, media_type="application/vnd.android.package-archive", filename=APK_254_NAME)

    def _apk_resp(path, name):
        def f():
            if not path.exists():
                return JSONResponse({"detail": "apk not found"}, status_code=404)
            return FileResponse(path, media_type="application/vnd.android.package-archive", filename=name)
        return f

    def _src_resp(path, name):
        def f():
            if not path.exists():
                return JSONResponse({"detail": "not found"}, status_code=404)
            return FileResponse(path, media_type="application/zip", filename=name)
        return f

    _reseed_demo()
    routes = [
        ("/", page, ["GET"]), ("/demo", page, ["GET"]), ("/demo/", page, ["GET"]),
        ("/demo/info", info, ["GET"]), ("/demo/voice-status", voice_status, ["GET"]),
        ("/demo/voice", voice, ["POST"]), ("/demo/sample/{name}", sample, ["GET"]),
        (f"/download/{APK_NAME}", apk, ["GET"]), (f"/{APK_NAME}", apk, ["GET"]),
        (f"/download/{APK_DEBUG_NAME}", apk_debug, ["GET"]),
        (f"/download/{APK_253_NAME}", apk253, ["GET"]),
        (f"/download/{APK_254_NAME}", apk254, ["GET"]),
        (f"/download/{APK_255_NAME}", _apk_resp(APK_255_PATH, APK_255_NAME), ["GET"]),
        (f"/download/{APK_255D_NAME}", _apk_resp(APK_255D_PATH, APK_255D_NAME), ["GET"]),
        (f"/download/{APK_256_NAME}", _apk_resp(APK_256_PATH, APK_256_NAME), ["GET"]),
        (f"/download/{APK_256D_NAME}", _apk_resp(APK_256D_PATH, APK_256D_NAME), ["GET"]),
        (f"/download/{APK_257F_NAME}", _apk_resp(APK_257F_PATH, APK_257F_NAME), ["GET"]),
        (f"/download/{SRC_256_NAME}", _src_resp(SRC_256_PATH, SRC_256_NAME), ["GET"]),
    ]
    paths = {p for p, _, _ in routes}
    keep = [r for r in fastapi_app.router.routes if getattr(r, "path", None) not in paths]
    fastapi_app.router.routes[:] = keep
    before = list(fastapi_app.router.routes)
    for path, fn, methods in routes:
        fastapi_app.add_api_route(path, fn, methods=methods, include_in_schema=False)
    added = list(fastapi_app.router.routes)[len(before):]
    fastapi_app.router.routes[:] = added + before
