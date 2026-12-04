# Модели для офлайн-проверки (версия 2.5.7)

Веса в репозиторий не входят: файлы большие и у голосовой модели отдельная лицензия.

Положите сюда два файла, затем соберите приложение:

| Файл | Откуда |
|---|---|
| `image_ai_detector.onnx` | модель **Ateeqq/ai-vs-human-image-detector** (экспорт в ONNX) |
| `voice_antideepfake_int8.onnx` | модель **SpeechAntiSpoofingBenchmarks/Wav2Vec2-Large-AntiDeepfake** (экспорт в ONNX, затем квантование int8) |

Лицензия голосовой модели — **CC BY-NC-SA**: нельзя использовать в коммерческих целях без разрешения автора, при распространении нужно указать автора и сохранить ту же лицензию.

На сервере модели скачиваются с Hugging Face при первом запуске и в репозиторий тоже не кладутся:

- **SpeechAntiSpoofingBenchmarks/Wav2Vec2-Large-AntiDeepfake** — проверка голосовых сообщений
- **mo-thecreator/Deepfake-audio-detection** — проверка живого звонка
- **faster-whisper**, модель **base** — речь в текст
