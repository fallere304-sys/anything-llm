"""Environment checks: GPU / VRAM / torch CUDA arch support / model suitability."""
from __future__ import annotations

import platform
import sys
from dataclasses import asdict, dataclass, field

SUPPORTED_ARCHS = {"llama", "qwen2", "qwen3"}
"""GGUF ``general.architecture`` values accepted (llama-class incl. Mistral, Qwen2/3 dense)."""

TORCH_INDEX = {
    "cu126": "https://download.pytorch.org/whl/cu126",
    "cu118": "https://download.pytorch.org/whl/cu118",
}
PINNED_TORCH = "2.7.1"


@dataclass
class EnvReport:
    python: str = ""
    platform: str = ""
    torch_version: str = ""
    torch_ok: bool = False
    cuda_available: bool = False
    gpu_name: str = ""
    vram_gb: float = 0.0
    capability: str = ""  # e.g. "sm_61"
    arch_list: list[str] = field(default_factory=list)
    arch_supported: bool = False
    device: str = "cpu"  # device training will use
    warnings: list[str] = field(default_factory=list)

    def to_dict(self) -> dict:
        return asdict(self)


def torch_install_guidance(gpu_sm: str = "sm_61") -> str:
    """Japanese instructions for installing a torch build that supports Pascal."""
    return (
        f"このGPU({gpu_sm})に対応したPyTorchが必要です。次のいずれかで再インストールしてください:\n"
        f"  pip install torch=={PINNED_TORCH} --index-url {TORCH_INDEX['cu126']}\n"
        f"  (失敗する場合) pip install torch=={PINNED_TORCH} --index-url {TORCH_INDEX['cu118']}\n"
        "アプリの「初期セットアップ」ボタンでも自動で実行できます。"
    )


def check_environment() -> EnvReport:
    """Inspect the Python/torch/GPU setup. Never raises; problems become warnings."""
    rep = EnvReport(python=sys.version.split()[0], platform=platform.platform())
    try:
        import torch
    except Exception as e:  # torch missing or broken
        rep.warnings.append(f"PyTorchを読み込めません({type(e).__name__})。「初期セットアップ」を実行してください。")
        return rep
    rep.torch_ok = True
    rep.torch_version = torch.__version__
    try:
        rep.arch_list = list(torch.cuda.get_arch_list())
    except Exception:
        rep.arch_list = []
    if not torch.cuda.is_available():
        rep.warnings.append(
            "CUDA GPUが利用できません。CPUで学習します(非常に遅くなります)。"
            "NVIDIAドライバとCUDA対応PyTorchを確認してください。"
        )
        if "+cpu" in torch.__version__ or not rep.arch_list:
            rep.warnings.append(torch_install_guidance())
        return rep
    props = torch.cuda.get_device_properties(0)
    rep.cuda_available = True
    rep.gpu_name = props.name
    rep.vram_gb = round(props.total_memory / 1024**3, 2)
    rep.capability = f"sm_{props.major}{props.minor}"
    rep.arch_supported = rep.capability in rep.arch_list
    if not rep.arch_supported:
        rep.warnings.append(
            f"インストール済みのPyTorch({rep.torch_version})は {rep.capability} 非対応です"
            f"(対応: {', '.join(rep.arch_list) or 'なし'})。\n" + torch_install_guidance(rep.capability)
        )
        return rep
    rep.device = "cuda"
    if rep.vram_gb < 5.5:
        rep.warnings.append(f"VRAMが少なめです({rep.vram_gb}GB)。小さいモデル(〜1.5B)を推奨します。")
    return rep


def estimate_params_from_config(cfg) -> int:
    """Rough dense-transformer parameter count from an HF config."""
    h = cfg.hidden_size
    layers = cfg.num_hidden_layers
    inter = getattr(cfg, "intermediate_size", 4 * h)
    heads = cfg.num_attention_heads
    kv = getattr(cfg, "num_key_value_heads", heads) or heads
    head_dim = getattr(cfg, "head_dim", None) or h // heads
    attn = h * heads * head_dim * 2 + h * kv * head_dim * 2
    mlp = 3 * h * inter
    emb = cfg.vocab_size * h * (1 if getattr(cfg, "tie_word_embeddings", False) else 2)
    return emb + layers * (attn + mlp)


def check_model_suitability(arch: str, n_params: int, vram_gb: float, has_cuda: bool) -> tuple[bool, list[str]]:
    """Return (ok, messages). ``ok`` False means the model must be rejected."""
    msgs: list[str] = []
    if arch not in SUPPORTED_ARCHS:
        return False, [
            f"このモデルのアーキテクチャ「{arch}」は未対応です。"
            f"対応: {', '.join(sorted(SUPPORTED_ARCHS))} (Llama系 / Qwen2・Qwen3系)。"
        ]
    b = n_params / 1e9
    if has_cuda:
        # fp16 weights (2 bytes/param) + LoRA/optimizer + activations (checkpointed)
        need = b * 2 + 1.2
        if need > max(vram_gb, 0.1) * 0.95:
            msgs.append(
                f"モデルが大きすぎます(約{b:.1f}Bパラメータ、必要VRAM目安 約{need:.1f}GB / 搭載 {vram_gb}GB)。"
                "メモリ不足で失敗する可能性が高いです。1.5B以下のモデルを推奨します。"
            )
    elif b > 1.5:
        msgs.append(f"約{b:.1f}BモデルをCPUで学習するには大量のRAMと時間が必要です(16GB RAMでは1.5B超は非推奨)。")
    return True, msgs
