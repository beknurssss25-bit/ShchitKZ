import os, sys, tempfile
os.environ.setdefault("DISABLE_MODELS", "1")
# локальный кэш моделей (детекторы фото/видео 2.4.6 и голосовые модели)
os.environ.setdefault("HF_HOME", "/workspace/shield_models/hf")
os.environ["SHIELD_DB"] = os.path.join(tempfile.mkdtemp(), "test.db")
os.environ["SPAM_THRESHOLD"] = "3"
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
