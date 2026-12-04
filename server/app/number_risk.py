"""Локальная оценка риска номера. Веса совпадают с NumberRisk.kt — менять оба файла вместе.

План нумерации РК:
  ITU-T, сообщение Минцифры РК от 1.VI.2022: национальный номер — 11 цифр, код страны +7,
  формат мобильного +7 NDC XXXXXXX.
  Мобильные NDC: 700, 701, 702, 705, 706, 707, 708, 747, 771, 775, 776, 777, 778
  (700/707/708/747 — Mobile Telecom Service / Tele2-Altel; 701/702/775/778 — Kcell;
   705/706/771/776/777 — KaR-Tel / Beeline).
  703 и 704 в этом перечне нет. 750 — dial-up интернет; 751 — VoIP-доступ.
  Соглашение РК/РФ о зоне «7» (ITU, 4.V.2026, сила с 3.XII.2025): РК +7 0, +7 6, +7 7;
  мобильные +7 9XX — диапазон РФ.
Спутник / международные сети / премиум (ITU-T E.164): +870 Inmarsat, +881 GMSS,
  +882/+883 международные сети, +979 IPR, +808 shared cost, +878 UPT.
"""
from __future__ import annotations

import re

BASE = 40
HIDDEN = 35
WRONG_LENGTH = 30
SHORT_SPOOF = 35
NON_KZ_CC = 20
RU_MOBILE_9XX = 30
RF_NON_MOBILE = 15
SATELLITE_PREMIUM = 45
KZ_VOIP_751 = 25
KZ_DIALUP_750 = 15
UNASSIGNED_MOBILE_LIKE = 25
KZ_MOBILE_OK = -20
KZ_GEO_LIKE = -5
REPEATED = 15
SEQUENTIAL = 12
NOT_IN_CONTACTS = 8
IN_CONTACTS = -25
NIGHT = 12
REPORTS_SPAM = 50
REPORTS_SOME = 20
REPORTS_NONE = -10
GETCONTACT_HIGH = 30

KZ_MOBILE_NDC = {"700", "701", "702", "705", "706", "707", "708", "747", "771", "775", "776", "777", "778"}
INTL_SPECIAL_PREFIXES = ("870", "871", "872", "873", "874", "881", "882", "883", "979", "808", "878")


def normalize(raw: str) -> str | None:
    d = re.sub(r"\D", "", raw or "")
    if len(d) == 11 and d[0] in "78":
        d = "7" + d[1:]
    elif len(d) == 10:
        d = "7" + d
    elif not (7 <= len(d) <= 15):
        return None
    return "+" + d


def _repeated(digits: str) -> bool:
    if len(digits) < 4:
        return False
    run = 1
    for i in range(1, len(digits)):
        if digits[i] == digits[i - 1]:
            run += 1
            if run >= 4:
                return True
        else:
            run = 1
    return False


def _sequential(digits: str) -> bool:
    if len(digits) < 4:
        return False
    up = down = 1
    for i in range(1, len(digits)):
        diff = int(digits[i]) - int(digits[i - 1])
        if diff == 1:
            up += 1
            down = 1
        elif diff == -1:
            down += 1
            up = 1
        else:
            up = down = 1
        if up >= 4 or down >= 4:
            return True
    return False


def assess(
    raw: str,
    *,
    in_contacts: bool = False,
    hour: int | None = None,
    reports: int | None = None,
    report_threshold: int = 3,
    getcontact_high_risk: bool | None = None,
) -> dict:
    reasons_ru: list[str] = []
    reasons_kk: list[str] = []
    score = BASE

    def add(delta: int, ru: str, kk: str) -> None:
        if delta == 0:
            return
        reasons_ru.append(ru)
        reasons_kk.append(kk)

    text = (raw or "").strip()
    if not text:
        score += HIDDEN
        add(HIDDEN, "Номер скрыт или недоступен", "Нөмір жасырын немесе қолжетімсіз")
    else:
        d = re.sub(r"\D", "", text)
        e164 = normalize(text)
        intl = (e164[1:] if e164 else d)

        if len(d) < 10:
            score += SHORT_SPOOF
            add(SHORT_SPOOF, "Слишком короткий номер — похоже на подмену", "Нөмір тым қысқа — ауыстыруға ұқсайды")
        elif e164 and intl.startswith("7") and len(intl) != 11:
            score += WRONG_LENGTH
            add(WRONG_LENGTH, "Нестандартная длина для номера зоны +7 (ожидается 11 цифр)", "+7 аймағы үшін ұзындығы стандартты емес (11 цифр күтіледі)")
        elif len(d) > 15 or (e164 is None and not (10 <= len(d) <= 15)):
            score += WRONG_LENGTH
            add(WRONG_LENGTH, "Нестандартная длина номера", "Нөмірдің ұзындығы стандартты емес")

        if intl:
            special = next((p for p in INTL_SPECIAL_PREFIXES if intl.startswith(p)), None)
            if special:
                score += SATELLITE_PREMIUM
                add(SATELLITE_PREMIUM, f"Спутниковый, международный сетевой или премиум-диапазон (+{special})", f"Спутниктік, халықаралық желілік немесе премиум диапазон (+{special})")
            elif not intl.startswith("7"):
                score += NON_KZ_CC
                add(NON_KZ_CC, "Международный номер (код страны не +7)", "Халықаралық нөмір (ел коды +7 емес)")
            elif len(intl) >= 4:
                ndc = intl[1:4]
                if ndc.startswith("9"):
                    score += RU_MOBILE_9XX
                    add(RU_MOBILE_9XX, "Код +7 9XX — российский мобильный диапазон", "+7 9XX коды — Ресейдің мобильді диапазоны")
                elif intl[1] in "23458":
                    score += RF_NON_MOBILE
                    add(RF_NON_MOBILE, f"Код +7 {intl[1]}XX — диапазон РФ, не Казахстан", f"+7 {intl[1]}XX коды — РФ диапазоны, Қазақстан емес")
                elif ndc == "751":
                    score += KZ_VOIP_751
                    add(KZ_VOIP_751, "Код 751 — VoIP-доступ по плану нумерации РК", "751 коды — ҚР нөмірлеу жоспарындағы VoIP-қолжетімділік")
                elif ndc == "750":
                    score += KZ_DIALUP_750
                    add(KZ_DIALUP_750, "Код 750 — интернет-доступ (dial-up) по плану нумерации РК", "750 коды — ҚР нөмірлеу жоспарындағы интернет-қолжетімділік (dial-up)")
                elif ndc in KZ_MOBILE_NDC and len(intl) == 11:
                    score += KZ_MOBILE_OK
                    add(KZ_MOBILE_OK, f"Формат совпадает с планом нумерации РК (мобильный {ndc})", f"Формат ҚР нөмірлеу жоспарына сәйкес (мобильді {ndc})")
                elif intl[1] == "7" and ndc not in KZ_MOBILE_NDC and len(intl) == 11:
                    looks_geographic = ndc != "747" and len(ndc) >= 2 and ndc[1] in "1234"
                    if looks_geographic:
                        score += KZ_GEO_LIKE
                        add(KZ_GEO_LIKE, f"Похож на городской номер РК (код {ndc})", f"ҚР қалалық нөміріне ұқсайды ({ndc} коды)")
                    else:
                        score += UNASSIGNED_MOBILE_LIKE
                        add(UNASSIGNED_MOBILE_LIKE, f"Префикс {ndc} не входит в выделенные мобильные коды РК", f"{ndc} префиксі ҚР бөлінген мобильді кодтарына кірмейді")

        if _repeated(d):
            score += REPEATED
            add(REPEATED, "Повторяющиеся цифры", "Қайталанатын цифрлар")
        if _sequential(d):
            score += SEQUENTIAL
            add(SEQUENTIAL, "Последовательные цифры", "Ретті цифрлар")

    if in_contacts:
        score += IN_CONTACTS
        add(IN_CONTACTS, "Номер есть в контактах", "Нөмір контакттерде бар")
    elif text:
        score += NOT_IN_CONTACTS
        add(NOT_IN_CONTACTS, "Номер отсутствует в контактах", "Нөмір контакттерде жоқ")

    if hour is not None and (hour <= 5 or hour >= 23):
        score += NIGHT
        add(NIGHT, "Звонок в ночное время", "Түнгі уақыттағы қоңырау")

    if reports is not None:
        if reports >= report_threshold:
            score += REPORTS_SPAM
            add(REPORTS_SPAM, f"В базе жалоб: {reports} (порог {report_threshold})", f"Шағым базасында: {reports} (шегі {report_threshold})")
        elif reports > 0:
            score += REPORTS_SOME
            add(REPORTS_SOME, f"В базе жалоб: {reports}", f"Шағым базасында: {reports}")
        else:
            score += REPORTS_NONE
            add(REPORTS_NONE, "Жалоб в базе нет", "Базада шағым жоқ")

    if getcontact_high_risk:
        score += GETCONTACT_HIGH
        add(GETCONTACT_HIGH, "Getcontact: высокорисковые метки", "Getcontact: жоғары тәуекелді белгілер")

    score = max(0, min(100, score))
    if score >= 70:
        band = "high"
    elif score <= 20:
        band = "low"
    else:
        band = "mid"
    return {
        "score": score,
        "band": band,
        "confident": score >= 70 or score <= 20,
        "reasons_ru": reasons_ru,
        "reasons_kk": reasons_kk,
        "estimate": True,
    }
