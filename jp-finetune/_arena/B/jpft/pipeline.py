"""End-to-end pipeline: check -> load -> prepare data -> train -> export -> report."""
from __future__ import annotations

import json
import time
from pathlib import Path
from typing import Callable

from . import dataset, envcheck, exporter, modelio, runtime, textprep, trainer
from .config import JobConfig
from .trainer import Cancelled, Progress

EmitFn = Callable[[dict], None]


class Pipeline:
    """Runs one job. ``emit`` receives dict events (log/progress/result)."""

    def __init__(self, cfg: JobConfig, emit: EmitFn, cancel: Callable[[], bool]) -> None:
        self.cfg, self.emit, self.cancel = cfg, emit, cancel

    def log(self, msg: str) -> None:
        self.emit({"type": "log", "msg": msg})

    def progress(self, p: Progress) -> None:
        self.emit({"type": "progress", "phase": p.phase, "step": p.step, "total": p.total,
                   "loss": p.loss, "lr": p.lr, "msg": p.message})
        if p.phase == "train" and (p.step == 1 or p.step % 5 == 0 or p.step == p.total):
            self.log(f"ステップ {p.step}/{p.total}  loss={p.loss:.4f}  lr={p.lr:.2e}")

    def stage(self, name: str) -> None:
        self.log(f"=== {name} ===")
        self.emit({"type": "stage", "name": name})

    # -- data ---------------------------------------------------------
    def prepare_data(self, tok) -> tuple[list[list[int]], list[list[int]]]:
        cfg = self.cfg
        files = textprep.collect_files(cfg.novel_paths)
        if not files:
            raise trainer.TrainingError("読み込める小説ファイル(.txt/.epub)が見つかりません。")

        def encode(texts: list[str]) -> list[list[int]]:
            return tok(texts, add_special_tokens=False)["input_ids"]

        chunks: list[list[int]] = []
        for i, f in enumerate(files, 1):
            if self.cancel():
                raise Cancelled()
            text = textprep.load_document(f)
            c = dataset.chunk_text(text, encode, cfg.max_seq_len, cfg.overlap_tokens)
            self.log(f"[{i}/{len(files)}] {f.name}: {len(text)}文字 -> {len(c)}チャンク")
            chunks += c
        before = len(chunks)
        chunks = dataset.dedupe(chunks)
        if cfg.max_chunks > 0:
            chunks = chunks[: cfg.max_chunks]
        self.log(f"重複除去: {before} -> {len(chunks)}チャンク")
        train, val = dataset.split_train_val(chunks, cfg.val_ratio, cfg.seed, cfg.val_max_samples)
        if cfg.instruction_jsonl:
            tmpl = None
            if getattr(tok, "chat_template", None):
                tmpl = lambda m: tok.apply_chat_template(m, tokenize=False)  # noqa: E731
            texts = dataset.load_instruction_texts(cfg.instruction_jsonl, tmpl)
            n0 = len(train)
            train = dataset.mix_instructions(train, texts, encode, cfg.instruction_mix_ratio,
                                             cfg.max_seq_len, cfg.seed)
            self.log(f"指示データ混合: {len(texts)}件中 {len(train) - n0}件を追加")
        self.log(f"学習 {len(train)} / 検証 {len(val)} サンプル")
        return train, val

    # -- main ---------------------------------------------------------
    def run(self) -> dict:
        import torch

        cfg = self.cfg
        t0 = time.time()
        errs = cfg.validate()
        if errs:
            raise trainer.TrainingError("\n".join(errs))
        work = modelio.configure_work_env(cfg.work_dir)
        out = Path(cfg.output_dir)
        out.mkdir(parents=True, exist_ok=True)

        self.stage("環境チェック")
        env = envcheck.check_environment()
        for w in env.warnings:
            self.log("警告: " + w)
        device = "cpu" if cfg.force_cpu else env.device
        self.log(f"使用デバイス: {device} {env.gpu_name} {env.vram_gb or ''}")

        self.stage("モデル検査")
        info = modelio.inspect_gguf(cfg.model_path)
        ok, msgs = envcheck.check_model_suitability(info.arch, info.n_params, env.vram_gb, device == "cuda")
        for m in msgs:
            self.log(("警告: " if ok else "エラー: ") + m)
        if not ok:
            raise modelio.ModelError(msgs[0])
        self.log(f"{info.name}: arch={info.arch}, 約{info.n_params / 1e9:.2f}Bパラメータ")

        self.stage("モデル読み込み(GGUFを展開)")
        model, tok = modelio.load_model(cfg.model_path, device)
        base_cfg = modelio.write_base_config(model, tok, work / "export" / "base_cfg")

        self.stage("データ準備")
        train_ids, val_ids = self.prepare_data(tok)

        self.stage("LoRA準備")
        torch.manual_seed(cfg.seed)
        pm = trainer.make_peft_model(model, cfg, device)

        self.stage("学習前 検証perplexity")
        ppl_before = trainer.evaluate_ppl(pm, val_ids, device, self.cancel)
        self.log(f"学習前 perplexity: {ppl_before:.3f}" if ppl_before else "検証データなし")

        self.stage("学習")
        steps = trainer.train(pm, train_ids, cfg, device, work / "checkpoint",
                              self.progress, self.log, self.cancel)

        self.stage("学習後 検証perplexity")
        ppl_after = trainer.evaluate_ppl(pm, val_ids, device, self.cancel)
        self.log(f"学習後 perplexity: {ppl_after:.3f}" if ppl_after else "検証データなし")

        result: dict = {"steps": steps, "ppl_before": ppl_before, "ppl_after": ppl_after,
                        "train_samples": len(train_ids), "val_samples": len(val_ids),
                        "device": device, "files": {}}
        stem = Path(cfg.model_path).stem
        adapter_dir = work / "export" / "adapter"
        pm.save_pretrained(adapter_dir)
        llama = runtime.vendor_llama_dir()

        if cfg.export_adapter:
            self.stage("アダプターGGUF出力")
            f = exporter.export_adapter_gguf(adapter_dir, base_cfg, out / f"{stem}-jp-lora.gguf",
                                             llama, cfg.adapter_outtype, self.log)
            result["files"]["adapter_gguf"] = str(f)
        # always keep the raw PEFT adapter too
        keep = out / f"{stem}-jp-lora-peft"
        keep.mkdir(exist_ok=True)
        for p in adapter_dir.iterdir():
            (keep / p.name).write_bytes(p.read_bytes())
        result["files"]["peft_adapter"] = str(keep)

        if cfg.export_merged:
            self.stage("LoRAをマージ")
            merged = pm.merge_and_unload()
            merged = merged.to(torch.float16) if device == "cuda" else merged
            mdir = work / "export" / "merged_hf"
            # the weights are plain dequantised tensors; drop GGUF quantizer markers so HF will save them
            for attr, val in (("hf_quantizer", None), ("is_quantized", False)):
                if hasattr(merged, attr):
                    setattr(merged, attr, val)
            merged.config.quantization_config = None
            merged.save_pretrained(mdir, safe_serialization=True)
            tok.save_pretrained(mdir)
            self.stage("マージ済みGGUF出力")
            f = exporter.export_merged_gguf(mdir, out / f"{stem}-jp-{cfg.quant_type}.gguf",
                                            cfg.quant_type, llama, work / "export", self.log,
                                            cancel=self.cancel)
            result["files"]["merged_gguf"] = str(f)

        result["seconds"] = round(time.time() - t0, 1)
        result["summary"] = self.summary(result)
        (out / "report.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
        (out / "report.txt").write_text(result["summary"], encoding="utf-8")
        return result

    @staticmethod
    def summary(r: dict) -> str:
        b, a = r["ppl_before"], r["ppl_after"]
        lines = ["JP-Finetune 結果", f"ステップ数: {r['steps']}  デバイス: {r['device']}",
                 f"学習サンプル: {r['train_samples']}  検証サンプル: {r['val_samples']}"]
        if b and a:
            lines.append(f"検証perplexity: {b:.3f} -> {a:.3f} ({(a - b) / b * 100:+.1f}%)")
            lines.append("改善しました。" if a < b else "改善が見られません。学習率/データ量/エポックを見直してください。")
        for k, v in r["files"].items():
            lines.append(f"{k}: {v}")
        return "\n".join(lines)
