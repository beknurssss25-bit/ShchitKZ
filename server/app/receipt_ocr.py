"""2.5.2: OCR чеков без QR — устойчивее к фото с телефона.

Шаги: EXIF-поворот → серый + автоконтраст → поворот 90/180/270 по OSD tesseract →
выравнивание наклона (±10°) по профилю строк → tesseract rus+kaz (psm 4) построчно, с высотой строк
(крупная строка = сумма на экране чека). Берём вариант, где разобрано больше полей.
"""
from __future__ import annotations

import io
import re

LANG = "rus+kaz"


def _open(data: bytes):
    from PIL import Image, ImageOps
    img = Image.open(io.BytesIO(data))
    try:
        img = ImageOps.exif_transpose(img)
    except Exception:
        pass
    return img.convert("RGB")


def _gray(img):
    from PIL import ImageOps
    g = ImageOps.autocontrast(img.convert("L"), cutoff=1)
    if max(g.size) < 1400:
        k = 1400 / max(g.size)
        g = g.resize((int(g.width * k), int(g.height * k)))
    if max(g.size) > 2600:
        k = 2600 / max(g.size)
        g = g.resize((int(g.width * k), int(g.height * k)))
    return g


def _osd_rotate(g):
    try:
        import pytesseract
        osd = pytesseract.image_to_osd(g, config="--psm 0")
        m = re.search(r"Rotate:\s*(\d+)", osd)
        c = re.search(r"Orientation confidence:\s*([\d.]+)", osd)
        rot = int(m.group(1)) if m else 0
        if rot and (not c or float(c.group(1)) >= 1.5):
            return g.rotate(-rot, expand=True, fillcolor=255)
    except Exception:
        pass
    return g


def deskew_angle(g, max_deg: float = 10.0, step: float = 0.5) -> float:
    """Угол наклона текста по дисперсии горизонтальной проекции (numpy, без OpenCV)."""
    import numpy as np
    small = g.copy()
    small.thumbnail((700, 700))
    a = np.asarray(small, dtype=np.uint8)
    thr = a.mean() - 0.5 * a.std()
    best, best_score = 0.0, -1.0
    from PIL import Image
    ink = Image.fromarray(((a < thr) * 255).astype("uint8"))
    ang = -max_deg
    while ang <= max_deg + 1e-6:
        r = np.asarray(ink.rotate(ang, resample=Image.NEAREST, fillcolor=0), dtype=np.float32)
        prof = r.sum(axis=1)
        score = float(((prof[1:] - prof[:-1]) ** 2).sum())
        if score > best_score:
            best, best_score = ang, score
        ang += step
    return best


def ocr_lines(g, psm: int = 4) -> tuple[str, list[float]]:
    """Текст построчно + высота каждой строки (медиана высот слов)."""
    import pytesseract
    d = pytesseract.image_to_data(g, lang=LANG, config=f"--psm {psm}", output_type=pytesseract.Output.DICT)
    rows: dict[tuple, list] = {}
    for i, t in enumerate(d["text"]):
        t = (t or "").strip()
        if not t:
            continue
        try:
            if float(d["conf"][i]) < 0:
                continue
        except (TypeError, ValueError):
            continue
        key = (d["block_num"][i], d["par_num"][i], d["line_num"][i])
        rows.setdefault(key, []).append((d["left"][i], t, d["height"][i], d["top"][i]))
    lines = []
    for key, ws in rows.items():
        ws.sort()
        hs = sorted(w[2] for w in ws)
        lines.append((min(w[3] for w in ws), " ".join(w[1] for w in ws), float(hs[len(hs) // 2])))
    lines.sort()
    return "\n".join(l[1] for l in lines), [l[2] for l in lines]


VOTE_KEYS = ("amount", "date", "time", "receipt_number", "fiscal_sign", "merchant", "recipient", "sender",
             "payment_method", "transfer_type", "commission")


def _norm(v):
    return re.sub(r"\s+", " ", str(v)).strip().upper() if v is not None else None


def vote(parsed: list[dict], texts: list[str]) -> dict:
    """Голосование по вариантам OCR: значение, которое прочитано чаще всего. Красные сигналы — только
    если их видит больше половины вариантов (шум OCR не должен делать чек «поддельным»)."""
    from collections import Counter
    from .receipt_parse import field_count, fmt_amount
    from . import receipt_checker as rc
    order = sorted(range(len(parsed)), key=lambda i: -field_count(parsed[i]))
    best = dict(parsed[order[0]])
    for k in VOTE_KEYS:
        vals = [_norm(p.get(k)) for p in parsed if p.get(k) is not None]
        if not vals:
            continue
        top, n = Counter(vals).most_common(1)[0]
        # первый вариант (по полноте), у которого это значение — его исходное написание
        for i in order:
            if _norm(parsed[i].get(k)) == top:
                best[k] = parsed[i][k]
                break
    if best.get("amount") is not None:
        best["amount_raw"] = fmt_amount(best["amount"])
    if best.get("date"):
        t = best.get("time") or "00:00"
        best["datetime"] = f"{best['date']} {t}:00"
        d = best["date"].split("-")
        best["date_raw"] = f"{d[2]}.{d[1]}.{d[0]}" + (f" {best['time']}" if best.get("time") else "")
    best["items"] = max((p.get("items") or [] for p in parsed), key=len)
    tot = [p.get("items_total") for p in parsed if p.get("items") and len(p["items"]) == len(best["items"])]
    best["items_total"] = tot[0] if tot else None
    half = len(parsed) / 2
    best["invalid_date"] = next((p["invalid_date"] for p in parsed if p.get("invalid_date")), None) \
        if sum(1 for p in parsed if p.get("invalid_date")) > half else None
    best["status_failed"] = sum(1 for p in parsed if p.get("status_failed")) > half
    for b in ("status_ok", "kaspi_mark", "halyk_mark", "fiscal"):
        best[b] = any(p.get(b) for p in parsed)
    best["bank"] = ("halyk" if best.get("halyk_mark") and not best.get("kaspi_mark")
                    else "kaspi" if best.get("kaspi_mark") and not best.get("halyk_mark") else None)
    best["partial"] = best["bank"] == "halyk"
    dis = [rc.datetimes_disagree(rc.iter_receipt_datetimes(t)) for t in texts]
    best["_disagree"] = next((d for d in dis if d), None) if sum(1 for d in dis if d) > half else None
    best["_voted"] = True
    best["_variants"] = len(parsed)
    return best


def ocr_receipt(data: bytes, max_variants: int = 7) -> dict:
    """OCR чека без QR: несколько вариантов картинки + голосование по полям.
    {'text','heights','angle','variant','parsed','variants'} или {'error', 'text': ''}."""
    try:
        import pytesseract  # noqa: F401
        from PIL import Image, ImageFilter
        import numpy as np
        from .receipt_parse import field_count, parse_text
    except Exception as e:
        return {"error": f"OCR недоступен ({type(e).__name__})", "text": "", "heights": []}
    try:
        img = _open(data)
    except Exception as e:
        return {"error": f"Не удалось прочитать изображение: {type(e).__name__}", "text": "", "heights": []}

    def flat(x):
        # выравнивание освещения: делим на сильно размытую копию
        a = np.asarray(x).astype("float32")
        bg = np.asarray(x.filter(ImageFilter.GaussianBlur(25))).astype("float32")
        return Image.fromarray(np.clip(a / np.maximum(bg, 1) * 255, 0, 255).astype("uint8"))

    try:
        g = _osd_rotate(_gray(img))
        text, hs = ocr_lines(g, 4)
        p = parse_text(text, hs)
        runs = [("plain/4", text, hs, p)]
        core = all(p.get(k) for k in ("amount", "date", "receipt_number"))
        if not (core and field_count(p) >= 5):
            ang = deskew_angle(g)
            r = g.rotate(ang, expand=True, fillcolor=255) if abs(ang) >= 0.75 else g
            med = r.filter(ImageFilter.MedianFilter(3))
            plan = [("plain/6", g, 6), ("deskew/4", r, 4), ("deskew/6", r, 6), ("median/4", med, 4),
                    ("median/6", med, 6), ("flat-median/6", flat(med), 6)]
            if r is g:
                plan = [x for x in plan if not x[0].startswith("deskew")]
            for name, v, psm in plan[: max_variants - 1]:
                t2, h2 = ocr_lines(v, psm)
                runs.append((name, t2, h2, parse_text(t2, h2)))
        else:
            ang = 0.0
        bi = max(range(len(runs)), key=lambda i: field_count(runs[i][3]) * 10 + min(len(runs[i][1]), 400) / 100)
        parsed = vote([r[3] for r in runs], [r[1] for r in runs]) if len(runs) > 1 else dict(runs[0][3], _voted=True,
                                                                                            _variants=1, _disagree=None)
        if len(runs) == 1:
            from . import receipt_checker as rc
            parsed["_disagree"] = rc.datetimes_disagree(rc.iter_receipt_datetimes(runs[0][1]))
        return {"text": runs[bi][1], "heights": runs[bi][2], "angle": ang, "variant": runs[bi][0],
                "parsed": parsed, "variants": len(runs)}
    except Exception as e:
        return {"error": f"OCR не удался: {type(e).__name__}", "text": "", "heights": []}
