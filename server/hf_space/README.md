---
title: Shield KZ
emoji: 🛡
colorFrom: blue
colorTo: green
sdk: gradio
sdk_version: 5.49.1
app_file: space.py
pinned: false
license: mit
short_description: "Shield KZ: веб-демо и API против мошенников"
---

# Щит от мошенников KZ — запасной сервер

Публичный API для приложения Shield KZ 2.4.6.

Docker Spaces на бесплатном `cpu-basic` сейчас требуют подписку PRO, поэтому этот Space
запущен как **Gradio + ZeroGPU** (бесплатный тариф). Эндпоинты приложения остаются на CPU.

- `GET /health` — кнопка «Проверить соединение»
- `GET /check-number?phone=`
- `GET /check-getcontact?phone=`
- `POST /analyze-audio`
- также `/report`, `/check-text`, `/check-url`, `/check-receipt`

ИИ-модели голоса на этом запасном инстансе выключены (`DISABLE_MODELS=1`), чтобы сборка
оставалась лёгкой. Номерной классификатор и проверка /health работают без моделей.

2.4.6: `POST /check-media` (фото/видео на нейросеть) и `POST /check-voice-note` (голосовые) здесь отвечают
вежливо «работает только на основном сервере» — нейросети фото и голоса есть только на основном сервере
(туннель). Подсказки по метаданным фото (C2PA, теги генераторов, EXIF) работают и здесь. Лимиты по IP,
очередь тяжёлых обработок и лимиты размера — те же, что на основном сервере.

## Веб-демо для жюри (INNOFEST 2026)

Корень Space (`/`, `/demo`) — страница на казахском (переключатель RU): проверка текста SMS/WhatsApp, номера, ссылки,
чека (фото/PDF, в том числе без QR) и голосового. Актуальный APK — **2.5.12**:
основная [release-сборка](https://huggingface.co/datasets/Beknurrr/shield-kz-apk/resolve/main/ShieldKZ-v2.5.12-release.apk?download=true)
(ставится поверх предыдущей release, удалять приложение не нужно) и
[debug-сборка](https://huggingface.co/datasets/Beknurrr/shield-kz-apk/resolve/main/ShieldKZ-v2.5.12-debug.apk?download=true).
На лендинге Space те же ссылки и QR; `/download/` перенаправляет на release.
Голос на Space не считается (тяжёлых моделей нет): страница пересылает файл на основной сервер, адрес которого берёт из
подписанного объявления ntfy (секрет Space `SHIELD_NTFY_TOPIC`), и честно сообщает, если он недоступен.
Остальные маршруты API приложения не менялись.
