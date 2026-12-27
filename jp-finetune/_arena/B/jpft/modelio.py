"""GGUF inspection and loading (via transformers ``gguf_file=``)."""
from __future__ import annotations

import json
import os
from dataclasses import dataclass
from pathlib import Path


class ModelError(RuntimeError):
    """User-facing model problem (message is Japanese)."""


@dataclass
class GgufInfo:
    arch: str
    n_params: int
    file_size_gb: float
    name: str


def _field_str(reader, key: str) -> str:
    f = reader.fields.get(key)
    if f is None:
        return ""
    try:
        return bytes(f.parts[f.data[0]]).decode("utf-8", errors="replace")
    except Exception:
        return ""


def inspect_gguf(path: str | Path) -> GgufInfo:
    """Read GGUF metadata only (no weights are loaded)."""
    from gguf import GGUFReader

    p = Path(path)
    if not p.is_file():
        raise ModelError(f"ファイルが見つかりません: {p}")
    try:
        reader = GGUFReader(str(p))
    except Exception as e:
        raise ModelError(f"GGUFとして読み込めません: {e}") from e
    arch = _field_str(reader, "general.architecture")
    if not arch:
        raise ModelError("GGUFのアーキテクチャ情報が見つかりません。")
    n = sum(int(t.n_elements) for t in reader.tensors)
    return GgufInfo(arch=arch, n_params=n, file_size_gb=p.stat().st_size / 1024**3,
                    name=_field_str(reader, "general.name") or p.stem)


def load_model(path: str | Path, device: str):
    """Load (dequantise) a GGUF model and tokenizer. fp16 on CUDA, fp32 on CPU."""
    import torch
    from transformers import AutoModelForCausalLM, AutoTokenizer

    p = Path(path)
    dtype = torch.float16 if device == "cuda" else torch.float32
    tok = AutoTokenizer.from_pretrained(str(p.parent), gguf_file=p.name)
    model = AutoModelForCausalLM.from_pretrained(str(p.parent), gguf_file=p.name, torch_dtype=dtype)
    model.config.use_cache = False
    return model.to(device), tok


def write_base_config(model, tokenizer, out_dir: str | Path) -> Path:
    """Write an HF-style dir (config.json + tokenizer) so llama.cpp scripts work offline."""
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    cfg = model.config
    cfg._name_or_path = str(out)
    if not getattr(cfg, "architectures", None):  # llama.cpp scripts dispatch on this
        cfg.architectures = [type(model).__name__]
    cfg.save_pretrained(out)
    # GGUF-loaded configs carry quantization_config; llama.cpp would try to dequantise it
    cj = out / "config.json"
    data = json.loads(cj.read_text(encoding="utf-8"))
    if data.pop("quantization_config", None) is not None:
        cj.write_text(json.dumps(data, indent=2, ensure_ascii=False), encoding="utf-8")
    tokenizer.save_pretrained(out)
    return out


def configure_work_env(work_dir: str | Path) -> Path:
    """Point temp/cache dirs at the work folder (usually on the C: SSD)."""
    w = Path(work_dir)
    for sub in ("tmp", "hf_cache", "checkpoint", "export"):
        (w / sub).mkdir(parents=True, exist_ok=True)
    os.environ["TMPDIR"] = os.environ["TEMP"] = os.environ["TMP"] = str(w / "tmp")
    os.environ["HF_HOME"] = str(w / "hf_cache")
    return w
