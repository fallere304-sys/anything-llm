"""LoRA training loop: fp16 AMP on CUDA, gradient checkpointing, resumable checkpoints, cancel."""
from __future__ import annotations

import math
import random
import shutil
import time
from dataclasses import dataclass, field
from pathlib import Path
from typing import Any

from .config import Settings
from .events import Cancelled, Reporter


MAX_BAD_STEPS = 8  # consecutive non-finite-loss / skipped optimizer steps before aborting


class TrainingDiverged(RuntimeError):
    """Raised when training produces NaN/inf loss or every step is skipped by the GradScaler."""


class BadStepGuard:
    """Counts consecutive bad steps (non-finite loss or GradScaler-skipped step) and aborts."""

    def __init__(self, limit: int = MAX_BAD_STEPS) -> None:
        self.limit = limit
        self.consecutive = 0

    def update(self, loss: float, skipped: bool = False) -> None:
        bad = (not math.isfinite(loss)) or skipped
        self.consecutive = self.consecutive + 1 if bad else 0
        if not math.isfinite(loss) and self.consecutive >= 1:
            raise TrainingDiverged("学習中にlossがNaN/infになりました。学習率を下げるか、最大系列長・LoRAランクを見直してください。"
                                   "(fp16でオーバーフローした可能性があります)")
        if self.consecutive >= self.limit:
            raise TrainingDiverged(f"{self.limit}ステップ連続でGradScalerが更新をスキップしました(勾配がinf/NaN)。"
                                   "学習率を下げて再試行してください。")


@dataclass
class TrainResult:
    steps: int = 0
    total_steps: int = 0
    baseline_ppl: float | None = None
    final_ppl: float | None = None
    losses: list[float] = field(default_factory=list)
    adapter_dir: str = ""
    resumed_from: int = 0


def sample_index(micro: int, n: int, seed: int) -> int:
    """Deterministic shuffled index for global micro-step ``micro`` (reshuffled each epoch)."""
    epoch, pos = divmod(micro, n)
    perm = list(range(n))
    random.Random(seed + epoch).shuffle(perm)
    return perm[pos]


def lr_at(step: int, total: int, base_lr: float, warmup_ratio: float) -> float:
    """Linear warmup then cosine decay to 10% of base."""
    warm = max(1, int(total * warmup_ratio))
    if step < warm:
        return base_lr * (step + 1) / warm
    prog = (step - warm) / max(1, total - warm)
    return base_lr * (0.1 + 0.9 * 0.5 * (1 + math.cos(math.pi * min(1.0, prog))))


def plan_steps(n_train: int, s: Settings) -> tuple[int, int]:
    """Return (effective grad_accum, total optimizer steps)."""
    accum = max(1, min(s.grad_accum, n_train))
    if s.max_steps > 0:
        return accum, s.max_steps
    return accum, max(1, math.ceil(s.epochs * n_train / accum))


def evaluate_ppl(model: Any, samples: list[list[int]], device: str, max_samples: int, rep: Reporter) -> float | None:
    """Token-weighted perplexity over up to ``max_samples`` validation samples."""
    import torch

    if not samples:
        return None
    model.eval()
    nll, cnt = 0.0, 0
    with torch.no_grad():
        for ids in samples[:max_samples]:
            rep.check_cancel()
            x = torch.tensor([ids], device=device)
            with torch.autocast("cuda", dtype=torch.float16, enabled=device == "cuda"):
                loss = model(input_ids=x, labels=x).loss
            n = len(ids) - 1
            nll += float(loss) * n
            cnt += n
    return math.exp(nll / max(cnt, 1))


def _save_checkpoint(model: Any, opt: Any, scaler: Any, step: int, state: dict[str, Any], ckpt: Path) -> None:
    import torch

    tmp = ckpt.with_name(ckpt.name + ".tmp")
    shutil.rmtree(tmp, ignore_errors=True)
    model.save_pretrained(str(tmp))
    torch.save({"step": step, "optimizer": opt.state_dict(),
                "scaler": scaler.state_dict() if scaler is not None else None, **state}, tmp / "trainer_state.pt")
    shutil.rmtree(ckpt, ignore_errors=True)
    tmp.rename(ckpt)


def _try_resume(model: Any, opt: Any, scaler: Any, ckpt: Path, fingerprint: dict, rep: Reporter) -> dict[str, Any] | None:
    import torch
    from peft import set_peft_model_state_dict
    from safetensors.torch import load_file

    st_path = ckpt / "trainer_state.pt"
    if not st_path.exists():
        return None
    st = torch.load(st_path, map_location="cpu", weights_only=False)
    if st.get("fingerprint") != fingerprint:
        rep.log("既存チェックポイントは設定が異なるため無視します。")
        return None
    set_peft_model_state_dict(model, load_file(str(ckpt / "adapter_model.safetensors")))
    opt.load_state_dict(st["optimizer"])
    if scaler is not None and st.get("scaler"):
        scaler.load_state_dict(st["scaler"])
    rep.log(f"チェックポイントからステップ {st['step']} を再開します。")
    return st


def train_lora(model: Any, train_ids: list[list[int]], val_ids: list[list[int]], s: Settings,
               run_dir: Path, device: str, rep: Reporter) -> TrainResult:
    """Wrap ``model`` with LoRA, train, save the adapter to run_dir/adapter and return metrics."""
    import torch
    from peft import LoraConfig, get_peft_model

    torch.manual_seed(s.seed)
    cuda = device == "cuda"
    model.config.use_cache = False
    if hasattr(model, "activation_checkpointing_enable"):  # transformers >= 5
        model.activation_checkpointing_enable(activation_checkpointing_kwargs={"use_reentrant": False})
    else:
        model.gradient_checkpointing_enable(gradient_checkpointing_kwargs={"use_reentrant": False})
    model.enable_input_require_grads()
    cfg = LoraConfig(r=s.lora_r, lora_alpha=s.lora_alpha, lora_dropout=s.lora_dropout,
                     target_modules=s.target_modules(), task_type="CAUSAL_LM")
    model = get_peft_model(model, cfg)
    params = [p for p in model.parameters() if p.requires_grad]
    for p in params:  # LoRA weights must be fp32 so GradScaler.unscale_ never sees fp16 grads
        p.data = p.data.float()
    rep.log(f"学習対象パラメータ: {sum(p.numel() for p in params):,}")
    opt = torch.optim.AdamW(params, lr=s.learning_rate, weight_decay=0.0)
    scaler = torch.amp.GradScaler("cuda") if cuda else None

    accum, total = plan_steps(len(train_ids), s)
    fp = {**s.fingerprint(), "n_train": len(train_ids)}
    ckpt = run_dir / "ckpt"
    res = TrainResult(total_steps=total)
    state: dict[str, Any] = {"fingerprint": fp, "baseline_ppl": None, "losses": []}
    start = 0
    resumed = _try_resume(model, opt, scaler, ckpt, fp, rep)
    if resumed:
        start = int(resumed["step"])
        state.update(baseline_ppl=resumed.get("baseline_ppl"), losses=list(resumed.get("losses", [])))
        res.resumed_from = start
    if state["baseline_ppl"] is None:
        rep.log("学習前の検証パープレキシティを計算中...")
        state["baseline_ppl"] = evaluate_ppl(model, val_ids, device, s.eval_max_samples, rep)
    res.baseline_ppl = state["baseline_ppl"]
    if res.baseline_ppl:
        rep.log(f"学習前 検証PPL: {res.baseline_ppl:.3f}")

    n = len(train_ids)
    t0 = time.time()
    guard = BadStepGuard()
    step = start
    last_saved = start
    try:
        while step < total:
            model.train()
            lr = lr_at(step, total, s.learning_rate, s.warmup_ratio)
            for g in opt.param_groups:
                g["lr"] = lr
            acc_loss = 0.0
            for k in range(accum):
                rep.check_cancel()
                ids = train_ids[sample_index(step * accum + k, n, s.seed)]
                x = torch.tensor([ids], device=device)
                with torch.autocast("cuda", dtype=torch.float16, enabled=cuda):
                    loss = model(input_ids=x, labels=x).loss / accum
                if scaler is not None:
                    scaler.scale(loss).backward()
                else:
                    loss.backward()
                acc_loss += float(loss.detach())
            if scaler is not None:
                scaler.unscale_(opt)
            torch.nn.utils.clip_grad_norm_(params, 1.0)
            skipped = False
            if scaler is not None:
                scale_before = scaler.get_scale()
                scaler.step(opt)
                scaler.update()
                skipped = scaler.get_scale() < scale_before  # scale shrinks when inf/NaN grads skipped the step
            else:
                opt.step()
            opt.zero_grad(set_to_none=True)
            step += 1
            guard.update(acc_loss, skipped)
            state["losses"].append(acc_loss)
            done = step - start
            eta = (time.time() - t0) / done * (total - step)
            rep.progress("train", step, total, loss=round(acc_loss, 4), lr=lr, eta_sec=int(eta))
            rep.log(f"step {step}/{total} loss={acc_loss:.4f} lr={lr:.2e}")
            if s.save_every > 0 and step % s.save_every == 0 and step < total:
                _save_checkpoint(model, opt, scaler, step, state, ckpt)
                last_saved = step
    except Cancelled:
        opt.zero_grad(set_to_none=True)
        if step > last_saved:
            _save_checkpoint(model, opt, scaler, step, state, ckpt)
            rep.log(f"中断: ステップ {step} でチェックポイントを保存しました。")
        raise

    res.steps = step
    res.losses = state["losses"]
    adapter_dir = run_dir / "adapter"
    shutil.rmtree(adapter_dir, ignore_errors=True)
    model.save_pretrained(str(adapter_dir))
    res.adapter_dir = str(adapter_dir)
    rep.log("学習後の検証パープレキシティを計算中...")
    res.final_ppl = evaluate_ppl(model, val_ids, device, s.eval_max_samples, rep)
    _save_checkpoint(model, opt, scaler, step, {**state, "baseline_ppl": res.baseline_ppl}, ckpt)
    return res
