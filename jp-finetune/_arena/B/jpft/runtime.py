"""Locate the app directory, bundled Python runtime and llama.cpp vendor dir."""
from __future__ import annotations

import os
import sys
from pathlib import Path


def is_frozen() -> bool:
    return bool(getattr(sys, "frozen", False))


def install_dir() -> Path:
    """Directory holding JP-Finetune.exe (frozen) or the repo root (dev)."""
    if is_frozen():
        return Path(sys.executable).resolve().parent
    return Path(__file__).resolve().parent.parent


def app_source_dir() -> Path:
    """Directory that contains the ``jpft`` package as plain source."""
    if is_frozen():
        return install_dir() / "app"
    return install_dir()


def python_exe() -> str:
    """Python used for worker subprocesses (embedded runtime when installed)."""
    if is_frozen():
        exe = install_dir() / "runtime" / "python.exe"
        if exe.is_file():
            return str(exe)
    return sys.executable


def vendor_llama_dir() -> Path:
    """Bundled llama.cpp directory (override with JPFT_LLAMACPP)."""
    env = os.environ.get("JPFT_LLAMACPP")
    if env:
        return Path(env)
    return install_dir() / "vendor" / "llama.cpp"


def worker_env(work_dir: str | None = None) -> dict[str, str]:
    """Environment for worker subprocesses: importable jpft, UTF-8, temp on work dir."""
    env = dict(os.environ)
    src = str(app_source_dir())
    env["PYTHONPATH"] = src + os.pathsep + env.get("PYTHONPATH", "")
    env["PYTHONIOENCODING"] = "utf-8"
    env["PYTHONUTF8"] = "1"
    env["PYTHONUNBUFFERED"] = "1"
    env["JPFT_LLAMACPP"] = str(vendor_llama_dir())  # worker runs outside the frozen exe
    if work_dir:
        tmp = Path(work_dir) / "tmp"
        tmp.mkdir(parents=True, exist_ok=True)
        env["TMPDIR"] = env["TEMP"] = env["TMP"] = str(tmp)
        env["HF_HOME"] = str(Path(work_dir) / "hf_cache")
    return env
