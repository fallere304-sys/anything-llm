"""First-run runtime setup: private Python + pinned CUDA torch + requirements (stdlib only).

Windows: copies the bundled embeddable Python to the runtime dir, enables site-packages,
installs pip via the bundled get-pip.py, then ``pip install`` torch (cu126, fallback cu118).
Elsewhere (development): creates a venv.
"""
from __future__ import annotations

import os
import re
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Callable

from . import paths
from .envcheck import TORCH_INDEX, torch_pin

Log = Callable[[str], None]


def patch_pth(text: str, extra_paths: list[str]) -> str:
    """Enable ``import site`` and add paths in an embeddable-Python ``._pth`` file."""
    lines = [ln for ln in text.splitlines()]
    out: list[str] = []
    for ln in lines:
        out.append("import site" if re.fullmatch(r"#\s*import site", ln.strip()) else ln)
    if "import site" not in out:
        out.append("import site")
    for p in extra_paths:
        if p not in out:
            out.insert(0, p)
    return "\n".join(out) + "\n"


def _run(cmd: list[str], log: Log) -> int:
    log("> " + " ".join(cmd))
    flags = 0x08000000 if os.name == "nt" else 0  # CREATE_NO_WINDOW
    p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                         encoding="utf-8", errors="replace", creationflags=flags)
    assert p.stdout
    for line in p.stdout:
        if line.strip():
            log(line.rstrip())
    return p.wait()


def write_source_pth(py: Path) -> None:
    """Make ``import jpft`` work in the runtime Python regardless of where the app is installed."""
    site = py.parent / "Lib" / "site-packages"
    if os.name != "nt":
        out = subprocess.run([str(py), "-c", "import site;print(site.getsitepackages()[0])"],
                             capture_output=True, text=True).stdout.strip()
        site = Path(out)
    site.mkdir(parents=True, exist_ok=True)
    (site / "jpft_app.pth").write_text(str(paths.source_dir()) + "\n", encoding="utf-8")


def runtime_ready() -> bool:
    py = paths.runtime_python()
    if not py.is_file():
        return False
    return subprocess.run([str(py), "-c", "import torch, transformers, peft, gguf"],
                          capture_output=True).returncode == 0


def setup_runtime(log: Log, requirements: Path | None = None) -> bool:
    """Create the runtime and install packages. Returns True on success."""
    rt = paths.runtime_dir()
    py = paths.runtime_python()
    req = requirements or (paths.app_root() / "requirements-runtime.txt")
    if not req.is_file():
        req = paths.source_dir() / "requirements-runtime.txt"
    rt.mkdir(parents=True, exist_ok=True)
    log(f"セットアップ先: {rt}")
    if not py.is_file():
        embed = paths.app_root() / "python"
        if os.name == "nt":
            if not (embed / "python.exe").is_file():
                log("エラー: 同梱のPythonが見つかりません。再インストールしてください。")
                return False
            shutil.copytree(embed, py.parent, dirs_exist_ok=True)
            for pth in py.parent.glob("python*._pth"):
                pth.write_text(patch_pth(pth.read_text(encoding="utf-8"), ["Lib\\site-packages"]), encoding="utf-8")
            getpip = py.parent / "get-pip.py"
            if _run([str(py), str(getpip), "--no-warn-script-location"], log) != 0:
                return False
        else:
            if _run([sys.executable, "-m", "venv", str(py.parent.parent)], log) != 0:
                return False
    write_source_pth(py)
    base = [str(py), "-m", "pip", "install", "--no-warn-script-location", "--disable-pip-version-check"]
    ok = False
    for key in ("cu126", "cu118"):
        log(f"PyTorch ({key}) をインストール中... (数GBのダウンロードがあります)")
        if _run(base + [torch_pin(key), "--index-url", TORCH_INDEX[key],
                        "--extra-index-url", "https://pypi.org/simple"], log) == 0:
            ok = True
            break
        log(f"{key} のインストールに失敗しました。")
    if not ok:
        log("エラー: PyTorchをインストールできませんでした。ネットワークを確認してください。")
        return False
    if _run(base + ["-r", str(req)], log) != 0:
        log("エラー: 依存パッケージのインストールに失敗しました。")
        return False
    log("セットアップが完了しました。")
    return runtime_ready()
