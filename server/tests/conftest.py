import os, sys, tempfile
os.environ.setdefault("DISABLE_MODELS", "1")
# локальный кэш моделей (детекторы фото/видео 2.4.6 и голосовые модели)
os.environ.setdefault("HF_HOME", "/workspace/shield_models/hf")
os.environ["SHIELD_DB"] = os.path.join(tempfile.mkdtemp(), "test.db")
os.environ["SPAM_THRESHOLD"] = "3"
sys.path.insert(0, os.path.dirname(os.path.dirname(os.path.abspath(__file__))))

import pytest


@pytest.fixture(autouse=True)
def _no_live_getcontact_web(monkeypatch, tmp_path):
    """2.5.9: тесты не ходят на getcontact.com; состояние лимитов и кэша чистое для каждого теста."""
    from app import getcontact_web as gw

    def _boom(url, headers, timeout):
        raise AssertionError("live HTTP to getcontact.com in tests")

    monkeypatch.setenv("GETCONTACT_WEB_CACHE", str(tmp_path / "gcw_cache.json"))
    monkeypatch.setattr(gw, "_fetch", _boom)
    gw.reset_state()
    yield
    gw.reset_state()
