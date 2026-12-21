"""Reporter protocol: log / progress / cancel plumbing between pipeline and UI (stdlib only)."""
from __future__ import annotations

import json
import sys
import threading
import time
from pathlib import Path
from typing import Any, Callable

EVT_PREFIX = "@@EVT "


class Cancelled(Exception):
    """Raised inside the pipeline when the user cancels."""


class Reporter:
    """Base reporter: collects nothing, never cancels. Subclass or pass callbacks."""

    def __init__(self, on_log: Callable[[str], None] | None = None,
                 on_progress: Callable[[dict[str, Any]], None] | None = None,
                 cancel_flag: threading.Event | Path | None = None) -> None:
        self._on_log = on_log
        self._on_progress = on_progress
        self._cancel = cancel_flag

    def log(self, msg: str) -> None:
        if self._on_log:
            self._on_log(msg)

    def progress(self, stage: str, step: int, total: int, **extra: Any) -> None:
        if self._on_progress:
            self._on_progress({"stage": stage, "step": step, "total": total, **extra})

    def cancelled(self) -> bool:
        c = self._cancel
        if isinstance(c, threading.Event):
            return c.is_set()
        if isinstance(c, Path):
            return c.exists()
        return False

    def check_cancel(self) -> None:
        if self.cancelled():
            raise Cancelled()


class StdoutReporter(Reporter):
    """Worker-process reporter: emits JSON lines on stdout for the GUI to parse."""

    def __init__(self, cancel_file: Path) -> None:
        super().__init__(cancel_flag=cancel_file)

    def _emit(self, obj: dict[str, Any]) -> None:
        sys.stdout.write(EVT_PREFIX + json.dumps(obj, ensure_ascii=False) + "\n")
        sys.stdout.flush()

    def log(self, msg: str) -> None:
        self._emit({"type": "log", "msg": msg, "t": time.strftime("%H:%M:%S")})

    def progress(self, stage: str, step: int, total: int, **extra: Any) -> None:
        self._emit({"type": "progress", "stage": stage, "step": step, "total": total, **extra})

    def result(self, obj: dict[str, Any]) -> None:
        self._emit({"type": "result", **obj})


def parse_event(line: str) -> dict[str, Any] | None:
    """Parse a worker stdout line; return None if it is plain output."""
    if line.startswith(EVT_PREFIX):
        try:
            return json.loads(line[len(EVT_PREFIX):])
        except json.JSONDecodeError:
            return None
    return None
