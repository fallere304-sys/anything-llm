"""Export: adapter -> GGUF (convert_lora_to_gguf.py) and optional merged+quantized GGUF."""
from __future__ import annotations

import os
import shutil
import subprocess
import sys
from pathlib import Path
from typing import Any

from . import paths
from .events import Cancelled, Reporter


def _kill_tree(proc: "subprocess.Popen[str]") -> None:
    """Stop the process and its children (plain terminate() leaves children alive on Windows)."""
    if os.name == "nt":
        subprocess.run(["taskkill", "/F", "/T", "/PID", str(proc.pid)], capture_output=True,
                       creationflags=0x08000000)
        return
    proc.terminate()
    try:
        proc.wait(5)
    except subprocess.TimeoutExpired:
        proc.kill()


def run_cmd(cmd: list[str], rep: Reporter, cwd: Path | None = None) -> None:
    """Run a subprocess, streaming output to the log; honours cancel; raises on non-zero exit."""
    env = dict(os.environ, PYTHONIOENCODING="utf-8", PYTHONUTF8="1")
    rep.log("実行: " + " ".join(str(c) for c in cmd))
    proc = subprocess.Popen([str(c) for c in cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
                            text=True, encoding="utf-8", errors="replace", cwd=cwd, env=env,
                            creationflags=0x08000000 if os.name == "nt" else 0)  # CREATE_NO_WINDOW
    import threading

    def pump() -> None:
        assert proc.stdout
        for line in proc.stdout:
            if line.strip():
                rep.log("  " + line.rstrip())

    t = threading.Thread(target=pump, daemon=True)
    t.start()
    while proc.poll() is None:
        if rep.cancelled():
            _kill_tree(proc)
            t.join(2)
            raise Cancelled()
        try:
            proc.wait(0.5)
        except subprocess.TimeoutExpired:
            pass
    t.join(5)
    if proc.returncode != 0:
        raise RuntimeError(f"外部コマンドが失敗しました (終了コード {proc.returncode}): {Path(str(cmd[0])).name}")


def write_base_config(model: Any, tok: Any, out_dir: Path) -> None:
    """Write a minimal local HF-style base dir (config + tokenizer) so converters need no hub access."""
    out_dir.mkdir(parents=True, exist_ok=True)
    import copy

    cfg = copy.deepcopy(model.config)
    if hasattr(cfg, "quantization_config"):  # GGUF marker would make converters try to dequantize
        del cfg.quantization_config
    if not getattr(cfg, "architectures", None):  # GGUF-derived configs lack it; converters need it
        cfg.architectures = [type(model).__name__]
    cfg.save_pretrained(str(out_dir))
    try:
        tok.save_pretrained(str(out_dir))
    except Exception:  # tokenizer is optional for the LoRA conversion
        pass


def convert_adapter(adapter_dir: Path, base_dir: Path, out_file: Path, outtype: str, rep: Reporter) -> Path:
    """PEFT adapter dir -> LoRA GGUF usable with llama.cpp ``--lora``."""
    script = paths.vendor_dir() / "convert_lora_to_gguf.py"
    if not script.is_file():
        raise FileNotFoundError(f"llama.cpp の変換スクリプトが見つかりません: {script}")
    out_file.parent.mkdir(parents=True, exist_ok=True)
    py = sys.executable
    run_cmd([py, script, adapter_dir, "--base", base_dir, "--outfile", out_file, "--outtype", outtype], rep)
    if not out_file.is_file():
        raise RuntimeError("アダプターGGUFが生成されませんでした。")
    return out_file


def merge_adapter(gguf_path: str, adapter_dir: Path, tok: Any, out_hf_dir: Path, device: str, rep: Reporter) -> None:
    """Load the base GGUF, apply the adapter, merge and save an HF directory."""
    from peft import PeftModel

    from .model_io import load_model

    rep.log("ベースモデルを再読み込みしてLoRAをマージ中...")
    base = load_model(gguf_path, device)
    merged = PeftModel.from_pretrained(base, str(adapter_dir)).merge_and_unload()
    # The dequantized weights are plain tensors: drop the GGUF quantizer marker so saving is allowed
    merged.hf_quantizer = None
    if hasattr(merged.config, "quantization_config"):
        del merged.config.quantization_config
    if not getattr(merged.config, "architectures", None):
        merged.config.architectures = [type(merged).__name__]
    shutil.rmtree(out_hf_dir, ignore_errors=True)
    merged.save_pretrained(str(out_hf_dir), safe_serialization=True)
    tok.save_pretrained(str(out_hf_dir))
    del merged, base


def export_merged(hf_dir: Path, out_file: Path, quant: str, work: Path, rep: Reporter) -> Path:
    """HF dir -> f16 GGUF -> llama-quantize (skipped for F16)."""
    vendor = paths.vendor_dir()
    conv = vendor / "convert_hf_to_gguf.py"
    if not conv.is_file():
        raise FileNotFoundError(f"llama.cpp の変換スクリプトが見つかりません: {conv}")
    work.mkdir(parents=True, exist_ok=True)
    out_file.parent.mkdir(parents=True, exist_ok=True)
    f16 = work / "merged-f16.gguf"
    run_cmd([sys.executable, conv, hf_dir, "--outfile", f16, "--outtype", "f16"], rep)
    if quant.upper() == "F16":
        shutil.move(str(f16), out_file)
        return out_file
    q = paths.find_quantize(vendor)
    if q is None:
        raise FileNotFoundError("llama-quantize が見つかりません (vendor/llama.cpp/bin)。")
    run_cmd([q, f16, out_file, quant.upper()], rep, cwd=q.parent)
    f16.unlink(missing_ok=True)
    return out_file
