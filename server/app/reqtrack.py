"""2.5.2: id запроса и время обработки для тяжёлых проверок (голосовое, фото/видео, чек).

В лог пишется строка «start» и «finish» с request_id и длительностью; в ответ добавляются
request_id и processing_ms (новые поля, старые не меняются). Работает и на HF Space (без middleware).
"""
from __future__ import annotations

import logging
import time
import uuid
from contextlib import contextmanager

log = logging.getLogger("shield.req")


def new_id() -> str:
    return uuid.uuid4().hex[:12]


@contextmanager
def track(path: str, **info):
    """with track('/check-receipt', size=123) as t: ...; t.stamp(result)"""
    t = _T(path)
    extra = " ".join(f"{k}={v}" for k, v in info.items() if v is not None)
    log.info("start %s rid=%s %s", path, t.rid, extra)
    try:
        yield t
    except Exception as e:
        status = getattr(e, "status_code", None) or type(e).__name__
        log.info("finish %s rid=%s status=%s ms=%d", path, t.rid, status, t.ms())
        raise
    else:
        log.info("finish %s rid=%s status=ok level=%s ms=%d", path, t.rid, t.level, t.ms())


class _T:
    def __init__(self, path: str):
        self.path = path
        self.rid = new_id()
        self.t0 = time.monotonic()
        self.level = None

    def ms(self) -> int:
        return int((time.monotonic() - self.t0) * 1000)

    def stamp(self, result):
        if isinstance(result, dict):
            result["request_id"] = self.rid
            result["processing_ms"] = self.ms()
            self.level = result.get("level")
        return result
