"""End-to-end: GGUF -> LoRA (3 CPU steps) -> adapter GGUF (and merged GGUF, optional)."""
import json
import os

import pytest

from jpft.config import Settings
from jpft.events import Reporter
from jpft.pipeline import run_pipeline

from conftest import NOVEL


def make_settings(tmp_path, gguf, **kw):
    novel = tmp_path / "novel.txt"
    novel.write_bytes(NOVEL.encode("cp932"))  # also exercises Shift_JIS detection
    base = dict(gguf_path=str(gguf), data_paths=[str(novel)], work_dir=str(tmp_path / "work"),
                run_name="t", max_seq_len=64, overlap_tokens=8, grad_accum=2, max_steps=3,
                save_every=2, eval_max_samples=4, val_ratio=0.2, device="cpu", lora_r=4, lora_alpha=8)
    base.update(kw)
    return Settings(**base)


def test_gguf_to_adapter_gguf(tmp_path, model_env):
    logs = []
    s = make_settings(tmp_path, model_env)
    res = run_pipeline(s, Reporter(on_log=logs.append))
    assert res["steps"] == 3
    assert res["baseline_ppl"] and res["final_ppl"]
    out = tmp_path / "work" / "output" / "t"
    lora = out / "t-lora.gguf"
    assert lora.is_file() and lora.stat().st_size > 1000
    with open(lora, "rb") as f:
        assert f.read(4) == b"GGUF"
    assert json.loads((out / "results.json").read_text())["adapter_gguf"] == str(lora)
    assert (out / "adapter_hf" / "adapter_model.safetensors").is_file()
    # nothing heavy leaked outside the work dir
    assert (tmp_path / "work" / "runs" / "t" / "ckpt" / "trainer_state.pt").is_file()

    # re-running with identical settings resumes from the finished checkpoint (no retraining)
    res2 = run_pipeline(s, Reporter(on_log=logs.append))
    assert res2["resumed_from"] == 3


def test_cancel_saves_checkpoint_and_resumes(tmp_path, model_env):
    import threading

    from jpft.events import Cancelled

    ev = threading.Event()
    s = make_settings(tmp_path, model_env, max_steps=4, save_every=100)

    def on_progress(p):
        if p["stage"] == "train" and p["step"] == 2:
            ev.set()

    with pytest.raises(Cancelled):
        run_pipeline(s, Reporter(on_progress=on_progress, cancel_flag=ev))
    assert (tmp_path / "work" / "runs" / "t" / "ckpt" / "trainer_state.pt").is_file()
    res = run_pipeline(s, Reporter())
    assert res["resumed_from"] == 2 and res["steps"] == 4


@pytest.mark.skipif(not os.environ.get("JPFT_TEST_MERGED"), reason="set JPFT_TEST_MERGED=1 (slower)")
def test_merged_export(tmp_path, model_env):
    from jpft import paths

    if paths.find_quantize() is None:
        pytest.skip("llama-quantize missing")
    s = make_settings(tmp_path, model_env, max_steps=1, export_merged=True, quant_type="Q8_0")
    res = run_pipeline(s, Reporter())
    assert res["merged_gguf"] and os.path.getsize(res["merged_gguf"]) > 1000
