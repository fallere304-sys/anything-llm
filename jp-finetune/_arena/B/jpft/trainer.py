"""LoRA training loop: fp16 AMP, grad checkpointing, resumable, cancellable."""
from __future__ import annotations

import json
import math
import random
import shutil
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

from .config import JobConfig


class Cancelled(Exception):
    """Raised when the user cancels."""


class TrainingError(RuntimeError):
    """User-facing training failure (Japanese message)."""


@dataclass
class Progress:
    phase: str  # "train" | "eval" | ...
    step: int
    total: int
    loss: float | None = None
    lr: float | None = None
    message: str = ""


ProgressFn = Callable[[Progress], None]
LogFn = Callable[[str], None]


def target_modules(all_linear: bool) -> list[str]:
    mods = ["q_proj", "k_proj", "v_proj", "o_proj"]
    return mods + ["gate_proj", "up_proj", "down_proj"] if all_linear else mods


def make_peft_model(model, cfg: JobConfig, device: str):
    """Wrap model with LoRA and enable gradient checkpointing."""
    from peft import LoraConfig, get_peft_model

    if hasattr(model, "activation_checkpointing_enable"):  # transformers >= 5
        model.activation_checkpointing_enable(activation_checkpointing_kwargs={"use_reentrant": False})
    else:
        model.gradient_checkpointing_enable(gradient_checkpointing_kwargs={"use_reentrant": False})
    model.enable_input_require_grads()
    model.config.use_cache = False
    lcfg = LoraConfig(
        r=cfg.lora_r, lora_alpha=cfg.lora_alpha, lora_dropout=cfg.lora_dropout,
        target_modules=target_modules(cfg.all_linear), task_type="CAUSAL_LM",
    )
    peft_model = get_peft_model(model, lcfg)
    return peft_model


def _autocast(device: str):
    import torch

    if device == "cuda":
        return torch.autocast("cuda", dtype=torch.float16)
    return torch.autocast("cpu", enabled=False)


def evaluate_ppl(model, samples: list[list[int]], device: str, cancel: Callable[[], bool]) -> float | None:
    """Perplexity over token-id samples (batch size 1). None if no samples."""
    import torch

    if not samples:
        return None
    model.eval()
    nll, ntok = 0.0, 0
    with torch.no_grad():
        for ids in samples:
            if cancel():
                raise Cancelled()
            if len(ids) < 2:
                continue
            x = torch.tensor([ids], device=device)
            with _autocast(device):
                loss = model(input_ids=x, labels=x).loss
            nll += float(loss.detach()) * (len(ids) - 1)
            ntok += len(ids) - 1
    return math.exp(nll / ntok) if ntok else None


def _lr_lambda(total: int, warmup: int):
    def f(step: int) -> float:
        if step < warmup:
            return (step + 1) / max(1, warmup)
        prog = (step - warmup) / max(1, total - warmup)
        return max(0.05, 0.5 * (1 + math.cos(math.pi * min(1.0, prog))))
    return f


def plan_steps(n_train: int, cfg: JobConfig) -> int:
    """Total optimizer steps for the configuration."""
    if cfg.max_steps > 0:
        return cfg.max_steps
    return max(1, math.ceil(n_train * cfg.epochs / cfg.grad_accum))


def _sample_order(n: int, count: int, seed: int) -> list[int]:
    order: list[int] = []
    ep = 0
    while len(order) < count:
        idx = list(range(n))
        random.Random(seed + ep).shuffle(idx)
        order += idx
        ep += 1
    return order[:count]


def _save_checkpoint(model, opt, sched, scaler, step: int, meta: dict, ckpt: Path) -> None:
    import torch

    tmp = ckpt.with_name(ckpt.name + ".tmp")
    if tmp.exists():
        shutil.rmtree(tmp)
    model.save_pretrained(tmp / "adapter")
    torch.save({"opt": opt.state_dict(), "sched": sched.state_dict(),
                "scaler": scaler.state_dict(), "step": step}, tmp / "state.pt")
    (tmp / "meta.json").write_text(json.dumps(meta), encoding="utf-8")
    if ckpt.exists():
        shutil.rmtree(ckpt)
    tmp.rename(ckpt)


def _try_resume(model, opt, sched, scaler, meta: dict, ckpt: Path, device: str, log: LogFn) -> int:
    import torch
    from peft import set_peft_model_state_dict

    if not (ckpt / "meta.json").is_file():
        return 0
    try:
        old = json.loads((ckpt / "meta.json").read_text(encoding="utf-8"))
        if old != meta:
            log("既存チェックポイントは設定が異なるため無視します。")
            return 0
        st = torch.load(ckpt / "state.pt", map_location=device, weights_only=False)
        from safetensors.torch import load_file

        set_peft_model_state_dict(model, load_file(str(ckpt / "adapter" / "adapter_model.safetensors")))
        opt.load_state_dict(st["opt"])
        sched.load_state_dict(st["sched"])
        scaler.load_state_dict(st["scaler"])
        log(f"チェックポイントからステップ {st['step']} を再開します。")
        return int(st["step"])
    except Exception as e:
        log(f"チェックポイントの読み込みに失敗したため最初から開始します: {e}")
        return 0


def train(
    model, train_ids: list[list[int]], cfg: JobConfig, device: str, ckpt_dir: str | Path,
    on_progress: ProgressFn, log: LogFn, cancel: Callable[[], bool],
) -> int:
    """Run LoRA training on a peft model. Returns the number of completed steps."""
    import torch

    if not train_ids:
        raise TrainingError("学習データが空です。小説ファイルの内容を確認してください。")
    total = plan_steps(len(train_ids), cfg)
    params = [p for p in model.parameters() if p.requires_grad]
    for p in params:  # keep trainable (LoRA) weights in fp32 for stable fp16 AMP
        p.data = p.data.float()
    opt = torch.optim.AdamW(params, lr=cfg.learning_rate, weight_decay=0.0)
    warm = max(1, int(total * cfg.warmup_ratio))
    sched = torch.optim.lr_scheduler.LambdaLR(opt, _lr_lambda(total, warm))
    scaler = torch.amp.GradScaler("cuda", enabled=(device == "cuda"))
    ckpt = Path(ckpt_dir)
    meta = {"r": cfg.lora_r, "lr": cfg.learning_rate, "n": len(train_ids), "total": total,
            "accum": cfg.grad_accum, "seq": cfg.max_seq_len, "model": Path(cfg.model_path).name}
    step = _try_resume(model, opt, sched, scaler, meta, ckpt, device, log) if cfg.resume else 0
    order = _sample_order(len(train_ids), total * cfg.grad_accum, cfg.seed)

    model.train()
    log(f"学習開始: {len(train_ids)}サンプル / {total}ステップ (勾配累積 {cfg.grad_accum})")
    try:
        while step < total:
            if cancel():
                raise Cancelled()
            loss_sum, n_ok = 0.0, 0
            for j in range(cfg.grad_accum):
                if cancel():
                    raise Cancelled()
                ids = train_ids[order[step * cfg.grad_accum + j]]
                if len(ids) < 2:
                    continue
                x = torch.tensor([ids], device=device)
                with _autocast(device):
                    loss = model(input_ids=x, labels=x).loss
                scaler.scale(loss / cfg.grad_accum).backward()
                loss_sum += float(loss.detach())
                n_ok += 1
            scaler.unscale_(opt)
            torch.nn.utils.clip_grad_norm_(params, 1.0)
            scaler.step(opt)
            scaler.update()
            opt.zero_grad(set_to_none=True)
            sched.step()
            step += 1
            avg = loss_sum / max(1, n_ok)
            on_progress(Progress("train", step, total, avg, sched.get_last_lr()[0]))
            if step % cfg.save_every == 0 and step < total:
                _save_checkpoint(model, opt, sched, scaler, step, meta, ckpt)
    except torch.cuda.OutOfMemoryError as e:
        raise TrainingError(
            "GPUメモリ不足です。最大系列長を小さくする・LoRAランクを下げる・小さいモデルを使う、"
            "などを試してください。"
        ) from e
    except Cancelled:
        if step > 0:
            _save_checkpoint(model, opt, sched, scaler, step, meta, ckpt)
            log("キャンセルしました。チェックポイントを保存済み(次回再開できます)。")
        raise
    if ckpt.exists():
        shutil.rmtree(ckpt, ignore_errors=True)  # finished: checkpoint no longer needed
    return step
