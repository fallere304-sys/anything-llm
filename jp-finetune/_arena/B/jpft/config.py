"""Job configuration shared by the GUI and the worker process (no heavy imports)."""
from __future__ import annotations

import json
from dataclasses import asdict, dataclass, field, fields
from pathlib import Path

DEFAULT_WORK_DIR = r"C:\JPFinetuneWork"
QUANT_TYPES = ["Q4_K_M", "Q5_K_M", "Q6_K", "Q8_0", "F16"]


@dataclass
class JobConfig:
    """All user-facing settings. Defaults are deliberately conservative."""

    model_path: str = ""
    novel_paths: list[str] = field(default_factory=list)
    instruction_jsonl: str = ""
    work_dir: str = DEFAULT_WORK_DIR
    output_dir: str = ""
    # LoRA / training
    lora_r: int = 8
    lora_alpha: int = 16
    lora_dropout: float = 0.05
    all_linear: bool = False  # also adapt MLP projections (more VRAM)
    learning_rate: float = 1.5e-4
    epochs: float = 1.0
    max_seq_len: int = 512
    overlap_tokens: int = 64
    grad_accum: int = 16
    warmup_ratio: float = 0.05
    max_steps: int = 0  # 0 = derive from epochs
    save_every: int = 25
    seed: int = 42
    # data
    val_ratio: float = 0.05
    val_max_samples: int = 64
    max_chunks: int = 0  # 0 = unlimited
    instruction_mix_ratio: float = 0.2
    # export
    export_adapter: bool = True
    export_merged: bool = False
    quant_type: str = "Q4_K_M"
    adapter_outtype: str = "f16"
    # misc
    resume: bool = True
    force_cpu: bool = False

    def to_json(self) -> str:
        return json.dumps(asdict(self), ensure_ascii=False, indent=2)

    @classmethod
    def from_dict(cls, data: dict) -> "JobConfig":
        names = {f.name for f in fields(cls)}
        return cls(**{k: v for k, v in data.items() if k in names})

    @classmethod
    def load(cls, path: str | Path) -> "JobConfig":
        return cls.from_dict(json.loads(Path(path).read_text(encoding="utf-8")))

    def validate(self) -> list[str]:
        """Return a list of Japanese error messages (empty when valid)."""
        errs: list[str] = []
        if not self.model_path or not Path(self.model_path).is_file():
            errs.append("GGUFモデルファイルが見つかりません。")
        elif not self.model_path.lower().endswith(".gguf"):
            errs.append("モデルは .gguf ファイルを指定してください。")
        if not self.novel_paths:
            errs.append("学習用の小説ファイル(またはフォルダ)を指定してください。")
        if not self.work_dir:
            errs.append("作業フォルダを指定してください。")
        if not self.output_dir:
            errs.append("出力フォルダを指定してください。")
        if self.lora_r < 1 or self.lora_r > 256:
            errs.append("LoRAランクは1〜256で指定してください。")
        if not (1e-6 <= self.learning_rate <= 1e-2):
            errs.append("学習率が範囲外です(1e-6〜1e-2)。")
        if self.max_seq_len < 32:
            errs.append("最大系列長は32以上にしてください。")
        if self.overlap_tokens >= self.max_seq_len:
            errs.append("オーバーラップは最大系列長より小さくしてください。")
        if self.grad_accum < 1:
            errs.append("勾配累積は1以上にしてください。")
        if self.epochs <= 0 and self.max_steps <= 0:
            errs.append("エポック数は0より大きくしてください。")
        if self.quant_type not in QUANT_TYPES:
            errs.append(f"量子化タイプは {QUANT_TYPES} から選んでください。")
        return errs
