"""Environment check: GPU, VRAM, torch arch support, model fit. Works without torch installed."""
from __future__ import annotations

import json
import os
import shutil
import subprocess
from dataclasses import asdict, dataclass, field

from .config import SUPPORTED_ARCHS

TORCH_INDEX = {"cu126": "https://download.pytorch.org/whl/cu126",
               "cu118": "https://download.pytorch.org/whl/cu118",
               "cpu": "https://download.pytorch.org/whl/cpu"}
TORCH_VERSION = "2.6.0"


def torch_pin(index_key: str) -> str:
    """Pip requirement for the CUDA wheel, e.g. torch==2.6.0+cu126."""
    return f"torch=={TORCH_VERSION}+{index_key}"


@dataclass
class Issue:
    level: str  # "error" | "warn" | "info"
    message: str


@dataclass
class EnvReport:
    torch_version: str = ""
    cuda_available: bool = False
    gpu_name: str = ""
    vram_gb: float = 0.0
    gpu_sm: str = ""  # e.g. "sm_61"
    arch_list: list[str] = field(default_factory=list)
    issues: list[Issue] = field(default_factory=list)

    @property
    def ok(self) -> bool:
        return not any(i.level == "error" for i in self.issues)

    def to_dict(self) -> dict:
        return asdict(self)


def reinstall_guidance(index_key: str = "cu126") -> str:
    """Japanese instructions to reinstall torch with a wheel that includes sm_61."""
    return (f"次のコマンドでPyTorchを入れ直してください(アプリ付属のPythonで実行):\n"
            f"  python -m pip install --force-reinstall {torch_pin(index_key)} "
            f"--index-url {TORCH_INDEX[index_key]} --extra-index-url https://pypi.org/simple\n"
            f"cu126で動かない場合は {torch_pin('cu118')} と {TORCH_INDEX['cu118']} (cu118) を試してください。")


def _nvidia_smi() -> tuple[str, float]:
    exe = shutil.which("nvidia-smi")
    if not exe:
        return "", 0.0
    try:
        out = subprocess.run([exe, "--query-gpu=name,memory.total", "--format=csv,noheader,nounits"],
                             capture_output=True, text=True, timeout=15,
                             creationflags=0x08000000 if os.name == "nt" else 0).stdout.strip().splitlines()
        name, mem = [x.strip() for x in out[0].split(",")]
        return name, float(mem) / 1024
    except Exception:
        return "", 0.0


def _arch_supported(sm: str, arch_list: list[str]) -> bool:
    """True if the torch build has SASS for ``sm`` (PTX is ignored: Pascal needs native code)."""
    return sm in arch_list


def check_environment() -> EnvReport:
    """Inspect torch/CUDA/GPU and produce human-readable (Japanese) issues."""
    r = EnvReport()
    try:
        import torch
    except ImportError:
        r.issues.append(Issue("error", "PyTorchがインストールされていません。初回セットアップを実行してください。"))
        name, vram = _nvidia_smi()
        r.gpu_name, r.vram_gb = name, round(vram, 1)
        return r
    r.torch_version = torch.__version__
    r.cuda_available = bool(torch.cuda.is_available())
    if not r.cuda_available:
        name, vram = _nvidia_smi()
        r.gpu_name, r.vram_gb = name, round(vram, 1)
        if name:
            r.issues.append(Issue("warn", f"GPU({name})は検出されましたが、このPyTorchはCUDAを使えません(CPU版の可能性)。\n"
                                  + reinstall_guidance()))
        else:
            r.issues.append(Issue("warn", "CUDA対応GPUが見つかりません。CPUで学習します(非常に遅くなります)。"))
        return r
    props = torch.cuda.get_device_properties(0)
    r.gpu_name = props.name
    r.vram_gb = round(props.total_memory / 1024 ** 3, 1)
    r.gpu_sm = f"sm_{props.major}{props.minor}"
    r.arch_list = list(torch.cuda.get_arch_list())
    if not _arch_supported(r.gpu_sm, r.arch_list):
        r.issues.append(Issue("error", f"インストール済みのPyTorch({r.torch_version})は{r.gpu_sm}(お使いのGPU)に対応していません。"
                              f"対応アーキテクチャ: {', '.join(r.arch_list)}\n" + reinstall_guidance()))
    if r.vram_gb < 5.5:
        r.issues.append(Issue("warn", f"VRAMが少なめです({r.vram_gb}GB)。小さいモデル(〜1.5Bパラメータ)を推奨します。"))
    major = props.major
    if major < 8:
        r.issues.append(Issue("info", "このGPUはbf16非対応のため、fp16混合精度で学習します。"))
    return r


def check_model_fit(arch: str, n_params: int, vram_gb: float, on_gpu: bool) -> list[Issue]:
    """Validate architecture support and estimate whether the dequantized model fits."""
    issues: list[Issue] = []
    if arch not in SUPPORTED_ARCHS:
        issues.append(Issue("error", f"未対応のモデルアーキテクチャです: '{arch or '不明'}'。"
                            f"対応: {', '.join(SUPPORTED_ARCHS)} (Llama/Qwen2系)。"))
        return issues
    b = n_params / 1e9
    if on_gpu:
        fp16_gb = n_params * 2 / 1024 ** 3
        if fp16_gb > vram_gb * 0.75:
            issues.append(Issue("error", f"モデルが大きすぎます(約{b:.1f}Bパラメータ, fp16展開で約{fp16_gb:.1f}GB)。"
                                f"VRAM {vram_gb}GBでは学習できません。1.5B以下を推奨します。"))
        elif fp16_gb > vram_gb * 0.45:
            issues.append(Issue("warn", f"モデルが大きめです(約{b:.1f}B)。メモリ不足になる場合は最大系列長を下げてください。"))
    elif b > 1.6:
        issues.append(Issue("warn", f"CPU学習では約{b:.1f}Bモデルは非常に遅く、RAM 16GBでは不足する恐れがあります。"))
    issues.append(Issue("info", "GGUFは量子化済みのため、読み込み時にfp16へ展開されます(量子化誤差は残ります)。"))
    return issues


if __name__ == "__main__":  # pragma: no cover
    print(json.dumps(check_environment().to_dict(), ensure_ascii=False, indent=2))
