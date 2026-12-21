"""Export via bundled llama.cpp: adapter -> GGUF, merged model -> GGUF -> quantised GGUF."""
from __future__ import annotations

import os
import subprocess
from pathlib import Path
from typing import Callable

from . import runtime

LogFn = Callable[[str], None]


class ExportError(RuntimeError):
    """User-facing export failure (Japanese message)."""


def _exe_name(name: str) -> str:
    return name + (".exe" if os.name == "nt" else "")


def find_script(llama_dir: Path, name: str) -> Path:
    for cand in (llama_dir / name, llama_dir / "scripts" / name):
        if cand.is_file():
            return cand
    raise ExportError(f"llama.cpp の {name} が見つかりません: {llama_dir}\n(vendor/llama.cpp を確認してください)")


def find_quantize(llama_dir: Path) -> Path:
    for sub in ("", "bin", "build/bin", "b/bin", "build/bin/Release"):
        cand = llama_dir / sub / _exe_name("llama-quantize")
        if cand.is_file():
            return cand
    raise ExportError(f"llama-quantize が見つかりません: {llama_dir}")


def run_logged(cmd: list[str], log: LogFn, cancel: Callable[[], bool] | None = None, env: dict | None = None) -> None:
    """Run a subprocess, streaming merged output to ``log``. Raises ExportError on failure."""
    log("実行: " + " ".join(str(c) for c in cmd))
    full_env = dict(os.environ)
    full_env.update(env or {})
    full_env["PYTHONIOENCODING"] = "utf-8"
    proc = subprocess.Popen(
        [str(c) for c in cmd], stdout=subprocess.PIPE, stderr=subprocess.STDOUT,
        text=True, encoding="utf-8", errors="replace", env=full_env,
    )
    assert proc.stdout is not None
    for line in proc.stdout:
        line = line.rstrip()
        if line:
            log("  " + line)
        if cancel and cancel():
            proc.kill()
            from .trainer import Cancelled
            raise Cancelled()
    if proc.wait() != 0:
        raise ExportError(f"外部コマンドが失敗しました (終了コード {proc.returncode}): {Path(str(cmd[0])).name}")


def export_adapter_gguf(
    adapter_dir: Path, base_cfg_dir: Path, out_file: Path, llama_dir: Path,
    outtype: str, log: LogFn, python: str | None = None,
) -> Path:
    """Convert a PEFT adapter dir to a LoRA GGUF usable with ``llama-cli --lora``."""
    script = find_script(llama_dir, "convert_lora_to_gguf.py")
    out_file.parent.mkdir(parents=True, exist_ok=True)
    run_logged([python or runtime.python_exe(), script, "--base", base_cfg_dir,
                "--outfile", out_file, "--outtype", outtype, adapter_dir], log)
    if not out_file.is_file():
        raise ExportError("アダプターGGUFが生成されませんでした。")
    return out_file


def export_merged_gguf(
    merged_hf_dir: Path, out_file: Path, quant: str, llama_dir: Path, work_dir: Path,
    log: LogFn, python: str | None = None, cancel: Callable[[], bool] | None = None,
) -> Path:
    """HF dir -> f16 GGUF (in work_dir) -> llama-quantize -> ``out_file``."""
    script = find_script(llama_dir, "convert_hf_to_gguf.py")
    f16 = work_dir / "merged-f16.gguf"
    run_logged([python or runtime.python_exe(), script, merged_hf_dir, "--outfile", f16,
                "--outtype", "f16"], log, cancel)
    out_file.parent.mkdir(parents=True, exist_ok=True)
    if quant.upper() == "F16":
        f16.replace(out_file) if f16.drive == out_file.drive else out_file.write_bytes(f16.read_bytes())
    else:
        qbin = find_quantize(llama_dir)
        env = {}
        if os.name != "nt":  # shared libs next to the binary on Linux dev boxes
            env["LD_LIBRARY_PATH"] = str(qbin.parent) + os.pathsep + os.environ.get("LD_LIBRARY_PATH", "")
        run_logged([qbin, f16, out_file, quant.upper()], log, cancel, env)
        f16.unlink(missing_ok=True)
    if not out_file.is_file():
        raise ExportError("マージ済みGGUFが生成されませんでした。")
    return out_file


__all__ = ["export_adapter_gguf", "export_merged_gguf", "ExportError", "find_quantize"]
