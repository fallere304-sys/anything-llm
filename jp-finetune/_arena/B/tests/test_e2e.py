"""End-to-end: GGUF -> data prep -> LoRA (3 steps, CPU) -> adapter GGUF, via the worker process."""
import json
import os
import sys

import pytest

from jpft.config import JobConfig
from jpft.jobrunner import WorkerProcess

NOVEL = ("吾輩《わがはい》は猫である。名前はまだ無い。どこで生れたかとんと見当がつかぬ。"
         "何でも薄暗いじめじめした所でニャーニャー泣いていた事だけは記憶している。\n") * 1
TEXT = "\n".join(NOVEL.replace("名前", f"名前{i}") for i in range(40))

pytestmark = pytest.mark.e2e


def _cfg(tmp_path, gguf, **kw):
    novels = tmp_path / "novels"
    novels.mkdir(exist_ok=True)
    (novels / "neko.txt").write_bytes(TEXT.encode("cp932"))
    base = dict(model_path=str(gguf), novel_paths=[str(novels)], work_dir=str(tmp_path / "work"),
                output_dir=str(tmp_path / "out"), max_steps=3, grad_accum=2, max_seq_len=64,
                overlap_tokens=8, save_every=2, lora_r=4, lora_alpha=8, force_cpu=True,
                val_max_samples=3)
    base.update(kw)
    return JobConfig(**base)


def _run(cfg, tmp_path, monkeypatch, llama):
    monkeypatch.setenv("JPFT_LLAMACPP", str(llama))
    w = WorkerProcess.for_job(cfg, tmp_path / "job.json")
    w.start()
    events = []
    while True:
        ev = w.events.get(timeout=600)
        events.append(ev)
        if ev["type"] == "exit":
            break
    return events


def test_e2e_adapter_gguf(tmp_path, monkeypatch, e2e_assets):
    gguf, llama = e2e_assets
    events = _run(_cfg(tmp_path, gguf), tmp_path, monkeypatch, llama)
    errors = [e for e in events if e["type"] == "error"]
    assert not errors, errors[0].get("detail")
    res = next(e for e in events if e["type"] == "result")["result"]
    assert res["steps"] == 3
    assert res["ppl_before"] and res["ppl_after"]
    assert len([e for e in events if e["type"] == "progress"]) == 3
    out = tmp_path / "out"
    lora = out / "q-jp-lora.gguf"
    assert lora.is_file() and lora.stat().st_size > 1000
    assert lora.read_bytes()[:4] == b"GGUF"
    assert (out / "q-jp-lora-peft" / "adapter_config.json").is_file()
    assert (out / "report.txt").is_file()
    assert json.loads((out / "report.json").read_text(encoding="utf-8"))["steps"] == 3
    # temp/work artifacts stayed in the work dir
    assert (tmp_path / "work" / "export" / "base_cfg" / "config.json").is_file()
    assert events[-1]["code"] == 0


def test_e2e_rejects_unsupported_arch_message(tmp_path, monkeypatch):
    from jpft.modelio import ModelError, inspect_gguf

    bad = tmp_path / "bad.gguf"
    bad.write_bytes(b"not a gguf")
    with pytest.raises(ModelError):
        inspect_gguf(bad)


def test_e2e_resume_and_cancel(tmp_path, monkeypatch, e2e_assets):
    """In-process: cancel after step 1 leaves a checkpoint that a second run resumes from."""
    gguf, llama = e2e_assets
    from jpft.pipeline import Pipeline
    from jpft.trainer import Cancelled

    cfg = _cfg(tmp_path, gguf, export_adapter=False, max_steps=3, save_every=100)
    seen = {"n": 0}

    def emit(ev):
        if ev["type"] == "progress":
            seen["n"] += 1

    with pytest.raises(Cancelled):
        Pipeline(cfg, emit, lambda: seen["n"] >= 1).run()
    assert (tmp_path / "work" / "checkpoint" / "state.pt").is_file()
    logs = []
    Pipeline(cfg, lambda ev: logs.append(ev.get("msg", "")), lambda: False).run()
    assert any("再開します" in m for m in logs)
    assert not (tmp_path / "work" / "checkpoint").exists()


def test_e2e_merged_quantized(tmp_path, monkeypatch, e2e_assets):
    gguf, llama = e2e_assets
    cfg = _cfg(tmp_path, gguf, export_adapter=False, export_merged=True, quant_type="Q8_0", max_steps=1)
    events = _run(cfg, tmp_path, monkeypatch, llama)
    errors = [e for e in events if e["type"] == "error"]
    assert not errors, errors[0].get("detail")
    merged = tmp_path / "out" / "q-jp-Q8_0.gguf"
    assert merged.is_file() and merged.read_bytes()[:4] == b"GGUF"
