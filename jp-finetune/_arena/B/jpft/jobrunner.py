"""GUI-side helper: run worker subprocesses and stream their events to a queue."""
from __future__ import annotations

import json
import queue
import subprocess
import sys
import threading
from pathlib import Path

from . import runtime
from .config import JobConfig
from .worker import PREFIX, cancel_flag_path

CREATE_NO_WINDOW = 0x08000000


class WorkerProcess:
    """Runs ``python -m <module> args`` and pushes parsed events into ``events``."""

    def __init__(self, module: str, args: list[str], work_dir: str | None = None) -> None:
        self.events: "queue.Queue[dict]" = queue.Queue()
        self.work_dir = work_dir
        self._cmd = [runtime.python_exe(), "-m", module, *args]
        self._proc: subprocess.Popen | None = None
        self._thread: threading.Thread | None = None

    @classmethod
    def for_job(cls, cfg: JobConfig, job_file: str | Path) -> "WorkerProcess":
        Path(cfg.work_dir).mkdir(parents=True, exist_ok=True)
        Path(job_file).write_text(cfg.to_json(), encoding="utf-8")
        return cls("jpft.worker", ["run", str(job_file)], cfg.work_dir)

    def start(self) -> None:
        kw = {"creationflags": CREATE_NO_WINDOW} if sys.platform == "win32" else {}
        self._proc = subprocess.Popen(
            self._cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
            encoding="utf-8", errors="replace", env=runtime.worker_env(self.work_dir), **kw,
        )
        self._thread = threading.Thread(target=self._pump, daemon=True)
        self._thread.start()

    def _pump(self) -> None:
        assert self._proc and self._proc.stdout
        for line in self._proc.stdout:
            line = line.rstrip("\n")
            if line.startswith(PREFIX):
                try:
                    self.events.put(json.loads(line[len(PREFIX):]))
                    continue
                except json.JSONDecodeError:
                    pass
            if line.strip():
                self.events.put({"type": "log", "msg": line})
        code = self._proc.wait()
        self.events.put({"type": "exit", "code": code})

    def cancel(self) -> None:
        """Request graceful cancel (flag file); hard-kill if it does not stop in 60 s."""
        if self.work_dir:
            cancel_flag_path(self.work_dir).write_text("1")
        if self._proc:
            threading.Timer(60.0, self.kill).start()

    def kill(self) -> None:
        if self._proc and self._proc.poll() is None:
            self._proc.kill()

    def running(self) -> bool:
        return self._proc is not None and self._proc.poll() is None

    def wait(self, timeout: float | None = None) -> int | None:
        if self._thread:
            self._thread.join(timeout)
        return self._proc.returncode if self._proc else None
