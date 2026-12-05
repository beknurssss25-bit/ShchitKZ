"""Щит от мошенников KZ — сервер (FastAPI)."""
import asyncio
import ipaddress
import re
import logging
import os
import threading
import time
from contextlib import asynccontextmanager
from pathlib import Path

from fastapi import Depends, FastAPI, File, Form, HTTPException, Query, Request, UploadFile
from fastapi.middleware.cors import CORSMiddleware
from fastapi.responses import HTMLResponse
from pydantic import BaseModel, Field

from . import audio_analyzer as aa
from . import db
from .phone import normalize_phone
from . import number_risk as nr
from . import getcontact as gc
from .text_analyzer import analyze_text, level_for
from .url_checker import check_url
from . import url_checker as uc
from . import receipt_checker as rc
from . import receipt_url as ru
from . import media_checker as mc
from . import disposable as dsp
from . import voice_live as vl
from . import reqtrack
from . import receipt_store as rstore
from . import voice_auth

logging.basicConfig(level=logging.INFO)


@asynccontextmanager
async def lifespan(_app):
    db.get_conn()
    uc.load_vt_key_into_env()
    if os.environ.get("WARMUP", "1") == "1" and (not aa.DISABLE_MODELS or mc.available()):
        def _warm():
            # по очереди: параллельный импорт transformers в двух потоках падает с ImportError
            if not aa.DISABLE_MODELS:
                aa.warmup()
            if mc.available():
                mc.warmup()
            if voice_auth.ENABLED:
                voice_auth.warmup()  # 2.5.2
        threading.Thread(target=_warm, daemon=True).start()
    _start_session_janitor()  # чистка сессий не зависит от запросов /analyze-audio
    yield


SERVER_VERSION = "2.5.9"
app = FastAPI(title="Щит от мошенников KZ", version=SERVER_VERSION, lifespan=lifespan)
# CORS: приложению Android он не нужен, а страница сервера (/) обращается к API со своего же адреса.
# Поэтому по умолчанию CORS выключен. Если понадобится своя веб-страница на другом домене —
# перечислите её адреса в SHIELD_CORS_ORIGINS (через запятую), «*» не используется.
_CORS_ORIGINS = [o.strip() for o in os.environ.get("SHIELD_CORS_ORIGINS", "").split(",") if o.strip() and o.strip() != "*"]
if _CORS_ORIGINS:
    app.add_middleware(CORSMiddleware, allow_origins=_CORS_ORIGINS, allow_methods=["GET", "POST"],
                       allow_headers=["Content-Type"])

MAX_AUDIO = 10 * 1024 * 1024
SESSION_TTL = 30 * 60
MAX_SESSIONS = int(os.environ.get("MAX_SESSIONS", "500"))
MAX_RECEIPT = 10 * 1024 * 1024  # фото или PDF чека
SESSION_ID_RE = re.compile(r"^[A-Za-z0-9_.\-]{0,64}$")  # приложение шлёт UUID (36 символов)
_sessions: dict[str, dict] = {}
_sess_lock = threading.Lock()




class ReportIn(BaseModel):
    phone: str
    # id устройства от приложения. Само по себе ничего не решает: личность жалобщика сервер выводит
    # из IP клиента + этого id (db.reporter_identity), а вес с одного IP ограничен (db.MAX_PER_IP).
    reporter_id: str = Field("anon", max_length=100)
    category: str = Field("", max_length=50)
    comment: str = Field("", max_length=500)


class TextIn(BaseModel):
    text: str = Field(..., max_length=5000)
    lang: str = "ru"


class UrlIn(BaseModel):
    url: str = Field(..., max_length=2000)
    lang: str = "ru"


def _number_info(phone: str) -> dict:
    norm = normalize_phone(phone)
    if not norm:
        raise HTTPException(400, "Некорректный номер")
    n = db.count_reports(norm)
    spam = n >= db.SPAM_THRESHOLD
    level = "red" if spam else ("yellow" if n > 0 else "green")
    if spam:
        msg_ru = f"Номер в базе спама: {n} жалоб(ы). Это мошенник! Положите трубку."
        msg_kk = f"Нөмір спам базасында: {n} шағым. Бұл алаяқ! Тұтқаны қойыңыз."
    elif n:
        msg_ru = f"На номер есть {n} жалоб(а). Возможно, мошенники — будьте осторожны."
        msg_kk = f"Нөмірге {n} шағым бар. Алаяқтар болуы мүмкін — абай болыңыз."
    else:
        msg_ru, msg_kk = "Жалоб на номер нет.", "Нөмірге шағым жоқ."
    info = {"phone": norm, "reports": n, "threshold": db.SPAM_THRESHOLD, "is_spam": spam, "level": level,
            "categories": db.categories(norm), "message_ru": msg_ru, "message_kk": msg_kk}
    info["risk"] = nr.assess(norm, reports=n, report_threshold=db.SPAM_THRESHOLD)
    info["disposable"] = _disposable_info(norm)
    return info


def _disposable_info(norm: str) -> dict:
    """«Одноразовый номер»: косвенные признаки (диапазон, формат, свежая жалоба). Ошибка здесь не должна ронять /check-number."""
    try:
        return dsp.assess(norm, first_report_ts=db.first_report_ts(norm))
    except Exception:
        return {"is_disposable": False, "confidence": 0, "reasons": [], "reasons_kk": [], "signals": [], "estimate": True}


@app.get("/health")
def health():
    return {"ok": True, "version": SERVER_VERSION, "models": aa.model_status(), "virustotal_configured": uc.vt_configured(),
            "getcontact_configured": gc.configured(), "media": mc.models_status(),
            "features": {"check_media": mc.available(), "voice_note": not aa.DISABLE_MODELS,
                         "voice_auth": voice_auth.ENABLED, "receipt_noqr": True},
            "voice_auth": voice_auth.status()}


@app.get("/check-number")
def check_number(phone: str = Query(..., max_length=32)):
    return _number_info(phone)


@app.get("/check-disposable")
def check_disposable(phone: str = Query(..., max_length=32)):
    norm = normalize_phone(phone)
    if not norm:
        raise HTTPException(400, "Некорректный номер")
    return {"phone": norm, **_disposable_info(norm)}


@app.get("/check-getcontact")
def check_getcontact(phone: str = Query(..., max_length=32)):
    """Getcontact через шлюз JoJ (GET /gc200/gc), таймаут 3 с. Сеть не блокирует классификатор на телефоне."""
    if not normalize_phone(phone):
        raise HTTPException(400, "Некорректный номер")
    return gc.lookup(phone)


# ---------- жалобы: личность на сервере + лимиты ----------
REPORT_LIMIT_IP = int(os.environ.get("REPORT_LIMIT_IP", "30"))          # жалоб с одного IP за окно
REPORT_LIMIT_REPORTER = int(os.environ.get("REPORT_LIMIT_REPORTER", "10"))  # жалоб с одного устройства+IP за окно
REPORT_WINDOW = int(os.environ.get("REPORT_WINDOW", "3600"))
_rl: dict[str, list[float]] = {}
_rl_lock = threading.Lock()


# Сети, от которых принимаем X-Forwarded-For. На компьютере это только cloudflared (127.0.0.1);
# телефоны в Wi-Fi (192.168.*) — обычные клиенты, их заголовкам не верим.
# Hugging Face Space (Gradio + ZeroGPU, без Dockerfile) запускается через server/hf_space/space.py: он ставит
# SHIELD_TRUSTED_PROXIES=127.0.0.0/8,::1/128,10.0.0.0/8 — балансировщик HF приходит из 10.x и дописывает
# адрес клиента в конец X-Forwarded-For (проверено 30.11.2026: peer 10.16.x.x, XFF = адрес клиента).
# В Docker-образе (server/Dockerfile) задано то же значение через ENV.
_PROXY_NETS = [ipaddress.ip_network(n.strip()) for n in
               os.environ.get("SHIELD_TRUSTED_PROXIES", "127.0.0.0/8,::1/128").split(",") if n.strip()]


def _is_loopback(host: str) -> bool:
    try:
        return ipaddress.ip_address(host).is_loopback
    except ValueError:
        return False


def _is_proxy_peer(host: str) -> bool:
    """Запрос пришёл от своего прокси (cloudflared на 127.0.0.1, балансировщик HF — см. SHIELD_TRUSTED_PROXIES)."""
    try:
        ip = ipaddress.ip_address(host)
    except ValueError:
        return False
    return any(ip.version == n.version and ip in n for n in _PROXY_NETS)


def client_ip(request: Request) -> str:
    """IP клиента. Заголовкам прокси верим, только если соединение пришло от локального/частного прокси."""
    peer = request.client.host if request.client else ""
    # На компьютере uvicorn уже подставляет адрес клиента из X-Forwarded-For от cloudflared (127.0.0.1).
    # CF-Connecting-IP учитываем только от самого cloudflared (loopback): на Hugging Face его может подделать клиент.
    if peer and _is_loopback(peer):
        cf = (request.headers.get("cf-connecting-ip") or "").strip()
        if cf:
            return cf
    if _is_proxy_peer(peer):
        # Прокси дописывает настоящий адрес в конец: берём самый правый не-внутренний (левые клиент может подделать).
        for part in reversed((request.headers.get("x-forwarded-for") or "").split(",")):
            part = part.strip()
            if part and not _is_proxy_peer(part):
                return part
    return peer or "unknown"


def _rate_ok(keys: list[tuple[str, int]], now: float, window: float | None = None) -> bool:
    """Скользящее окно (по умолчанию REPORT_WINDOW). Отклонённая попытка не расходует лимит."""
    window = REPORT_WINDOW if window is None else window
    with _rl_lock:
        if len(_rl) > 10000:  # не растём бесконечно
            for k in [k for k, v in _rl.items() if not v or now - v[-1] > max(window, REPORT_WINDOW)]:
                _rl.pop(k, None)
        qs = {k: [t for t in _rl.get(k, []) if now - t < window] for k, _ in keys}
        ok = all(len(qs[k]) < limit for k, limit in keys)
        for k, _ in keys:
            if ok:
                qs[k].append(now)
            _rl[k] = qs[k]
        return ok


@app.post("/report")
def report(r: ReportIn, request: Request):
    ip = client_ip(request)
    reporter, ip_hash = db.reporter_identity(ip, r.reporter_id)
    peer = request.client.host if request.client else ""
    # Для проверки прокси (без самого IP клиента): какой peer пришёл и какой хэш IP получился.
    logging.getLogger("shield.report").info("report peer=%s trusted_proxy=%s ip_hash=%s", peer,
                                            _is_proxy_peer(peer), ip_hash[:10])
    now = time.time()
    if not _rate_ok([("ip:" + ip_hash, REPORT_LIMIT_IP), ("rep:" + reporter, REPORT_LIMIT_REPORTER)], now):
        raise HTTPException(429, "Слишком много жалоб. Попробуйте позже.")
    try:
        new = db.add_report(r.phone, reporter, r.category, r.comment, ip_hash=ip_hash)
    except ValueError:
        raise HTTPException(400, "Некорректный номер")
    info = _number_info(r.phone)
    info["accepted"] = new
    return info


@app.post("/check-text")
def check_text(t: TextIn):
    return analyze_text(t.text, t.lang)


@app.post("/check-url")
async def check_url_ep(u: UrlIn):
    return await check_url(u.url, u.lang)


def _cleanup_sessions():
    """Вызывается под _sess_lock: убирает старые сессии и держит их число ≤ MAX_SESSIONS (вытесняются самые старые)."""
    now = time.time()
    for k in [k for k, v in _sessions.items() if now - v["ts"] > SESSION_TTL]:
        _sessions.pop(k, None)
    extra = len(_sessions) - (MAX_SESSIONS - 1)  # место под новую сессию
    if extra > 0:
        for k, _ in sorted(_sessions.items(), key=lambda kv: kv[1]["ts"])[:extra]:
            _sessions.pop(k, None)


_janitor_started = False


def _start_session_janitor() -> None:
    """Фоновая чистка сессий раз в минуту — не зависит от того, приходят ли запросы /analyze-audio."""
    global _janitor_started
    if _janitor_started:
        return
    _janitor_started = True

    def loop():
        while True:
            time.sleep(60)
            try:
                with _sess_lock:
                    _cleanup_sessions()
            except Exception:
                pass
    threading.Thread(target=loop, name="session-janitor", daemon=True).start()


# ---------- защита от перегрузки: лимиты по IP и число одновременных тяжёлых обработок ----------
# Лимиты на IP в минуту. Щедрые для демо: телефоны в одной Wi-Fi через туннель выглядят одним IP,
# а проверка разговора шлёт кусок каждые 5 с (12 в минуту на звонок).
RATE_WINDOW = 60
RATE_LIMITS = {
    "/analyze-audio": int(os.environ.get("RL_AUDIO", "60")),
    "/check-receipt": int(os.environ.get("RL_RECEIPT", "20")),
    "/check-receipt-url": int(os.environ.get("RL_RECEIPT_URL", "30")),
    "/check-url": int(os.environ.get("RL_URL", "30")),
    "/check-text": int(os.environ.get("RL_TEXT", "60")),
    "/check-number": int(os.environ.get("RL_NUMBER", "120")),
    "/check-disposable": int(os.environ.get("RL_DISPOSABLE", "120")),
    "/check-getcontact": int(os.environ.get("RL_GETCONTACT", "60")),
    "/check-media": int(os.environ.get("RL_MEDIA", "10")),
    "/check-voice-note": int(os.environ.get("RL_VOICE_NOTE", "10")),
}
# Сколько тяжёлых обработок идут одновременно (Whisper + детектор голоса; OCR чека). Остальным — быстрый 503.
HEAVY_LIMITS = {
    "/analyze-audio": int(os.environ.get("MAX_AUDIO_JOBS", "2")),
    "/check-receipt": int(os.environ.get("MAX_OCR_JOBS", "2")),
    "/check-media": int(os.environ.get("MAX_MEDIA_JOBS", "1")),
}
# Голосовое сообщение идёт через тот же Whisper и детектор голоса — делит очередь с /analyze-audio.
HEAVY_POOL = {"/check-voice-note": "/analyze-audio"}
MAX_MEDIA_UPLOAD = mc.MAX_VIDEO          # фото до 15 МБ, видео до 40 МБ
MAX_VOICE_NOTE = 20 * 1024 * 1024
MAX_VOICE_SECONDS = int(os.environ.get("MAX_VOICE_SECONDS", "180"))
UPLOAD_LIMITS = {"/check-receipt": MAX_RECEIPT, "/check-media": MAX_MEDIA_UPLOAD, "/check-voice-note": MAX_VOICE_NOTE}
BUSY_WAIT = float(os.environ.get("BUSY_WAIT", "2.0"))  # сколько секунд ждать свободного места
_heavy: dict[str, asyncio.Semaphore] = {}


def _rate_guard(path: str):
    def dep(request: Request) -> None:
        ip = client_ip(request)
        if not _rate_ok([(f"rl:{path}:{ip}", RATE_LIMITS[path])], time.time(), RATE_WINDOW):
            raise HTTPException(429, "Слишком много запросов. Подождите минуту и попробуйте снова.")
    return dep


def _heavy_guard(path: str):
    pool = HEAVY_POOL.get(path, path)

    async def dep():
        sem = _heavy.get(pool)
        if sem is None:
            sem = _heavy[pool] = asyncio.Semaphore(HEAVY_LIMITS[pool])
        try:
            await asyncio.wait_for(sem.acquire(), timeout=BUSY_WAIT)
        except asyncio.TimeoutError:
            raise HTTPException(503, "Сервер сейчас занят проверками. Повторите через несколько секунд.")
        try:
            yield
        finally:
            sem.release()
    return dep


def _audio_session_guard(session_id: str = Form("")) -> None:
    _start_session_janitor()
    if not SESSION_ID_RE.match(session_id or ""):
        raise HTTPException(400, "Некорректный session_id")


def _size_guard(path: str):
    """Отсекаем слишком большой файл до чтения тела (по Content-Length); сам файл проверяется ещё раз в обработчике."""
    limit = UPLOAD_LIMITS[path]

    def dep(request: Request) -> None:
        try:
            n = int(request.headers.get("content-length") or 0)
        except ValueError:
            n = 0
        if n > limit + 64 * 1024:
            raise HTTPException(413, f"Файл слишком большой (больше {limit // (1024 * 1024)} МБ)")
    return dep


_receipt_size_guard = _size_guard("/check-receipt")


def route_guards(path: str) -> list:
    """Зависимости-охранники для маршрута. Их же использует space.py (Hugging Face), чтобы защита была одинаковой."""
    deps = []
    if path in RATE_LIMITS:
        deps.append(Depends(_rate_guard(path)))
    if path in UPLOAD_LIMITS:
        deps.append(Depends(_size_guard(path)))
    if path == "/analyze-audio":
        deps.append(Depends(_audio_session_guard))
    if path in HEAVY_LIMITS or path in HEAVY_POOL:
        deps.append(Depends(_heavy_guard(path)))
    return deps


@app.post("/analyze-audio")
async def analyze_audio(file: UploadFile = File(...), session_id: str = Form(""), phone: str = Form(""),
                        lang: str = Form("ru")):
    data = await file.read()
    if len(data) > MAX_AUDIO:
        raise HTTPException(413, "Файл слишком большой")
    try:
        audio = aa.load_audio(data)
    except Exception:
        raise HTTPException(400, "Не удалось прочитать аудио (нужен WAV 16 кГц или OGG/MP3)")

    def work():
        return aa.deepfake_probability(audio), aa.transcribe(audio, language=lang if lang in ("ru", "kk") else None)
    deepfake_prob, (transcript, detected_lang) = await asyncio.to_thread(work)

    # накапливаем расшифровку по сессии (звонок режется на куски по 5 с)
    with _sess_lock:
        _cleanup_sessions()
        sess = _sessions.setdefault(session_id or f"single-{time.time()}", {"text": "", "df": [], "ts": time.time()})
        if transcript:
            sess["text"] = (sess["text"] + " " + transcript).strip()[-4000:]
        if deepfake_prob is not None:
            sess["df"].append(deepfake_prob)
        sess["ts"] = time.time()
        full_text = sess["text"]
        df_hist = list(sess["df"])

    text_res = analyze_text(full_text, lang)
    risk = text_res["risk"]
    reasons_ru = list(text_res["reasons_ru"])
    reasons_kk = list(text_res["reasons_kk"])
    df_avg = round(sum(df_hist[-3:]) / len(df_hist[-3:]), 3) if df_hist else None
    if df_avg is not None:
        if df_avg >= 0.8:
            risk += 40
            reasons_ru.append(f"Голос похож на сгенерированный ИИ (вероятность {int(df_avg*100)}%)")
            reasons_kk.append(f"Дауыс ЖИ жасағанға ұқсайды (ықтималдық {int(df_avg*100)}%)")
        elif df_avg >= 0.6:
            risk += 20
            reasons_ru.append(f"Возможно, голос синтетический ({int(df_avg*100)}%)")
            reasons_kk.append(f"Дауыс жасанды болуы мүмкін ({int(df_avg*100)}%)")
    number = None
    if phone and normalize_phone(phone):
        number = _number_info(phone)
        if number["is_spam"]:
            risk = max(risk + 50, 85); reasons_ru.append(number["message_ru"]); reasons_kk.append(number["message_kk"])
        elif number["reports"]:
            risk += 15; reasons_ru.append(number["message_ru"]); reasons_kk.append(number["message_kk"])
    notes = [e for e in (aa._df_error, aa._wh_error) if e]
    if not reasons_ru:
        reasons_ru.append("Признаков мошенничества пока не найдено"); reasons_kk.append("Алаяқтық белгілері әзірге табылмады")
    risk = min(100, risk)
    return {
        "risk": risk, "level": level_for(risk),
        "reasons": reasons_kk if lang == "kk" else reasons_ru, "reasons_ru": reasons_ru, "reasons_kk": reasons_kk,
        "transcript": transcript, "full_transcript": full_text, "detected_language": detected_lang,
        "deepfake_prob": deepfake_prob, "deepfake_avg": df_avg, "relative_claim": text_res["relative_claim"],
        "categories": text_res["categories"], "number": number, "notes": notes,
        "duration_sec": round(len(audio) / aa.SR, 2),
    }




@app.post("/check-receipt")
async def check_receipt_ep(request: Request, file: UploadFile | None = File(None), qr_text: str = Form(""),
                           lang: str = Form("ru"), client_id: str = Form("")):
    """Эвристическая проверка фото/скрина или PDF чека. Не подтверждение банка.
    2.5.2: чек без QR тоже разбирается (OCR с поворотом/шумом), вердикт без QR — не выше жёлтого."""
    data = b""
    if file is not None:
        data = await file.read()
    with reqtrack.track("/check-receipt", bytes=len(data), qr=bool((qr_text or "").strip())) as t:
        if len(data) > MAX_RECEIPT:
            raise HTTPException(413, "Файл слишком большой (больше 10 МБ)")
        cid = (client_id or "").strip()[:80]
        if not cid:  # старые версии приложения / веб: клиент = IP (за туннелем — заголовки прокси) + UA
            fwd = request.headers.get("cf-connecting-ip") or (request.headers.get("x-forwarded-for") or "").split(",")[0].strip() \
                or (request.client.host if request.client else "")
            cid = "ip:" + fwd + "|" + request.headers.get("user-agent", "")[:60]
        result = await asyncio.to_thread(_receipt_work, data, qr_text, lang, cid)
        return t.stamp(result)


class ReceiptUrlIn(BaseModel):
    url: str = Field("", max_length=4000)   # ссылка или весь текст СМС/уведомления
    lang: str = "ru"
    source: str = Field("", max_length=20)


def _receipt_work(data: bytes, qr_text: str, lang: str, client_id: str | None = None) -> dict:
    """Синхронная часть проверки чека (в отдельном потоке, чтобы не блокировать сервер)."""
    ocr_text, ocr_error, qr_from_img, kind = "", None, None, "none"
    parsed, info, img_for_db = None, None, None
    if data:
        if rc.is_pdf(data):
            ocr_text, ocr_error, kind = rc.load_pdf(data)
            qr_from_img = rc.decode_qr_pdf(data)
            if kind == "pdf-ocr" and not ((qr_text or "").strip() or qr_from_img):
                pages = rc.rasterize_pdf(data)
                if pages:
                    ocr_text, parsed, info = rc.noqr_ocr(pages[0], ocr_text)
                    img_for_db = pages[0]
        else:
            ocr_text, ocr_error = rc.ocr_image(data)
            qr_from_img = rc.decode_qr_image(data)
            kind = "image"
            img_for_db = data
            if not ((qr_text or "").strip() or qr_from_img):
                hints = rc._image_hints.get()
                ocr_text, parsed, info = rc.noqr_ocr(data, ocr_text)
                rc._image_hints.set(hints)
    payload = (qr_text or "").strip() or (qr_from_img or "")
    result = rc.analyze_receipt(ocr_text, payload, lang, parsed=parsed)
    result["ocr_text"] = ocr_text
    result["ocr_error"] = ocr_error
    result["qr_from_image"] = qr_from_img
    result["file_kind"] = kind
    if info is not None:
        result["ocr_info"] = info
    if ocr_error:
        result.setdefault("notes", []).append(ocr_error)
        # без текста чека зелёный не ставим — мало данных
        if result["level"] == "green" and not ocr_text:
            result["level"], result["risk"] = "yellow", max(result["risk"], 40)
    if data:
        rstore.check_and_record(result, img_for_db, lang, client_id=client_id)
    return result


@app.post("/check-receipt-url")
def check_receipt_url_ep(body: ReceiptUrlIn):
    """Ссылка на чек: вердикт по домену + (только для официального домена банка) безопасная загрузка и разбор страницы."""
    r = ru.check_receipt_url(body.url, body.lang)
    r["source"] = body.source
    return r


# ---------- 2.4.6: проверка фото/видео на нейросеть ----------

@app.post("/check-media")
async def check_media_ep(file: UploadFile = File(...), lang: str = Form("ru")):
    """Фото или видео: оценка «сделано нейросетью / дипфейк» (0-100) + подсказки по метаданным. Это оценка."""
    data = await file.read()
    with reqtrack.track("/check-media", bytes=len(data)) as t:
        return t.stamp(await _check_media_work(data, file, lang))


async def _check_media_work(data: bytes, file: UploadFile, lang: str):
    if not data:
        raise HTTPException(400, "Пустой файл")
    kind = mc.sniff_kind(data, file.filename or "", file.content_type or "")
    if kind == "image" and len(data) > mc.MAX_IMAGE:
        raise HTTPException(413, "Фото слишком большое (больше 15 МБ)")
    if len(data) > mc.MAX_VIDEO:
        raise HTTPException(413, "Видео слишком большое (больше 40 МБ)")
    try:
        if kind == "image":
            return await asyncio.to_thread(mc.analyze_image, data, lang)
        if kind == "video":
            if not mc.available():  # запасной сервер: только метаданные, без ffmpeg и модели
                return mc.build_result(None, mc.metadata_hints(data, is_video=True), "video", lang=lang)
            res = await asyncio.to_thread(mc.analyze_video, data, lang, file.filename or "")
            # 2.5.2: голос в звуковой дорожке видео — настоящий или ИИ (если дорожка есть)
            try:
                wav = await asyncio.to_thread(_voice_to_wav, data, file.filename or "video.mp4")
                if isinstance(res, dict):
                    res["voice_auth"] = await asyncio.to_thread(voice_auth.score_wav_bytes, wav, lang if lang in ("kk", "ru") else None)
            except Exception:
                pass  # нет звука / ffmpeg не прочитал — карточку голоса не показываем
            return res
    except HTTPException:
        raise
    except Exception as e:
        logging.getLogger("shield.media").info("media read failed: %s", type(e).__name__)
        raise HTTPException(400, "Не удалось прочитать файл. Нужно фото (JPG, PNG, WEBP) или видео (MP4, MOV, WEBM)")
    raise HTTPException(400, "Это не фото и не видео. Нужно фото (JPG, PNG, WEBP) или видео (MP4, MOV, WEBM)")


# ---------- 2.4.6: голосовое сообщение (WhatsApp/Telegram) ----------
VOICE_ONLY_MAIN_RU = ("Проверка голосовых работает только на основном сервере. Сейчас приложение подключено "
                      "к запасному — попробуйте ещё раз чуть позже.")
VOICE_ONLY_MAIN_KK = ("Дауыстық хабарламаны тексеру тек негізгі серверде жұмыс істейді. Қазір қосымша серверге "
                      "қосылған — сәлден соң қайталап көріңіз.")


def _voice_to_wav(data: bytes, name: str) -> bytes:
    """Любое голосовое (.opus/.ogg/.oga/.m4a/.mp3/.wav/.aac/.amr) -> WAV 16 кГц моно, не длиннее MAX_VOICE_SECONDS."""
    import subprocess
    import tempfile
    ext = os.path.splitext(name or "")[1].lower()
    if not re.fullmatch(r"\.[a-z0-9]{1,5}", ext or ""):
        ext = ".bin"
    with tempfile.NamedTemporaryFile(suffix=ext) as f:
        f.write(data)
        f.flush()
        out = subprocess.run(["ffmpeg", "-v", "error", "-nostdin", "-i", f.name, "-vn", "-t", str(MAX_VOICE_SECONDS),
                              "-ac", "1", "-ar", "16000", "-c:a", "pcm_s16le", "-f", "wav", "-"],
                             capture_output=True, timeout=90)
    if out.returncode != 0 or len(out.stdout) < 1000:
        raise ValueError("ffmpeg failed")
    return out.stdout


@app.post("/check-voice-note")
async def check_voice_note_ep(file: UploadFile = File(...), lang: str = Form("ru")):
    """Голосовое из WhatsApp/Telegram: ffmpeg -> существующий /analyze-audio (детектор голоса + расшифровка + фразы)."""
    data = await file.read()
    with reqtrack.track("/check-voice-note", bytes=len(data)) as t:
        return t.stamp(await _check_voice_note_work(data, file, lang))


async def _check_voice_note_work(data: bytes, file: UploadFile, lang: str):
    import io as _io
    import uuid
    if not data:
        raise HTTPException(400, "Пустой файл")
    if len(data) > MAX_VOICE_NOTE:
        raise HTTPException(413, "Голосовое слишком большое (больше 20 МБ)")
    if aa.DISABLE_MODELS:  # запасной сервер: моделей голоса нет — вежливый ответ (ffmpeg там может и не быть)
        try:
            seconds = round((len(await asyncio.to_thread(_voice_to_wav, data, file.filename or "")) - 44) / 32000, 1)
        except Exception:
            seconds = None
        return {"available": False, "only_main_server": True, "message_ru": VOICE_ONLY_MAIN_RU,
                "message_kk": VOICE_ONLY_MAIN_KK, "message": VOICE_ONLY_MAIN_KK if lang == "kk" else VOICE_ONLY_MAIN_RU,
                "duration_sec": seconds, "risk": None, "level": "unknown"}
    try:
        wav = await asyncio.to_thread(_voice_to_wav, data, file.filename or "")
    except Exception:
        raise HTTPException(400, "Не удалось прочитать голосовое. Подходят .opus, .ogg, .oga, .m4a, .mp3, .wav")
    seconds = round((len(wav) - 44) / 32000, 1)
    sid = "vn-" + uuid.uuid4().hex
    # 2.5.2: «настоящий или ИИ-голос» (новый модуль voice_auth) — параллельно с расшифровкой
    va_task = asyncio.create_task(asyncio.to_thread(voice_auth.score_wav_bytes, wav, None))
    try:
        # Вызываем СУЩЕСТВУЮЩИЙ обработчик /analyze-audio без изменений (та же логика, что при звонке).
        res = await analyze_audio(file=UploadFile(file=_io.BytesIO(wav), filename="voice.wav"), session_id=sid,
                                  phone="", lang=lang if lang in ("ru", "kk") else "ru")
    finally:
        with _sess_lock:
            _sessions.pop(sid, None)
    try:
        va = voice_auth.relabel(await va_task, res.get("detected_language"))
    except Exception:
        logging.getLogger("shield.voice_auth").exception("voice_auth failed")
        va = voice_auth.build("na", None, "default", extra={"error": "failed"})
    text = res.get("full_transcript") or res.get("transcript") or ""
    t = analyze_text(text, lang if lang in ("ru", "kk") else "ru") if text else {"matched": {}}
    df = res.get("deepfake_avg") if res.get("deepfake_avg") is not None else res.get("deepfake_prob")
    res.update({
        "available": True, "only_main_server": False, "kind": "voice_note",
        "transcript": text, "matched_phrases": [{"category": k, "phrase": v} for k, v in (t.get("matched") or {}).items()],
        "voice_fake_score": None if df is None else int(round(df * 100)),
        "duration_sec": seconds, "truncated": seconds >= MAX_VOICE_SECONDS - 0.5, "voice_auth": va,
        "disclaimer_ru": "Это оценка, а не доказательство. Если просят деньги или код — перезвоните человеку сами.",
        "disclaimer_kk": "Бұл баға ғана, дәлел емес. Ақша не код сұраса — адамға өзіңіз қайта қоңырау шалыңыз.",
    })
    return res


@app.get("/", response_class=HTMLResponse)
def index():
    return (Path(__file__).parent / "static" / "index.html").read_text(encoding="utf-8")


def _install_guards(fastapi_app: FastAPI) -> None:
    """Перерегистрирует маршруты с охранниками (лимиты, размер, сессии, очередь). Сами обработчики не меняются."""
    for route in list(fastapi_app.router.routes):
        path = getattr(route, "path", None)
        deps = route_guards(path) if path else []
        if not deps or getattr(route, "_shield_guarded", False):
            continue
        i = fastapi_app.router.routes.index(route)
        fastapi_app.router.routes.remove(route)
        fastapi_app.add_api_route(path, route.endpoint, methods=list(route.methods), dependencies=deps,
                                  response_class=route.response_class, name=route.name)
        new = fastapi_app.router.routes.pop()
        new._shield_guarded = True
        fastapi_app.router.routes.insert(i, new)


# 2.5.0: оценка голоса во время разговора (свой лимит и очередь внутри обработчика)
app.add_api_route("/voice-live/score", vl.voice_live_score, methods=["POST"])
_install_guards(app)
