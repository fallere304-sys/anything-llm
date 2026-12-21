import sys

from jpft import envcheck, paths
from jpft.config import Settings
from jpft.events import EVT_PREFIX, Reporter, parse_event
from jpft.trainer import lr_at, plan_steps, sample_index


def test_settings_roundtrip_and_validate(tmp_path):
    s = Settings(gguf_path="nope.gguf")
    errs = s.validate()
    assert any("GGUF" in e for e in errs) and any("小説" in e for e in errs)
    s.to_json(tmp_path / "s.json")
    assert Settings.from_json(tmp_path / "s.json") == s
    assert s.max_seq_len == 512 and s.lora_r == 8 and 1e-4 <= s.learning_rate <= 2e-4


def test_default_work_dir_not_in_install(monkeypatch):
    s = Settings()
    assert "JPFinetuneWork" in s.work_dir


def test_model_fit_rules():
    assert envcheck.check_model_fit("mamba", 10**9, 6, True)[0].level == "error"
    assert envcheck.check_model_fit("qwen2", 500_000_000, 6, True)[0].level == "info"
    assert envcheck.check_model_fit("llama", 7_000_000_000, 6, True)[0].level == "error"
    assert envcheck.check_model_fit("llama", 3_000_000_000, 6, True)[0].level == "error"
    assert envcheck.check_model_fit("qwen2", 2_000_000_000, 6, True)[0].level == "warn"


def test_arch_check_and_guidance():
    assert envcheck._arch_supported("sm_61", ["sm_50", "sm_61", "sm_70"])
    assert not envcheck._arch_supported("sm_61", ["sm_75", "sm_80", "sm_90"])
    g = envcheck.reinstall_guidance()
    assert "cu126" in g and "cu118" in g and "download.pytorch.org" in g


def test_check_environment_runs():
    r = envcheck.check_environment()  # CPU box: should warn, not crash
    assert r.torch_version
    assert r.ok


def test_training_schedule_helpers():
    n = 7
    seen = {sample_index(m, n, 1) for m in range(n)}
    assert seen == set(range(n))
    assert sample_index(3, n, 1) == sample_index(3, n, 1)
    assert lr_at(0, 100, 1e-4, 0.1) < lr_at(9, 100, 1e-4, 0.1) <= 1e-4
    assert lr_at(99, 100, 1e-4, 0.1) < 2e-5
    assert plan_steps(100, Settings(grad_accum=16, epochs=1)) == (16, 7)
    assert plan_steps(3, Settings(grad_accum=16)) == (3, 1)
    assert plan_steps(100, Settings(max_steps=5)) == (16, 5)


def test_event_parse_and_reporter(tmp_path):
    assert parse_event(EVT_PREFIX + '{"type":"log"}') == {"type": "log"}
    assert parse_event("plain") is None
    flag = tmp_path / "CANCEL"
    r = Reporter(cancel_flag=flag)
    assert not r.cancelled()
    flag.write_text("1")
    assert r.cancelled()


def test_paths_vendor_override(monkeypatch, tmp_path):
    monkeypatch.setenv("JPFT_VENDOR", str(tmp_path))
    assert paths.vendor_dir() == tmp_path
    assert paths.find_quantize() is None
    (tmp_path / "bin").mkdir()
    (tmp_path / "bin" / f"llama-quantize{paths.EXE}").write_text("")
    assert paths.find_quantize() is not None
    monkeypatch.setenv("JPFT_PYTHON", sys.executable)
    assert str(paths.worker_python()) == sys.executable
