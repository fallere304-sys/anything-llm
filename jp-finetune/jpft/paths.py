"""Locations of the app, bundled llama.cpp, worker Python and runtime dirs (stdlib only)."""
from __future__ import annotations

import os
import sys
from pathlib import Path

EXE = ".exe" if os.name == "nt" else ""


def frozen() -> bool:
    return bool(getattr(sys, "frozen", False))


def app_root() -> Path:
    """Folder containing the installed app (exe dir when frozen, repo root otherwise)."""
    return Path(sys.executable).parent if frozen() else Path(__file__).resolve().parent.parent


def source_dir() -> Path:
    """Directory that contains the ``jpft`` package (put on PYTHONPATH for the worker)."""
    if frozen():
        return Path(getattr(sys, "_MEIPASS", app_root())) / "app_src"
    return Path(__file__).resolve().parent.parent


def vendor_dir() -> Path:
    env = os.environ.get("JPFT_VENDOR")
    return Path(env) if env else app_root() / "vendor" / "llama.cpp"


def find_quantize(vendor: Path | None = None) -> Path | None:
    v = vendor or vendor_dir()
    for rel in (f"bin/llama-quantize{EXE}", f"llama-quantize{EXE}", f"b/bin/llama-quantize{EXE}",
                f"build/bin/llama-quantize{EXE}"):
        if (v / rel).is_file():
            return v / rel
    return None


def runtime_dir() -> Path:
    """Where the first-run Python + torch live (user profile on C:, never the install dir)."""
    base = os.environ.get("LOCALAPPDATA") or str(Path.home() / ".local" / "share")
    return Path(os.environ.get("JPFT_RUNTIME", Path(base) / "JPFinetune" / "runtime"))


def runtime_python() -> Path:
    r = runtime_dir() / "python"
    return r / "python.exe" if os.name == "nt" else r / "bin" / "python"


def worker_python() -> Path | None:
    """Interpreter that has torch: $JPFT_PYTHON, the first-run runtime, or (dev) this interpreter."""
    env = os.environ.get("JPFT_PYTHON")
    if env:
        return Path(env)
    if runtime_python().is_file():
        return runtime_python()
    return None if frozen() else Path(sys.executable)
