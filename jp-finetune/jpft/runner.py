"""Launches the worker as a child process and relays its JSON events (stdlib only)."""
from __future__ import annotations

import json
import os
import queue
import subprocess
import threading
from pathlib import Path
from typing import Any

from . import bootstrap, paths
from .events import parse_event


def worker_env() -> dict[str, str]:
    env = dict(os.environ)
    env.update(PYTHONIOENCODING="utf-8", PYTHONUTF8="1", JPFT_VENDOR=str(paths.vendor_dir()))
    env["PYTHONPATH"] = str(paths.source_dir()) + os.pathsep + env.get("PYTHONPATH", "")
    return env


def _popen(args: list[str]) -> subprocess.Popen:
    py = paths.worker_python()
    if py is None:
        raise RuntimeError("実行環境(PyTorch)が未セットアップです。")
    bootstrap.refresh_source_pth()  # embeddable Python ignores PYTHONPATH; keep the .pth current
    flags = bootstrap.popen_flags()
    return subprocess.Popen([str(py), "-m", "jpft.worker", *args], stdout=subprocess.PIPE,
                            stderr=subprocess.STDOUT, text=True, encoding="utf-8", errors="replace",
                            env=worker_env(), creationflags=flags)


def run_json(args: list[str], timeout: float = 120) -> dict[str, Any]:
    """Run a short worker command (envcheck / inspect) and parse the last JSON line."""
    p = _popen(args)
    out, _ = p.communicate(timeout=timeout)
    for line in reversed(out.strip().splitlines()):
        if line.startswith("{"):
            return json.loads(line)
    raise RuntimeError("ワーカーの応答を解釈できませんでした:\n" + out[-1500:])


class TrainingJob:
    """A running ``worker run`` process; events arrive on ``self.events`` (a Queue)."""

    def __init__(self, settings_path: Path, cancel_file: Path) -> None:
        self.events: queue.Queue[dict[str, Any]] = queue.Queue()
        self.cancel_file = cancel_file
        self.proc = _popen(["run", str(settings_path)])
        threading.Thread(target=self._pump, daemon=True).start()

    def _pump(self) -> None:
        assert self.proc.stdout
        for line in self.proc.stdout:
            line = line.rstrip("\n")
            ev = parse_event(line)
            self.events.put(ev if ev else {"type": "log", "msg": line})
        self.events.put({"type": "exit", "code": self.proc.wait()})

    def cancel(self) -> None:
        """Ask nicely via the cancel file (a checkpoint is saved)."""
        self.cancel_file.parent.mkdir(parents=True, exist_ok=True)
        self.cancel_file.write_text("1")

    def kill(self) -> None:
        if self.proc.poll() is None:
            if os.name == "nt":  # also stop child processes (llama.cpp converters etc.)
                subprocess.run(["taskkill", "/F", "/T", "/PID", str(self.proc.pid)],
                               capture_output=True, creationflags=bootstrap.popen_flags())
            else:
                self.proc.terminate()
