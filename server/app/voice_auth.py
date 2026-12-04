"""2.5.2: «Голос настоящий или ИИ?» для голосовых и видео (казахский и русский).

Новая логика в отдельном файле: защищённые audio_analyzer.py / обработчик /analyze-audio НЕ меняются.

Модели (бесплатные, CPU): NII AntiDeepfake (SpeechAntiSpoofingBenchmarks, wav2vec2/MMS + линейная голова,
обучены на ~18k ч реальной и синтезированной речи на многих языках). Веса — fairseq, переносим в HF Wav2Vec2Model.
Лицензия моделей CC BY-NC-SA 4.0 (некоммерческая) — для конкурса/демо подходит, для продажи нужна замена.

Окна по 4 с (до MAX_WINDOWS), тихие окна пропускаем, по окнам — медиана (сглаживание), по моделям — среднее.
Пороги — по языку (CALIB, подобраны на нашем наборе KZ/RU, см. shield_252_notes/voice_eval).
Ответ честный, три метки: «похож на настоящий» / «возможно ИИ-голос» / «не уверено» + процент + оговорка.
"""
from __future__ import annotations

import glob
import json
import logging
import os
import re
import threading
import time

import numpy as np

log = logging.getLogger("shield.voice_auth")

SR = 16000
WIN = 4 * SR
MAX_WINDOWS = int(os.environ.get("VOICE_AUTH_WINDOWS", "6"))
MIN_SPEECH_SEC = 1.5
ENABLED = os.environ.get("VOICE_AUTH", "1") == "1" and os.environ.get("DISABLE_MODELS", "0") != "1"
HUB = os.environ.get("VOICE_AUTH_HUB", "/workspace/shield_models/hf/hub")

# ---- Калибровка (легко править): модели ансамбля и пороги по языку --------------------------------------
# ai_percent = среднее по моделям медианы окон × 100.  >= hi -> «возможно ИИ», <= lo -> «похож на настоящий».
MODELS = [m for m in os.environ.get("VOICE_AUTH_MODELS", "SpeechAntiSpoofingBenchmarks/Wav2Vec2-Large-AntiDeepfake").split(",") if m]
CALIB = {
    # Подобрано на нашем наборе (ogg/opus 16 кГц, 24 кбит/с как в WhatsApp), см. shield_252_notes/voice_eval/threeway.py:
    # реальная речь KZ (KSC + запись учителя) q90 = 0.011, RU (Golos crowd) q90 = 0.005; ИИ — обычно > 0.5.
    "kk": {"lo": 0.02, "hi": 0.50},
    "ru": {"lo": 0.01, "hi": 0.50},
    "default": {"lo": 0.01, "hi": 0.50},
}

TEXT = {
    "real": ("Голос: похож на настоящий", "Дауыс: нағыз дауысқа ұқсайды"),
    "ai": ("Возможно ИИ-голос", "ЖИ дауысы болуы мүмкін"),
    "unsure": ("Не уверено", "Сенімді емес"),
    "na": ("Голос не удалось оценить (слишком коротко или нет речи)", "Дауысты бағалау мүмкін болмады (тым қысқа немесе сөз жоқ)"),
    "off": ("Оценка голоса работает только на основном сервере", "Дауысты бағалау тек негізгі серверде жұмыс істейді"),
}
DISCLAIMER = (
    "Это оценка нейросети, а не доказательство: новые ИИ-голоса бывают неотличимы, а плохая связь иногда похожа на ИИ. "
    "Если просят деньги или код — перезвоните человеку на его обычный номер.",
    "Бұл нейрожелінің бағасы, дәлел емес: жаңа ЖИ дауыстарын ажырату қиын, ал нашар байланыс кейде ЖИ-ге ұқсайды. "
    "Ақша не код сұраса — адамға оның әдеттегі нөміріне өзіңіз қоңырау шалыңыз.",
)


def _map(k: str):
    k = k.replace("m_ssl.model.", "")
    m = re.match(r"feature_extractor\.conv_layers\.(\d+)\.0\.(weight|bias)", k)
    if m:
        return f"feature_extractor.conv_layers.{m[1]}.conv.{m[2]}"
    m = re.match(r"feature_extractor\.conv_layers\.(\d+)\.2\.1\.(weight|bias)", k)
    if m:
        return f"feature_extractor.conv_layers.{m[1]}.layer_norm.{m[2]}"
    m = re.match(r"feature_extractor\.conv_layers\.0\.2\.(weight|bias)", k)
    if m:
        return f"feature_extractor.conv_layers.0.layer_norm.{m[1]}"
    if k.startswith("post_extract_proj."):
        return k.replace("post_extract_proj", "feature_projection.projection")
    if k in ("layer_norm.weight", "layer_norm.bias"):
        return "feature_projection." + k
    if k == "encoder.pos_conv.0.bias":
        return "encoder.pos_conv_embed.conv.bias"
    if k == "encoder.pos_conv.0.weight_g":
        return "encoder.pos_conv_embed.conv.parametrizations.weight.original0"
    if k == "encoder.pos_conv.0.weight_v":
        return "encoder.pos_conv_embed.conv.parametrizations.weight.original1"
    m = re.match(r"encoder\.layers\.(\d+)\.(.*)", k)
    if m:
        i, rest = m[1], m[2]
        rest = (rest.replace("self_attn_layer_norm", "layer_norm").replace("self_attn.", "attention.")
                .replace("fc1", "feed_forward.intermediate_dense").replace("fc2", "feed_forward.output_dense"))
        return f"encoder.layers.{i}.{rest}"
    if k.startswith("encoder.layer_norm"):
        return k
    return None


class _AntiDeepfake:
    def __init__(self, snap_dir: str):
        import torch
        from safetensors.torch import load_file
        from transformers import Wav2Vec2Config, Wav2Vec2Model
        cfg = json.load(open(os.path.join(snap_dir, "config.json")))
        cfg.pop("architectures", None)
        self.ssl = Wav2Vec2Model(Wav2Vec2Config(**cfg))
        sd = load_file(os.path.join(snap_dir, "model.safetensors"))
        new, head = {}, {}
        for k, v in sd.items():
            if k.startswith("proj_fc."):
                head[k[len("proj_fc."):]] = v
                continue
            nk = _map(k)
            if nk:
                new[nk] = v
        missing, _ = self.ssl.load_state_dict(new, strict=False)
        missing = [m for m in missing if "masked_spec_embed" not in m]
        if missing:
            raise RuntimeError(f"missing weights: {missing[:3]}")
        self.fc = torch.nn.Linear(head["weight"].shape[1], head["weight"].shape[0])
        self.fc.load_state_dict(head)
        self.ssl.eval(); self.fc.eval()

    def fake_probs(self, windows: list[np.ndarray]) -> list[float]:
        import torch
        import torch.nn.functional as F
        out = []
        with torch.inference_mode():
            for w in windows:
                x = torch.from_numpy(w.astype("float32"))
                x = F.layer_norm(x, x.shape).unsqueeze(0)
                h = self.ssl(x).last_hidden_state
                out.append(float(torch.softmax(self.fc(h.mean(dim=1)), -1)[0, 0]))
        return out


_models: dict[str, _AntiDeepfake] = {}
_load_error: str | None = None
_lock = threading.Lock()      # одна оценка за раз (CPU), загрузка — тоже под замком


def _snap(repo: str) -> str | None:
    hits = glob.glob(os.path.join(HUB, f"models--{repo.replace('/', '--')}", "snapshots", "*", "model.safetensors"))
    return os.path.dirname(hits[0]) if hits else None


def _ensure_loaded() -> bool:
    global _load_error
    if not ENABLED:
        return False
    if len(_models) == len(MODELS):
        return True
    try:
        for repo in MODELS:
            if repo in _models:
                continue
            d = _snap(repo)
            if not d:
                raise FileNotFoundError(f"no weights for {repo}")
            t0 = time.time()
            _models[repo] = _AntiDeepfake(d)
            log.info("voice_auth: loaded %s in %.1fs", repo, time.time() - t0)
        _load_error = None
        return True
    except Exception as e:  # модель недоступна — честное «na», без падения
        _load_error = f"{type(e).__name__}: {e}"
        log.warning("voice_auth unavailable: %s", _load_error)
        return False


def available() -> bool:
    with _lock:
        return _ensure_loaded()


def status() -> dict:
    """Для /health: без загрузки моделей."""
    return {"enabled": ENABLED, "loaded": len(_models) == len(MODELS) and bool(_models),
            "models": [m.split("/")[-1] for m in MODELS], "error": _load_error}


def warmup() -> None:
    try:
        if available():
            score(np.random.RandomState(0).randn(SR * 2).astype("float32") * 0.05, "ru")
    except Exception as e:
        log.warning("voice_auth warmup failed: %s", e)


def windows(audio: np.ndarray) -> list[np.ndarray]:
    """Окна по 4 с; тихие (нет речи) пропускаем; короткий хвост ≥1 с дополняем повтором."""
    a = np.asarray(audio, dtype="float32")
    if a.size < SR:
        return []
    peak = float(np.max(np.abs(a))) or 1.0
    out = []
    for s in range(0, a.size, WIN):
        c = a[s:s + WIN]
        if c.size < SR:
            break
        rms = float(np.sqrt(np.mean(c ** 2)))
        if rms < max(0.004, 0.02 * peak):  # тишина/фон
            continue
        if c.size < WIN:
            c = np.tile(c, int(np.ceil(WIN / c.size)))[:WIN]
        out.append(c)
        if len(out) >= MAX_WINDOWS:
            break
    return out


def label_for(p: float | None, lang: str) -> str:
    if p is None:
        return "na"
    c = CALIB.get(lang, CALIB["default"])
    if p >= c["hi"]:
        return "ai"
    if p <= c["lo"]:
        return "real"
    return "unsure"


def build(label: str, p: float | None, lang: str, n_windows: int = 0, extra: dict | None = None) -> dict:
    ru, kk = TEXT[label]
    res = {
        "label": "na" if label == "off" else label, "label_ru": ru, "label_kk": kk,
        "ai_percent": None if p is None else int(round(p * 100)),
        "language": lang, "windows": n_windows, "models": [m.split("/")[-1] for m in MODELS],
        "disclaimer_ru": DISCLAIMER[0], "disclaimer_kk": DISCLAIMER[1],
    }
    if label == "off":
        res["only_main_server"] = True
    if extra:
        res.update(extra)
    return res


def score(audio: np.ndarray, lang: str | None) -> dict:
    """audio: float32 16 кГц моно. lang: 'kk'/'ru'/None (определённый язык речи)."""
    lang = lang if lang in ("kk", "ru") else "default"
    if not ENABLED:
        return build("off", None, lang)
    ws = windows(audio)
    if not ws:
        return build("na", None, lang)
    t0 = time.time()
    with _lock:
        if not _ensure_loaded():
            return build("na", None, lang, extra={"error": "model_unavailable"})
        per_model = {}
        for repo, m in _models.items():
            per_model[repo.split("/")[-1]] = m.fake_probs(ws)
    # сглаживание: медиана по окнам (одно «шумное» окно не решает), затем среднее по моделям
    p = float(np.mean([np.median(v) for v in per_model.values()]))
    lbl = label_for(p, lang)
    # одно короткое окно — без уверенных выводов о «настоящем»
    if len(ws) == 1 and lbl == "real" and p > CALIB.get(lang, CALIB["default"])["lo"] / 2:
        lbl = "unsure"
    return build(lbl, p, lang, len(ws), {
        "window_scores": {k: [round(x, 3) for x in v] for k, v in per_model.items()},
        "ms": int((time.time() - t0) * 1000),
    })


def score_wav_bytes(wav: bytes, lang: str | None) -> dict:
    """WAV pcm_s16le 16 кГц моно (как отдаёт _voice_to_wav) -> score()."""
    import io
    import wave
    try:
        with wave.open(io.BytesIO(wav)) as w:
            if w.getsampwidth() != 2:
                raise ValueError("need 16-bit")
            sr = w.getframerate()
            pcm = np.frombuffer(w.readframes(w.getnframes()), dtype="<i2").astype("float32") / 32768.0
            if w.getnchannels() > 1:
                pcm = pcm.reshape(-1, w.getnchannels()).mean(axis=1)
        if sr != SR:
            idx = np.arange(0, pcm.size, sr / SR)
            pcm = np.interp(idx, np.arange(pcm.size), pcm).astype("float32")
    except Exception:
        return build("na", None, lang if lang in ("kk", "ru") else "default", extra={"error": "bad_audio"})
    return score(pcm, lang)


def relabel(res: dict, lang: str | None) -> dict:
    """Пересчитать метку под язык, определённый расшифровкой (оценка шла параллельно, до расшифровки)."""
    if not res or res.get("ai_percent") is None or lang not in ("kk", "ru"):
        return res
    p = res["ai_percent"] / 100.0
    lbl = label_for(p, lang)
    if res.get("windows") == 1 and lbl == "real" and p > CALIB[lang]["lo"] / 2:
        lbl = "unsure"
    res.update({"label": lbl, "label_ru": TEXT[lbl][0], "label_kk": TEXT[lbl][1], "language": lang})
    return res
