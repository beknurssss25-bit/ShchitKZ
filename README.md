# Щит KZ / Shield KZ — Android-приложение против мошенников

Алаяқтарға қарсы Android-қосымша: нөмір, сілтеме, QR, чек, ИИ-фото және ИИ-дауыс.

Приложение проверяет:

- телефонные номера (сверка с базой жалоб, метки вроде «Мошенник» / «Проверенный»);
- ссылки (правила против фишинга);
- QR-коды (считывание и та же проверка ссылки; у QR на чеке — что адрес настоящий);
- чеки по фото или PDF, в том числе без QR: приложение читает текст и сверяет сумму, дату, номер операции и получателя;
- фото и видео на генерацию ИИ (модель **Ateeqq/ai-vs-human-image-detector**, на телефоне);
- голосовые сообщения WhatsApp и Telegram на ИИ-голос (модель **SpeechAntiSpoofingBenchmarks/Wav2Vec2-Large-AntiDeepfake**, на телефоне и на сервере).

Клиент написан на **Kotlin**, сервер — на **Python (FastAPI)**. Рабочий проект: [https://beknurrr-shield-kz.hf.space](https://beknurrr-shield-kz.hf.space).

Версия исходников в этом репозитории — **2.5.12** (`versionCode` 32), с офлайн-моделями на телефоне.

Проект для **INNOFEST Kyzylorda 2026**, секция AI Software Development.

## Скачать приложение

Основная сборка — **2.5.12 release**. Она ставится поверх предыдущей release-версии (2.4.x / 2.5.0–2.5.6), удалять приложение не нужно:

- [ShieldKZ-v2.5.12-release.apk](https://huggingface.co/datasets/Beknurrr/shield-kz-apk/resolve/main/ShieldKZ-v2.5.12-release.apk?download=true) — 585.4 MB (613 828 537 байт), SHA-256 `81b7187c4939c8ac1306850ccd529285383d61e5bcbd9e1e95395f61f760eb88`

Debug-сборка 2.5.12 (другая подпись, поверх release не встанет):

- [ShieldKZ-v2.5.12-debug.apk](https://huggingface.co/datasets/Beknurrr/shield-kz-apk/resolve/main/ShieldKZ-v2.5.12-debug.apk?download=true) — 586.5 MB (614 992 883 байт), SHA-256 `858113a626ef975b00c1e9b420178d67253db0a39758d619833920fc9ca5a8ca`

APK лежат в датасете [Beknurrr/shield-kz-apk](https://huggingface.co/datasets/Beknurrr/shield-kz-apk), в этот репозиторий они не входят.

## Структура папок

```
android/          Kotlin-клиент (Gradle, package kz.shield.app)
server/           Python-сервер FastAPI
  app/            API: номера, ссылки, чеки, голос, фото/видео
  tests/          тесты сервера
  samples/        демо-примеры (синтетические чеки и записи)
  hf_space/       обёртка для запасного Hugging Face Space
screenshots/      снимки экранов приложения
PRIVACY.md        что приложение отправляет и куда
CHANGES.md        история изменений
```

Секреты, ключи подписи, веса моделей и APK в репозиторий не входят.

## Модели ИИ

Модели **не хранятся в git**. Их нужно скачать или экспортировать отдельно.

**На телефоне** (файлы кладутся в `android/app/src/main/assets/models/`, см. README в этой папке):

- фото/видео: **Ateeqq/ai-vs-human-image-detector**;
- голос: **SpeechAntiSpoofingBenchmarks/Wav2Vec2-Large-AntiDeepfake**.

Лицензия голосовой модели — **CC BY-NC-SA** (некоммерческое использование, указание автора, распространение на тех же условиях).

**На сервере** (скачиваются с Hugging Face при первом запуске или при сборке Docker-образа):

- голосовые: **SpeechAntiSpoofingBenchmarks/Wav2Vec2-Large-AntiDeepfake**;
- живой звонок: **mo-thecreator/Deepfake-audio-detection**;
- речь в текст: **faster-whisper**, модель **base**.

## Как собрать Android-приложение

Нужны **JDK 17** и **Android SDK**. В папке `android/` создайте `local.properties` со строкой `sdk.dir=...` (этот файл в git не попадает).

Для полной офлайн-сборки 2.5.8 положите ONNX-модели в `android/app/src/main/assets/models/`, как описано выше.

Библиотека `onnxruntime-android` 1.32.0 подтягивается из Maven Central (нужен интернет при первой сборке). Для сборки без интернета её AAR/JAR можно положить в `android/localrepo/`, как указано в `settings.gradle.kts`. Эти файлы больше 50 МБ, поэтому в репозиторий они не входят.

Подпись release-сборки — снаружи проекта: файл `~/.secrets/shield_release.properties` или путь из переменной `SHIELD_SIGNING_PROPS`. Если файла нет, release собирается неподписанным.

Тема и публичный ключ канала автообновления адреса сервера задаются в `android/channel.properties` (образец — `channel.properties.example`). Приватный ключ в репозиторий не кладётся.

```bash
cd android
./gradlew :app:assembleDebug
# release:
./gradlew :app:assembleRelease
```

APK появится в `android/app/build/outputs/apk/`.

## Как запустить сервер

Нужны Python 3.11+, пакеты Tesseract (русский и казахский), `libzbar0` и `ffmpeg`.

```bash
cd server
python3 -m venv .venv
source .venv/bin/activate
pip install torch --index-url https://download.pytorch.org/whl/cpu
pip install -r requirements.txt
uvicorn app.main:app --host 0.0.0.0 --port 7860
```

Документация API: `/docs`. Демо-страница: `/`. Образы Docker и запасной Space описаны в `server/Dockerfile` и `server/hf_space/`.

Ключи сторонних сервисов (VirusTotal, Getcontact/JoJ, токен Hugging Face) задаются переменными окружения или файлами вне репозитория. Без ключей соответствующие проверки просто не включаются.

```bash
cd server
DISABLE_MODELS=1 pytest -q
```

## Конфиденциальность

См. [PRIVACY.md](PRIVACY.md).
