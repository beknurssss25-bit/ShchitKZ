"""Проверка фото/видео: сделано ли нейросетью (ИИ-генерация, дипфейк).

Это ОЦЕНКА, а не доказательство. Складываем три источника:
1) две бесплатные CPU-модели с Hugging Face (обе Apache-2.0), берём среднее вероятностей «ИИ»:
   - Ateeqq/ai-vs-human-image-detector (SigLIP, ~370 МБ, ~0.1 с на кадр);
   - haywoodsloan/ai-image-detector-deploy (SwinV2, ~0.35 с на кадр, устойчивее к пережатию WhatsApp).
   Среднее двух моделей на наших тестах не дало ни одного «красного» на настоящих фото.
2) метаданные: C2PA (Content Credentials) с пометкой «trainedAlgorithmicMedia», теги генераторов
   (Midjourney, DALL·E, Stable Diffusion, ComfyUI, Firefly, Grok Imagine…), данные камеры EXIF.
3) для видео — 8-16 кадров через ffmpeg, оценка по кадрам и их агрегат.

Модели грузятся лениво и только если не DISABLE_MODELS=1 (запасной сервер Hugging Face: там
работают только подсказки по метаданным, а ответ честно говорит, что модель есть лишь на основном сервере).
"""
from __future__ import annotations

import io
import json
import logging
import os
import re
import shutil
import subprocess
import tempfile
import threading
import time

log = logging.getLogger("shield.media")

IMAGE_MODELS = [m.strip() for m in os.environ.get(
    "MEDIA_MODELS", "Ateeqq/ai-vs-human-image-detector,haywoodsloan/ai-image-detector-deploy").split(",") if m.strip()]
MEDIA_DISABLED = (os.environ.get("DISABLE_MODELS", "0") == "1" or os.environ.get("DISABLE_MEDIA_MODELS", "0") == "1")

MAX_IMAGE = 15 * 1024 * 1024
MAX_VIDEO = 40 * 1024 * 1024
VIDEO_FRAMES = int(os.environ.get("VIDEO_FRAMES", "12"))   # 8-16
FFMPEG_TIMEOUT = 60
GREEN_MAX, RED_MIN = 35, 65   # 0-34 зелёный, 35-64 жёлтый, 65-100 красный

_lock = threading.Lock()
_infer_lock = threading.Lock()
_models: list | None = None
_model_error: str | None = None
_model_error_ts = 0.0
RETRY_AFTER = 60  # сбой загрузки (например, гонка импорта transformers) — повторим через минуту

DISCLAIMER_RU = ("Это оценка нейросети, а не доказательство. Современные подделки бывают очень качественными, "
                 "а настоящие фото после фильтров иногда похожи на сгенерированные. Не переводите деньги и не "
                 "передавайте данные только из-за фото или видео — перезвоните человеку сами.")
DISCLAIMER_KK = ("Бұл нейрожелінің бағасы ғана, дәлел емес. Қазіргі жалған суреттер өте сапалы болуы мүмкін, ал "
                 "сүзгіден өткен нағыз фото кейде жасанды сияқты көрінеді. Тек фото немесе бейнеге сеніп ақша "
                 "аудармаңыз және деректеріңізді бермеңіз — адамға өзіңіз қайта қоңырау шалыңыз.")
ONLY_MAIN_RU = ("Проверка фото и видео нейросетью работает только на основном сервере. Сейчас приложение "
                "подключено к запасному — попробуйте ещё раз чуть позже.")
ONLY_MAIN_KK = ("Фото мен бейнені нейрожелімен тексеру тек негізгі серверде жұмыс істейді. Қазір қосымша "
                "сақтық серверге қосылған — сәлден соң қайталап көріңіз.")

# Генераторы и редакторы ИИ, чьи имена встречаются в EXIF/XMP/PNG-тексте/C2PA
AI_TOOLS = [
    "midjourney", "dall-e", "dall·e", "dalle", "stable diffusion", "stablediffusion", "sdxl", "comfyui",
    "automatic1111", "novelai", "invokeai", "fooocus", "leonardo.ai", "firefly", "adobe firefly", "imagen",
    "gemini", "openai", "chatgpt", "gpt-4o", "sora", "flux", "black forest labs", "ideogram", "playground ai",
    "grok imagine", "aurora", "runway", "kling", "pika", "hailuo", "deepfacelab", "faceswap", "facefusion",
    "reface", "dreamstudio", "nightcafe", "craiyon", "bing image creator", "designer", "meta ai", "qwen-image",
    "kandinsky", "shedevrum", "шедеврум",
]
AI_SOURCE_TYPES = [b"trainedalgorithmicmedia", b"compositewithtrainedalgorithmicmedia",
                   b"algorithmicmedia"]


def models_status() -> dict:
    return {"media_models": IMAGE_MODELS, "media_loaded": _models is not None and len(_models) > 0,
            "media_error": _model_error, "media_disabled": MEDIA_DISABLED}


def available() -> bool:
    return not MEDIA_DISABLED


def _load_models():
    global _models, _model_error
    if MEDIA_DISABLED:
        _model_error = "модели отключены (DISABLE_MODELS=1)"
        return None
    global _model_error_ts
    with _lock:
        if _models is None and _model_error is not None and time.time() - _model_error_ts > RETRY_AFTER:
            _model_error = None
        if _models is None and _model_error is None:
            try:
                import torch
                from transformers import AutoImageProcessor, AutoModelForImageClassification
                torch.set_num_threads(max(1, min(4, os.cpu_count() or 2)))
                loaded = []
                for repo in IMAGE_MODELS:
                    proc = AutoImageProcessor.from_pretrained(repo)
                    model = AutoModelForImageClassification.from_pretrained(repo).eval()
                    labels = {i: str(l).lower() for i, l in model.config.id2label.items()}
                    ai_idx = [i for i, l in labels.items() if l in ("ai", "artificial", "fake", "ai-generated", "generated")]
                    if not ai_idx:
                        raise RuntimeError(f"нет метки ИИ у {repo}: {labels}")
                    loaded.append((repo, proc, model, ai_idx[0]))
                    log.info("media model loaded: %s", repo)
                _models = loaded
            except Exception as e:  # pragma: no cover - зависит от окружения
                log.exception("media models failed")
                _model_error = f"модель недоступна: {type(e).__name__}"
                _model_error_ts = time.time()
    return _models


def warmup():
    try:
        _load_models()
    except Exception:
        pass


def score_pil(images: list) -> list[dict] | None:
    """Вероятность «ИИ» (0..1) для каждого кадра: {'p': среднее, 'per_model': {...}}. None — моделей нет."""
    models = _load_models()
    if not models:
        return None
    import torch
    out = []
    with _infer_lock, torch.no_grad():
        for im in images:
            per = {}
            for repo, proc, model, ai_idx in models:
                logits = model(**proc(images=im.convert("RGB"), return_tensors="pt")).logits
                per[repo] = round(float(logits.softmax(-1)[0][ai_idx]), 4)
            out.append({"p": round(sum(per.values()) / len(per), 4), "per_model": per})
    return out


# ---------- метаданные ----------

def _strings(blob: bytes, limit: int = 4 * 1024 * 1024) -> str:
    return blob[:limit].decode("latin-1", "ignore").lower()


def _cbor_text_after(blob: bytes, pos: int) -> str | None:
    """Строка CBOR сразу после ключа (заголовок 0x60-0x77 или 0x78 len)."""
    if pos >= len(blob):
        return None
    b = blob[pos]
    if 0x60 <= b <= 0x77:
        n, start = b - 0x60, pos + 1
    elif b == 0x78 and pos + 1 < len(blob):
        n, start = blob[pos + 1], pos + 2
    else:
        return None
    raw = blob[start:start + n]
    try:
        t = raw.decode("utf-8")
    except UnicodeDecodeError:
        return None
    return t if t.isprintable() and 2 <= len(t) <= 80 else None


def _c2pa_software(blob: bytes) -> str | None:
    """Имя программы из C2PA: softwareAgent (строка) или softwareAgent.name / claim_generator_info.name."""
    for key in (b"softwareAgent", b"claim_generator"):
        i = blob.find(key)
        while i != -1:
            t = _cbor_text_after(blob, i + len(key))
            if t is None:  # softwareAgent как словарь {name: ...}
                j = blob.find(b"name", i, i + 40)
                if j != -1:
                    t = _cbor_text_after(blob, j + 4)
            if t and not t.startswith(("http", "self#", "urn:")):
                return t
            i = blob.find(key, i + 1)
    return None


def metadata_hints(data: bytes, pil=None, is_video: bool = False, video_tags: dict | None = None) -> dict:
    """Ищем признаки ИИ в метаданных и данные камеры. Возвращает словарь с находками."""
    low = data[:4 * 1024 * 1024].lower()
    text = _strings(data)
    res = {"c2pa": False, "c2pa_ai": False, "ai_tool": None, "camera": None, "exif": False, "software": None}
    if b"c2pa" in low and (b"jumb" in low or b"c2pa.claim" in low or b"c2pa.manifest" in low):
        res["c2pa"] = True
        if any(t in low for t in AI_SOURCE_TYPES):
            res["c2pa_ai"] = True
        res["software"] = _c2pa_software(data[:4 * 1024 * 1024])
    elif any(t in low for t in AI_SOURCE_TYPES):   # IPTC DigitalSourceType в XMP без C2PA
        res["c2pa_ai"] = True

    fields: list[str] = []
    if pil is not None:
        try:
            ex = pil.getexif()
            make, model, sw = ex.get(271), ex.get(272), ex.get(305)
            sub = ex.get_ifd(0x8769) if ex else {}
            dto = sub.get(36867) if sub else None
            res["exif"] = bool(len(ex))
            if make or model:
                res["camera"] = " ".join(str(x).strip("\x00 ") for x in (make, model) if x)[:60]
            if sw:
                res["software"] = res["software"] or str(sw).strip("\x00 ")[:60]
                fields.append(str(sw))
            if dto:
                res["exif_datetime"] = str(dto)
            # PNG-тексты: Stable Diffusion пишет 'parameters', ComfyUI — 'prompt'/'workflow'
            for k, v in (pil.info or {}).items():
                if isinstance(v, (str, bytes)):
                    vs = v.decode("latin-1", "ignore") if isinstance(v, bytes) else v
                    if str(k).lower() in ("parameters", "prompt", "workflow", "sd-metadata", "dream", "invokeai_metadata"):
                        res["ai_tool"] = res["ai_tool"] or {"parameters": "Stable Diffusion", "workflow": "ComfyUI",
                                                            "prompt": "ComfyUI"}.get(str(k).lower(), str(k))
                    fields.append(f"{k}={vs[:500]}")
        except Exception:
            pass
    if video_tags:
        fields.extend(f"{k}={v}" for k, v in video_tags.items())
        res["camera"] = res["camera"] or video_tags.get("com.apple.quicktime.model") or video_tags.get("model")
    hay = " ".join(fields).lower() + " " + (res["software"] or "").lower()
    # C2PA/XMP-блок тоже читаем как текст (имена генераторов там открытым текстом)
    if res["c2pa"] or b"xmpmeta" in low or is_video:
        hay += " " + text[:600000]
    for tool in AI_TOOLS:
        if tool in ("designer", "gemini", "openai", "aurora", "imagen", "flux", "sora") and tool not in " ".join(fields).lower() \
                and not res["c2pa"]:
            continue  # короткие/общие слова ищем только в явных полях метаданных или C2PA
        if re.search(r"(?<![a-z])" + re.escape(tool) + r"(?![a-z])", hay):
            res["ai_tool"] = res["ai_tool"] or tool.title()
            break
    return res


# ---------- оценка и объяснения ----------

def _level(score: int) -> str:
    return "red" if score >= RED_MIN else ("yellow" if score >= GREEN_MAX else "green")


def _verdict(score: int, level: str, kind: str) -> tuple[str, str]:
    what_ru = "видео" if kind == "video" else "фото"
    what_kk = "бейне" if kind == "video" else "фото"
    if level == "red":
        return (f"Похоже, это {what_ru} сделано нейросетью или подделано ({score} из 100)",
                f"Бұл {what_kk} нейрожелімен жасалған немесе жалған болуы ықтимал ({score}/100)")
    if level == "yellow":
        return (f"Есть признаки нейросети — {what_ru} стоит перепроверить ({score} из 100)",
                f"Нейрожелі белгілері бар — {what_kk} қайта тексерген жөн ({score}/100)")
    return (f"Явных признаков нейросети не найдено ({score} из 100)",
            f"Нейрожеліге тән анық белгілер табылмады ({score}/100)")


def build_result(p_model: float | None, meta: dict, kind: str, frames: list[dict] | None = None,
                 lang: str = "ru") -> dict:
    reasons_ru: list[str] = []
    reasons_kk: list[str] = []
    notes: list[str] = []
    model_available = p_model is not None
    score = int(round((p_model or 0.0) * 100)) if model_available else 30

    if model_available:
        pct = int(round(p_model * 100))
        if pct >= RED_MIN:
            reasons_ru.append(f"Нейросеть-детектор считает, что это сгенерировано ИИ (вероятность {pct}%)")
            reasons_kk.append(f"Детектор-нейрожелі мұны ЖИ жасаған деп санайды (ықтималдық {pct}%)")
        elif pct >= GREEN_MAX:
            reasons_ru.append(f"Детектор сомневается: вероятность ИИ {pct}%")
            reasons_kk.append(f"Детектор күмәнді: ЖИ ықтималдығы {pct}%")
        else:
            reasons_ru.append(f"Детектор не видит следов генерации (вероятность ИИ {pct}%)")
            reasons_kk.append(f"Детектор генерация іздерін көрмейді (ЖИ ықтималдығы {pct}%)")
    else:
        reasons_ru.append("Нейросеть-детектор на этом сервере недоступна — смотрим только метаданные")
        reasons_kk.append("Бұл серверде детектор-нейрожелі жоқ — тек метадеректерді қарап отырмыз")

    if frames:
        hi = sum(1 for f in frames if (f.get("p") or 0) >= 0.5)
        reasons_ru.append(f"Проверено кадров видео: {len(frames)}, похожих на ИИ: {hi}")
        reasons_kk.append(f"Тексерілген бейне кадрлары: {len(frames)}, ЖИ-ге ұқсайтыны: {hi}")

    if meta.get("c2pa_ai"):
        score = max(score, 95)
        sw = f" ({meta['software']})" if meta.get("software") else ""
        reasons_ru.append(f"В метаданных (C2PA) прямо записано, что файл создан нейросетью{sw}")
        reasons_kk.append(f"Метадеректерде (C2PA) файлды нейрожелі жасағаны тікелей жазылған{sw}")
    elif meta.get("ai_tool"):
        score = max(score, 90)
        reasons_ru.append(f"В метаданных найден генератор ИИ: {meta['ai_tool']}")
        reasons_kk.append(f"Метадеректерде ЖИ генераторы табылды: {meta['ai_tool']}")
    elif meta.get("c2pa"):
        reasons_ru.append("Есть подпись Content Credentials (C2PA) — источник файла записан в метаданных")
        reasons_kk.append("Content Credentials (C2PA) қолтаңбасы бар — файл көзі метадеректерде жазылған")

    if meta.get("camera"):
        reasons_ru.append(f"Есть данные камеры: {meta['camera']} (их можно подделать, это не гарантия)")
        reasons_kk.append(f"Камера деректері бар: {meta['camera']} (оны жасауға болады, кепілдік емес)")
        if not (meta.get("c2pa_ai") or meta.get("ai_tool")):
            score = max(0, score - 5)
    elif kind == "image":
        reasons_ru.append("Нет данных камеры (EXIF). Так бывает у скриншотов и пересланных фото, "
                          "но и у сгенерированных картинок")
        reasons_kk.append("Камера деректері (EXIF) жоқ. Бұл скриншот пен қайта жіберілген фотода да, "
                          "жасанды суретте де болады")

    if not model_available and not (meta.get("c2pa_ai") or meta.get("ai_tool")):
        notes.append("only_main_server")
    score = max(0, min(100, score))
    level = _level(score)
    v_ru, v_kk = _verdict(score, level, kind)
    unknown = not model_available and not (meta.get("c2pa_ai") or meta.get("ai_tool"))
    if unknown:
        # Без нейросети и без явных меток ИИ мы не знаем ответа — не показываем «зелёный».
        level = "unknown"
        what_ru = "видео" if kind == "video" else "фото"
        what_kk = "бейнені" if kind == "video" else "фотоны"
        v_ru = f"Не удалось проверить {what_ru} нейросетью — по метаданным явных меток ИИ нет"
        v_kk = f"{what_kk.capitalize()} нейрожелімен тексеру мүмкін болмады — метадеректерде ЖИ белгісі жоқ"
    res = {
        "kind": kind, "risk": score, "score": score, "level": level,
        "verdict_ru": v_ru, "verdict_kk": v_kk, "verdict": v_kk if lang == "kk" else v_ru,
        "reasons_ru": reasons_ru, "reasons_kk": reasons_kk, "reasons": reasons_kk if lang == "kk" else reasons_ru,
        "ai_probability": None if p_model is None else round(p_model, 3),
        "model_available": model_available, "models": IMAGE_MODELS if model_available else [],
        "metadata": meta, "frames": frames or [],
        "only_main_server": not model_available,
        "message_ru": None if model_available else ONLY_MAIN_RU,
        "message_kk": None if model_available else ONLY_MAIN_KK,
        "disclaimer_ru": DISCLAIMER_RU, "disclaimer_kk": DISCLAIMER_KK,
        "disclaimer": DISCLAIMER_KK if lang == "kk" else DISCLAIMER_RU,
        "notes": notes,
    }
    if unknown:
        res.pop("risk"); res["score"] = None
    return res


# ---------- вход: определить тип ----------

def sniff_kind(data: bytes, filename: str = "", content_type: str = "") -> str:
    head = data[:64]
    if head.startswith(b"\xff\xd8\xff") or head.startswith(b"\x89PNG") or head[:4] == b"RIFF" and head[8:12] == b"WEBP" \
            or head[:6] in (b"GIF87a", b"GIF89a") or head[4:12] in (b"ftypheic", b"ftypheix", b"ftypmif1", b"ftypavif"):
        return "image"
    if head[4:8] == b"ftyp" or head.startswith(b"\x1a\x45\xdf\xa3") or head[:4] == b"RIFF" and head[8:11] == b"AVI" \
            or head.startswith(b"\x00\x00\x01\xba") or head.startswith(b"\x00\x00\x01\xb3"):
        return "video"
    ct = (content_type or "").lower()
    if ct.startswith("image/"):
        return "image"
    if ct.startswith("video/"):
        return "video"
    ext = os.path.splitext(filename or "")[1].lower()
    if ext in (".jpg", ".jpeg", ".png", ".webp", ".gif", ".heic", ".bmp"):
        return "image"
    if ext in (".mp4", ".mov", ".m4v", ".3gp", ".webm", ".mkv", ".avi"):
        return "video"
    return "unknown"


def open_image(data: bytes):
    from PIL import Image
    Image.MAX_IMAGE_PIXELS = 40_000_000
    try:
        import pillow_heif  # noqa: F401  (если установлен — HEIC с iPhone)
        pillow_heif.register_heif_opener()
    except Exception:
        pass
    im = Image.open(io.BytesIO(data))
    im.load()
    return im


def analyze_image(data: bytes, lang: str = "ru") -> dict:
    im = open_image(data)
    meta = metadata_hints(data, pil=im)
    meta["width"], meta["height"] = im.size
    work = im.convert("RGB")
    if max(work.size) > 1600:
        work.thumbnail((1600, 1600))
    scored = score_pil([work])
    p = scored[0]["p"] if scored else None
    r = build_result(p, meta, "image", lang=lang)
    if scored:
        r["per_model"] = scored[0]["per_model"]
    return r


def _ffprobe(path: str) -> dict:
    out = subprocess.run(["ffprobe", "-v", "quiet", "-print_format", "json", "-show_format", "-show_streams", path],
                         capture_output=True, timeout=30)
    return json.loads(out.stdout or b"{}")


def extract_frames(path: str, n: int = VIDEO_FRAMES) -> tuple[list, float]:
    """n кадров равномерно по длительности (ffmpeg). Возвращает (PIL-кадры, длительность)."""
    from PIL import Image
    info = _ffprobe(path)
    dur = 0.0
    try:
        dur = float(info.get("format", {}).get("duration") or 0)
    except Exception:
        dur = 0.0
    if not any(s.get("codec_type") == "video" for s in info.get("streams", [])):
        raise ValueError("нет видеопотока")
    tmp = tempfile.mkdtemp(prefix="shield_frames_")
    try:
        if dur > 0.5:
            fps = n / dur
            vf = f"fps={fps:.5f},scale='min(1024,iw)':-2"
        else:
            vf = "scale='min(1024,iw)':-2"
        subprocess.run(["ffmpeg", "-v", "error", "-nostdin", "-i", path, "-vf", vf, "-frames:v", str(n),
                        "-q:v", "2", os.path.join(tmp, "f%03d.jpg")], capture_output=True, timeout=FFMPEG_TIMEOUT,
                       check=True)
        frames = []
        for fn in sorted(os.listdir(tmp))[:n]:
            with Image.open(os.path.join(tmp, fn)) as im:
                frames.append(im.convert("RGB").copy())
        return frames, dur
    finally:
        shutil.rmtree(tmp, ignore_errors=True)


def analyze_video(data: bytes, lang: str = "ru", filename: str = "") -> dict:
    ext = os.path.splitext(filename or "")[1].lower() or ".mp4"
    if not re.fullmatch(r"\.[a-z0-9]{1,5}", ext):
        ext = ".mp4"
    with tempfile.NamedTemporaryFile(suffix=ext) as f:
        f.write(data)
        f.flush()
        info = _ffprobe(f.name)
        tags = {}
        for src in [info.get("format", {})] + info.get("streams", []):
            for k, v in (src.get("tags") or {}).items():
                tags[str(k).lower()] = str(v)[:200]
        meta = metadata_hints(data, is_video=True, video_tags=tags)
        try:
            dur = float(info.get("format", {}).get("duration") or 0)
        except Exception:
            dur = 0.0
        if not any(s.get("codec_type") == "video" for s in info.get("streams", [])):
            raise ValueError("нет видеопотока")
        if not available():  # запасной сервер: моделей нет — кадры не нужны, только метаданные
            meta["duration_sec"] = round(dur, 1)
            return build_result(None, meta, "video", lang=lang)
        frames, dur = extract_frames(f.name)
    if not frames:
        raise ValueError("не удалось достать кадры")
    meta["duration_sec"] = round(dur, 1)
    scored = score_pil(frames)
    per_frame = None
    p = None
    if scored:
        ps = sorted(s["p"] for s in scored)
        mean = sum(ps) / len(ps)
        top = ps[len(ps) // 2:]  # верхняя половина кадров: дипфейк может быть не во всех кадрах
        p = round(0.5 * mean + 0.5 * (sum(top) / len(top)), 4)
        per_frame = [{"i": i, "p": s["p"]} for i, s in enumerate(scored)]
    r = build_result(p, meta, "video", frames=per_frame, lang=lang)
    r["frames_checked"] = len(frames)
    return r


def only_main_server_response(kind: str, lang: str = "ru") -> dict:
    return build_result(None, {}, kind, lang=lang)
