"""First-run setup: pip-install pinned torch (cu126, then cu118, then CPU) and requirements.

Run as ``python -m jpft.setup_torch``. Output is plain text streamed to the GUI log.
"""
from __future__ import annotations

import shutil
import subprocess
import sys
from pathlib import Path

from .envcheck import PINNED_TORCH, TORCH_INDEX

REQUIREMENTS = Path(__file__).resolve().parent.parent / "requirements.txt"


def _pip(*args: str) -> int:
    cmd = [sys.executable, "-m", "pip", *args]
    print("実行: " + " ".join(cmd), flush=True)
    return subprocess.call(cmd)


def _cuda_works() -> bool:
    code = "import torch,sys;sys.exit(0 if torch.cuda.is_available() and "\
           "('sm_%d%d' % torch.cuda.get_device_capability(0)) in torch.cuda.get_arch_list() else 1)"
    return subprocess.call([sys.executable, "-c", code]) == 0


def main() -> int:
    print("依存パッケージをインストールします...", flush=True)
    if REQUIREMENTS.is_file() and _pip("install", "-r", str(REQUIREMENTS)) != 0:
        print("エラー: requirements のインストールに失敗しました。", flush=True)
        return 1
    has_nvidia = shutil.which("nvidia-smi") is not None
    plan = ["cu126", "cu118"] if has_nvidia else ["cpu"]
    for tag in plan:
        idx = TORCH_INDEX.get(tag, "https://download.pytorch.org/whl/cpu")
        print(f"PyTorch {PINNED_TORCH} ({tag}) をインストール中。数GBのダウンロードです...", flush=True)
        rc = _pip("install", "--upgrade", "--force-reinstall", f"torch=={PINNED_TORCH}", "--index-url", idx)
        if rc == 0 and (tag == "cpu" or _cuda_works()):
            print(f"完了: PyTorch ({tag}) を利用できます。", flush=True)
            return 0
        print(f"{tag} では利用可能なCUDAを確認できませんでした。次の候補を試します。", flush=True)
    print("警告: CUDA対応PyTorchを確認できませんでした。NVIDIAドライバを更新してください。CPUでは動作します。", flush=True)
    return 0


if __name__ == "__main__":
    sys.exit(main())
