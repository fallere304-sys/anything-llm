"""End-to-end orchestration: check -> data -> load -> train -> export. Runs in the worker process."""
from __future__ import annotations

import json
import shutil
from pathlib import Path
from typing import Any

from . import dataset, envcheck, textprep
from .config import Settings
from .events import Cancelled, Reporter


def prepare_data(s: Settings, tok: Any, rep: Reporter) -> tuple[list[str], list[str]]:
    """Read novels, clean, chunk, dedupe, split, mix instructions. Returns (train_texts, val_texts)."""
    from .model_io import count_tokens_fn, instruct_renderer

    files = textprep.collect_files(s.data_paths)
    if not files:
        raise ValueError("学習用のテキストファイル(.txt/.epub)が見つかりませんでした。")
    count = count_tokens_fn(tok)
    chunks: list[str] = []
    for i, f in enumerate(files, 1):
        rep.check_cancel()
        text = textprep.read_novel(f)
        cs = dataset.chunk_text(text, count, s.max_seq_len - 1, s.overlap_tokens)  # -1: EOS
        rep.log(f"[{i}/{len(files)}] {f.name}: {len(text):,}文字 -> {len(cs)}チャンク")
        chunks += cs
        rep.progress("data", i, len(files))
    n0 = len(chunks)
    chunks = dataset.dedupe(chunks)
    if n0 != len(chunks):
        rep.log(f"重複チャンクを{n0 - len(chunks)}件除去しました。")
    if s.max_chunks > 0 and len(chunks) > s.max_chunks:
        import random

        keep = sorted(random.Random(s.seed).sample(range(len(chunks)), s.max_chunks))
        chunks = [chunks[i] for i in keep]
        rep.log(f"チャンク数を{s.max_chunks}に制限しました。")
    if len(chunks) < 2:
        raise ValueError("学習データが少なすぎます(2チャンク以上必要)。")
    train, val = dataset.split_train_val(chunks, s.val_ratio, s.seed)
    if s.instruct_jsonl:
        instr = dataset.load_instruct_jsonl(s.instruct_jsonl, instruct_renderer(tok))
        before = len(train)
        train = dataset.mix_instructions(train, instr, s.instruct_ratio, s.seed)
        rep.log(f"指示データを{len(train) - before}件混合しました(読込{len(instr)}件)。")
    rep.log(f"学習 {len(train)} / 検証 {len(val)} チャンク")
    return train, val


def run_pipeline(s: Settings, rep: Reporter) -> dict[str, Any]:
    """Run everything; returns a result dict (also written to results.json)."""
    import gc
    import os

    errs = s.validate()
    if errs:
        raise ValueError("\n".join(errs))
    work = Path(s.work_dir)
    run_dir = s.run_dir()
    for sub in (run_dir, work / "tmp"):
        sub.mkdir(parents=True, exist_ok=True)
    # Keep every big temp/cache file on the work drive
    os.environ["TMPDIR"] = os.environ["TEMP"] = os.environ["TMP"] = str(work / "tmp")
    os.environ.setdefault("HF_HOME", str(work / "hf_cache"))

    rep.progress("env", 0, 1)
    rep.log("環境をチェック中...")
    env = envcheck.check_environment()
    for it in env.issues:
        rep.log(f"[{it.level}] {it.message}")
    if not env.ok:
        raise RuntimeError("環境チェックでエラーが検出されました。上記のログを確認してください。")

    from .gguf_info import read_gguf_info
    from . import export, model_io

    info = read_gguf_info(s.gguf_path)
    rep.log(f"モデル: {info.name or Path(s.gguf_path).name} arch={info.arch} 約{info.n_params / 1e9:.2f}Bパラメータ")
    device = model_io.pick_device(s.device)
    fit = envcheck.check_model_fit(info.arch, info.n_params, env.vram_gb, device == "cuda")
    for it in fit:
        rep.log(f"[{it.level}] {it.message}")
    if any(i.level == "error" for i in fit):
        raise RuntimeError(next(i.message for i in fit if i.level == "error"))
    rep.log(f"デバイス: {device} / 作業フォルダ: {work}")

    rep.check_cancel()
    tok = model_io.load_tokenizer(s.gguf_path)
    train_txt, val_txt = prepare_data(s, tok, rep)
    train_ids = [model_io.encode_chunk(tok, t, s.max_seq_len) for t in train_txt]
    val_ids = [model_io.encode_chunk(tok, t, s.max_seq_len) for t in val_txt]

    rep.check_cancel()
    rep.log("GGUFを読み込み中(fp16/fp32へ展開)...")
    model = model_io.load_model(s.gguf_path, device)
    base_dir = run_dir / "base_config"
    export.write_base_config(model, tok, base_dir)

    from .trainer import train_lora

    try:
        res = train_lora(model, train_ids, val_ids, s, run_dir, device, rep)
    except Exception as e:
        if type(e).__name__ == "OutOfMemoryError":
            raise RuntimeError("GPUメモリ不足です。最大系列長を256などに下げるか、小さいモデルを使ってください。") from e
        raise
    del model
    gc.collect()
    try:
        import torch

        torch.cuda.empty_cache()
    except Exception:
        pass

    out_dir = s.resolved_output_dir() / s.run_name
    out_dir.mkdir(parents=True, exist_ok=True)
    rep.progress("export", 0, 2)
    rep.log("アダプターをGGUFに変換中...")
    adapter_gguf = export.convert_adapter(Path(res.adapter_dir), base_dir, out_dir / f"{s.run_name}-lora.gguf",
                                          s.adapter_outtype, rep)
    shutil.copytree(res.adapter_dir, out_dir / "adapter_hf", dirs_exist_ok=True)
    merged_path = ""
    if s.export_merged:
        rep.progress("export", 1, 2)
        tmp = run_dir / "tmp_merge"
        export.merge_adapter(s.gguf_path, Path(res.adapter_dir), tok, tmp / "hf", device, rep)
        out = export.export_merged(tmp / "hf", out_dir / f"{s.run_name}-merged-{s.quant_type}.gguf",
                                   s.quant_type, tmp, rep)
        merged_path = str(out)
        shutil.rmtree(tmp, ignore_errors=True)
    rep.progress("export", 2, 2)
    result = {"adapter_gguf": str(adapter_gguf), "merged_gguf": merged_path, "output_dir": str(out_dir),
              "baseline_ppl": res.baseline_ppl, "final_ppl": res.final_ppl, "steps": res.steps,
              "total_steps": res.total_steps, "resumed_from": res.resumed_from,
              "n_train": len(train_ids), "n_val": len(val_ids), "device": device,
              "final_loss": res.losses[-1] if res.losses else None}
    (out_dir / "results.json").write_text(json.dumps(result, ensure_ascii=False, indent=2), encoding="utf-8")
    if res.baseline_ppl and res.final_ppl:
        rep.log(f"検証パープレキシティ: {res.baseline_ppl:.3f} -> {res.final_ppl:.3f}")
    rep.log("完了しました。")
    return result
