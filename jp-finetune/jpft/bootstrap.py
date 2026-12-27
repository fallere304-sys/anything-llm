"""First-run runtime setup: private Python + pinned CUDA torch + requirements (stdlib only).

Windows: copies the bundled embeddable Python (pip pre-installed at build time by
ci/prepare_runtime.ps1, ``import site`` already enabled) to the runtime dir on C:, then
``pip install`` torch (cu126 -> cu118, each verified for the GPU's sm; CPU wheel without NVIDIA GPU).
Elsewhere (development): creates a venv.
"""
from __future__ import annotations

import json
import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Callable

from . import paths
from .envcheck import TORCH_INDEX, torch_pin

Log = Callable[[str], None]

CREATE_NO_WINDOW = 0x08000000


def popen_flags() -> int:
    """creationflags for every child process: no console window flashing from the windowed exe."""
    return CREATE_NO_WINDOW if os.name == "nt" else 0


def _run(cmd: list[str], log: Log) -> int:
    log("> " + " ".join(cmd))
    p = subprocess.Popen(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True,
                         encoding="utf-8", errors="replace", creationflags=popen_flags())
    assert p.stdout
    for line in p.stdout:
        if line.strip():
            log(line.rstrip())
    return p.wait()


def _site_packages(py: Path) -> Path:
    if os.name == "nt":
        return py.parent / "Lib" / "site-packages"
    out = subprocess.run([str(py), "-c", "import site;print(site.getsitepackages()[0])"],
                         capture_output=True, text=True, creationflags=popen_flags()).stdout.strip()
    return Path(out)


def write_source_pth(py: Path) -> bool:
    """Point the runtime Python at the *current* app source dir (rewritten on every launch so a
    moved/reinstalled app keeps working). Returns True if the file changed."""
    site = _site_packages(py)
    site.mkdir(parents=True, exist_ok=True)
    target = site / "jpft_app.pth"
    text = str(paths.source_dir()) + "\n"
    if target.is_file() and target.read_text(encoding="utf-8") == text:
        return False
    target.write_text(text, encoding="utf-8")
    return True


def refresh_source_pth() -> None:
    """Call at every launch / before starting a worker; no-op if there is no first-run runtime."""
    py = paths.runtime_python()
    if py.is_file():
        try:
            write_source_pth(py)
        except OSError:
            pass


_CUDA_PROBE = ("import json,torch;a=bool(torch.cuda.is_available());"
               "sm=('sm_%d%d' % torch.cuda.get_device_capability(0)) if a else '';"
               "print(json.dumps({'cuda':a,'sm':sm,'arch':list(torch.cuda.get_arch_list()),'ver':torch.__version__}))")


def probe_torch(py: Path) -> dict | None:
    """Run a tiny script in the runtime Python; None if torch cannot be imported."""
    r = subprocess.run([str(py), "-c", _CUDA_PROBE], capture_output=True, text=True,
                       encoding="utf-8", errors="replace", creationflags=popen_flags())
    if r.returncode != 0:
        return None
    for line in reversed(r.stdout.strip().splitlines()):
        if line.startswith("{"):
            return json.loads(line)
    return None


def cuda_works(py: Path) -> bool:
    """True if torch sees the GPU AND the wheel contains native code (SASS) for its sm (e.g. sm_61)."""
    info = probe_torch(py)
    return bool(info and info["cuda"] and info["sm"] in info["arch"])


def has_nvidia() -> bool:
    return shutil.which("nvidia-smi") is not None


def runtime_ready() -> bool:
    """All packages import, and (when an NVIDIA GPU exists) torch actually supports it."""
    py = paths.runtime_python()
    if not py.is_file():
        return False
    ok = subprocess.run([str(py), "-c", "import torch, transformers, peft, gguf"],
                        capture_output=True, creationflags=popen_flags()).returncode == 0
    return ok and (not has_nvidia() or cuda_works(py))


def install_torch(py: Path, log: Log) -> bool:
    """Install torch: cu126 then cu118 (each verified with cuda_works), CPU wheel if no NVIDIA GPU."""
    base = [str(py), "-m", "pip", "install", "--no-cache-dir", "--no-warn-script-location",
            "--disable-pip-version-check"]
    plan = ["cu126", "cu118"] if has_nvidia() else ["cpu"]
    if plan == ["cpu"]:
        log("NVIDIA GPU (nvidia-smi) が見つかりません。CPU版のPyTorchを導入します(学習は非常に遅くなります)。")
    installed = False
    for i, key in enumerate(plan):
        log(f"PyTorch ({key}) をインストール中... (数GBのダウンロードがあります)")
        cmd = base + (["--force-reinstall"] if i else ["--upgrade"]) + [
            torch_pin(key), "--index-url", TORCH_INDEX[key], "--extra-index-url", "https://pypi.org/simple"]
        if _run(cmd, log) != 0:
            log(f"{key} のインストールに失敗しました。")
            continue
        installed = True
        if key == "cpu" or cuda_works(py):
            return True
        log(f"{key} のPyTorchはこのGPUのアーキテクチャに対応していない、またはCUDAを利用できません。次の候補を試します。")
    if installed:
        log("警告: CUDA対応のPyTorchを確認できませんでした。NVIDIAドライバを更新してください。(環境チェックで詳細を確認できます)")
    return installed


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
            shutil.copytree(embed, py.parent, dirs_exist_ok=True)  # pip + site already prepared at build time
        else:
            if _run([sys.executable, "-m", "venv", str(py.parent.parent)], log) != 0:
                return False
    write_source_pth(py)
    if runtime_ready():
        log("実行環境は既にセットアップ済みです。")
        return True
    if not install_torch(py, log):
        log("エラー: PyTorchをインストールできませんでした。ネットワークを確認してください。")
        return False
    base = [str(py), "-m", "pip", "install", "--no-cache-dir", "--no-warn-script-location",
            "--disable-pip-version-check"]
    if _run(base + ["-r", str(req)], log) != 0:
        log("エラー: 依存パッケージのインストールに失敗しました。")
        return False
    log("セットアップが完了しました。")
    return subprocess.run([str(py), "-c", "import torch, transformers, peft, gguf"],
                          capture_output=True, creationflags=popen_flags()).returncode == 0
