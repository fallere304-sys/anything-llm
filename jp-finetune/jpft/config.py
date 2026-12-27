"""Settings dataclass shared by GUI, worker and pipeline (stdlib only)."""
from __future__ import annotations

import json
import os
from dataclasses import asdict, dataclass, field, fields
from pathlib import Path
from typing import Any

ATTN_MODULES = ["q_proj", "k_proj", "v_proj", "o_proj"]
ALL_MODULES = ATTN_MODULES + ["gate_proj", "up_proj", "down_proj"]
QUANT_TYPES = ["Q4_K_M", "Q5_K_M", "Q6_K", "Q8_0", "F16"]
SUPPORTED_ARCHS = ("llama", "qwen2", "qwen3")


def default_work_dir() -> str:
    """Default work folder on the C: drive (Windows) or ~/JPFinetuneWork elsewhere."""
    if os.name == "nt":
        return r"C:\JPFinetuneWork"
    return str(Path.home() / "JPFinetuneWork")


@dataclass
class Settings:
    """All user-adjustable options. Defaults are deliberately conservative."""

    gguf_path: str = ""
    data_paths: list[str] = field(default_factory=list)  # files and/or folders
    work_dir: str = field(default_factory=default_work_dir)
    output_dir: str = ""  # empty -> <work_dir>/output
    run_name: str = "jp-lora"

    # data
    max_seq_len: int = 512
    overlap_tokens: int = 64
    val_ratio: float = 0.05
    max_chunks: int = 0  # 0 = unlimited (cap to bound training time)
    instruct_jsonl: str = ""
    instruct_ratio: float = 0.2  # instruction samples per text chunk

    # LoRA / training
    lora_r: int = 8
    lora_alpha: int = 16
    lora_dropout: float = 0.05
    target_set: str = "attn"  # "attn" or "all"
    learning_rate: float = 1.5e-4
    epochs: float = 1.0
    max_steps: int = 0  # >0 overrides epochs (optimizer steps)
    grad_accum: int = 16
    warmup_ratio: float = 0.03
    save_every: int = 50
    eval_max_samples: int = 64
    seed: int = 42
    device: str = "auto"  # auto / cuda / cpu

    # export
    adapter_outtype: str = "f16"
    export_merged: bool = False
    quant_type: str = "Q4_K_M"

    def resolved_output_dir(self) -> Path:
        return Path(self.output_dir) if self.output_dir else Path(self.work_dir) / "output"

    def run_dir(self) -> Path:
        return Path(self.work_dir) / "runs" / self.run_name

    def target_modules(self) -> list[str]:
        return list(ALL_MODULES if self.target_set == "all" else ATTN_MODULES)

    def validate(self) -> list[str]:
        """Return a list of Japanese error messages (empty if OK)."""
        errs: list[str] = []
        if not self.gguf_path or not Path(self.gguf_path).is_file():
            errs.append("GGUFモデルファイルが見つかりません。")
        if not self.data_paths:
            errs.append("学習用の小説ファイル/フォルダが指定されていません。")
        if not 32 <= self.max_seq_len <= 4096:
            errs.append("最大系列長は32〜4096の範囲にしてください。")
        if self.overlap_tokens >= self.max_seq_len:
            errs.append("オーバーラップは最大系列長より小さくしてください。")
        if self.lora_r < 1 or self.grad_accum < 1:
            errs.append("LoRAランクと勾配蓄積は1以上にしてください。")
        if not 0 <= self.val_ratio < 0.5:
            errs.append("検証データ割合は0〜0.5未満にしてください。")
        if self.export_merged and self.quant_type not in QUANT_TYPES:
            errs.append("量子化タイプが不正です。")
        if not self.run_name or any(c in self.run_name for c in '\\/:*?"<>|'):
            errs.append("実行名に使えない文字が含まれています。")
        return errs

    def fingerprint(self) -> dict[str, Any]:
        """Fields that must match for a checkpoint to be resumable."""
        keys = ["gguf_path", "max_seq_len", "overlap_tokens", "val_ratio", "max_chunks",
                "lora_r", "lora_alpha", "target_set", "grad_accum", "seed",
                "instruct_ratio", "instruct_jsonl", "epochs", "max_steps"]
        d = asdict(self)
        out = {k: d[k] for k in keys}
        out["data_paths"] = list(self.data_paths)
        return out

    def to_json(self, path: str | Path) -> None:
        Path(path).parent.mkdir(parents=True, exist_ok=True)
        Path(path).write_text(json.dumps(asdict(self), ensure_ascii=False, indent=2), encoding="utf-8")

    @classmethod
    def from_json(cls, path: str | Path) -> "Settings":
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
        names = {f.name for f in fields(cls)}
        return cls(**{k: v for k, v in raw.items() if k in names})
