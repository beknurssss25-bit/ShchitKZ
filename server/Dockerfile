# Сервер «Щит от мошенников KZ» — образ для Hugging Face Spaces (Docker SDK) / Render / любого Docker-хостинга
FROM python:3.11-slim

RUN apt-get update && apt-get install -y --no-install-recommends ffmpeg libsndfile1 tesseract-ocr tesseract-ocr-rus tesseract-ocr-kaz libzbar0 && rm -rf /var/lib/apt/lists/*

# HF Spaces запускает контейнер от пользователя с UID 1000
RUN useradd -m -u 1000 user
ENV HOME=/home/user PATH=/home/user/.local/bin:$PATH \
    HF_HOME=/home/user/models/hf WHISPER_DIR=/home/user/models/whisper \
    SHIELD_DB=/home/user/data/shield.db PYTHONUNBUFFERED=1
# Чей X-Forwarded-For считать настоящим адресом клиента (жалобы на номера, лимиты по IP).
# Внутренняя сеть балансировщика Hugging Face — 10.0.0.0/8. Для другого хостинга укажите сеть своего прокси.
ENV SHIELD_TRUSTED_PROXIES=127.0.0.0/8,::1/128,10.0.0.0/8
WORKDIR /home/user/app

COPY --chown=user requirements.txt .
RUN pip install --no-cache-dir torch --index-url https://download.pytorch.org/whl/cpu && \
    pip install --no-cache-dir -r requirements.txt

USER user
# PRELOAD_MODELS=1 — скачать модели при сборке (быстрый первый ответ). Для слабого хостинга: --build-arg PRELOAD_MODELS=0
ARG PRELOAD_MODELS=1
ARG WHISPER_MODEL=base
ENV WHISPER_MODEL=${WHISPER_MODEL}
RUN mkdir -p /home/user/data /home/user/models && if [ "$PRELOAD_MODELS" = "1" ]; then python -c "\
from transformers import pipeline; pipeline('audio-classification', model='mo-thecreator/Deepfake-audio-detection'); \
from faster_whisper import WhisperModel; import os; WhisperModel(os.environ['WHISPER_MODEL'], device='cpu', compute_type='int8', download_root=os.environ['WHISPER_DIR'])"; fi

COPY --chown=user app ./app
COPY --chown=user samples ./samples

ENV PORT=7860
EXPOSE 7860
CMD ["sh", "-c", "uvicorn app.main:app --host 0.0.0.0 --port ${PORT}"]
