"""Правила мошеннических фраз: типичные просьбы кода/карты, RU и KK."""
from app.text_analyzer import analyze_text, level_for


def _at_least(level: str, minimum: str) -> bool:
    order = {"green": 0, "yellow": 1, "red": 2}
    return order[level] >= order[minimum]


# Фразы, которые должны ловиться как запрос кода/карты: не ниже жёлтого, лучше красный.
CODE_OR_CARD = [
    "скажите код",
    "сказать код",
    "можете сказать код",
    "скажите цифры",
    "скажите цифры банковской карты",
    "назовите код из СМС",
    "продиктуйте номер карты",
    "скажите пин-код",
    "назовите пин",
    "введите код",
    "скажите последние цифры карты",
    "назовите CVC",
    "назовите CVV",
    "скажите сивиси",
    "назовите си-ви-си",
    "скажите срок действия карты",
    "кодты айтыңыз",
    "карта нөмірін айтыңыз",
    "сандарды айтыңыз",
    "пин код",
    "соңғы сандары",
    "жарамдылық мерзімі",
    "последние цифры для подтверждения",
    "последние четыре цифры",
    "цифры для подтверждения",
    "код для подтверждения",
    "код подтверждения",
    "три цифры с обратной стороны",
    "соңғы төрт сан",
    "растау коды",
    "соңғы цифрларды растау үшін",
    "соңғы төрт санын айтыңыз",
    "артқы жағындағы үш санды айтыңыз",
]


def test_code_and_card_requests_are_at_least_yellow():
    misses = []
    for phrase in CODE_OR_CARD:
        r = analyze_text(phrase)
        if not _at_least(r["level"], "yellow"):
            misses.append((phrase, r))
        if not (set(r["categories"]) & {"sms_code", "card_data"}):
            misses.append((phrase, r))
    assert not misses, misses


def test_requested_demo_phrases():
    cases = {
        "скажите код": ("red", 60, {"sms_code"}),
        "скажите цифры банковской карты": ("red", 100, {"sms_code", "card_data"}),
        "назовите пин": ("red", 60, {"sms_code"}),
        "можете сказать код": ("red", 60, {"sms_code"}),
        "кодты айтыңыз": ("red", 60, {"sms_code"}),
        "карта нөмірін айтыңыз": ("red", 60, {"card_data"}),
    }
    for phrase, (level, risk, cats) in cases.items():
        r = analyze_text(phrase)
        assert r["level"] == level, (phrase, r)
        assert r["risk"] == risk, (phrase, r)
        assert cats <= set(r["categories"]), (phrase, r)


def test_authority_knb_full_title():
    r = analyze_text("я сотрудник комитета национальной безопасности")
    assert "authority" in r["categories"]
    assert r["risk"] == 25 and r["level"] == "green"  # одна легенда без просьбы — ещё не красный

    kk = analyze_text("ұлттық қауіпсіздік комитеті қызметкері")
    assert "authority" in kk["categories"]
    assert kk["risk"] == 25


def test_other_scam_requests():
    money = analyze_text("переведите деньги на другой счёт")
    assert "money_transfer" in money["categories"]
    assert _at_least(money["level"], "yellow")

    app = analyze_text("откройте приложение банка")
    assert "remote_access" in app["categories"]
    assert app["level"] == "yellow" and app["risk"] == 50

    conf = analyze_text("подтвердите операцию")
    assert "confirm_operation" in conf["categories"]
    assert conf["level"] == "yellow" and conf["risk"] == 35

    kk_money = analyze_text("басқа шотқа аударыңыз")
    assert "money_transfer" in kk_money["categories"]

    kk_app = analyze_text("банк қосымшасын ашыңыз")
    assert "remote_access" in kk_app["categories"]

    kk_conf = analyze_text("операцияны растаңыз")
    assert "confirm_operation" in kk_conf["categories"]


def test_authority_plus_code_is_red():
    r = analyze_text("Я сотрудник комитета национальной безопасности, назовите код из СМС")
    assert set(r["categories"]) >= {"authority", "sms_code"}
    assert r["level"] == "red" and r["risk"] >= 80


def test_safe_phrases_stay_green():
    for phrase in (
        "Привет, купи хлеб по дороге",
        "Вот промокод на скидку в магазине",
        "Назовите код домофона когда приедете",
        "Спасибо, до встречи завтра",
        "последние новости",
        "вызвал эвакуатор",
        "купил машину",
        "техпаспорт лежит в бардачке",
        "какое ДТП на дороге",
        "поехал в ЦОН",
    ):
        r = analyze_text(phrase)
        assert r["level"] == "green" and r["risk"] == 0, (phrase, r)


def test_level_for_thresholds():
    assert level_for(29) == "green"
    assert level_for(30) == "yellow"
    assert level_for(59) == "yellow"
    assert level_for(60) == "red"


def test_last_digits_and_confirmation_are_red():
    for phrase in (
        "последние цифры для подтверждения",
        "соңғы цифрларды растау үшін",
        "соңғы төрт санын айтыңыз",
        "артқы жағындағы үш санды айтыңыз",
        "растау коды",
        "три цифры с обратной стороны",
        "код подтверждения",
    ):
        r = analyze_text(phrase)
        assert r["level"] == "red" and r["risk"] >= 60, (phrase, r)
        assert set(r["categories"]) & {"sms_code", "card_data"}, (phrase, r)


def test_pressure_secrecy_is_at_least_yellow():
    for phrase in ("ешкімге айтпаңыз", "никому не говорите", "тайна следствия", "тергеу құпиясы"):
        r = analyze_text(phrase)
        assert _at_least(r["level"], "yellow"), (phrase, r)
        assert "pressure" in r["categories"], (phrase, r)


def test_car_scam_phrases():
    phrases = [
        "родственник попал в ДТП",
        "авария без протокола",
        "жол апаты",
        "ЖКО",
        "көлік апатына түсті",
        "айыппұл",
        "машина на эвакуаторе",
        "машина на штрафстоянке",
        "айыптұрақ",
        "көлік эвакуаторда",
        "полис ОСАГО аннулирован",
        "полис ОГПО аннулирован",
        "сақтандыру полисі жойылды",
        "данные техпаспорта",
        "техпаспорт деректері",
        "оплатите доставку авто",
        "задаток за машину",
        "кепілдік ақы",
        "вы виновник аварии",
        "жол апатында сіз кінәлісіз",
    ]
    for phrase in phrases:
        r = analyze_text(phrase)
        assert "car_scam" in r["categories"], (phrase, r)
        assert _at_least(r["level"], "yellow"), (phrase, r)
    pay = analyze_text("штраф оплатите по ссылке")
    assert pay["level"] == "red" and {"car_scam", "money_transfer"} <= set(pay["categories"])
    kk_pay = analyze_text("айыппұлды сілтеме бойынша төлеңіз")
    assert kk_pay["level"] == "red"


def test_general_scam_phrases_and_combos():
    hits = {
        "перекрыть кредит": "blocked",
        "отменить кредит": "blocked",
        "несиені жабу": "blocked",
        "номер будет отключён": "blocked",
        "продлите договор": "blocked",
        "нөміріңіз өшіріледі": "blocked",
        "eGov скомпрометирована": "blocked",
        "ЭЦП скомпрометирована": "blocked",
        "ЭЦҚ бұзылған": "blocked",
        "компенсация от государства": "prize",
        "выплата от государства": "prize",
        "өтемақы": "prize",
        "переключу на следователя": "authority",
        "тергеушіге қосамын": "authority",
        "посылка задержана": "parcel",
        "сәлемдеме ұсталды": "parcel",
        "безопасный счёт": "money_transfer",
        "қауіпсіз шот": "money_transfer",
        "установите AnyDesk": "remote_access",
        "установите приложение для защиты": "remote_access",
    }
    for phrase, cat in hits.items():
        r = analyze_text(phrase)
        assert cat in r["categories"] and r["risk"] > 0, (phrase, r)

    combo = analyze_text("посылка задержана, оплатите по ссылке")
    assert combo["level"] == "red"
    combo2 = analyze_text("номер будет отключён, переведите деньги")
    assert combo2["level"] == "red"
    combo3 = analyze_text("перекрыть кредит и переведите на безопасный счёт")
    assert combo3["level"] == "red"
