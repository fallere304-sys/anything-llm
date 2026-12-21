import sys

from jpft import runner
from jpft.config import Settings


def test_worker_envcheck_via_runner(monkeypatch):
    monkeypatch.setenv("JPFT_PYTHON", sys.executable)
    r = runner.run_json(["envcheck"])
    assert "issues" in r and "torch_version" in r


def test_worker_reports_error_event(monkeypatch, tmp_path):
    monkeypatch.setenv("JPFT_PYTHON", sys.executable)
    s = Settings(gguf_path=str(tmp_path / "missing.gguf"), work_dir=str(tmp_path / "w"), run_name="x")
    sp = tmp_path / "s.json"
    s.to_json(sp)
    job = runner.TrainingJob(sp, s.run_dir() / "CANCEL")
    evs = []
    while True:
        ev = job.events.get(timeout=60)
        evs.append(ev)
        if ev["type"] == "exit":
            break
    err = [e for e in evs if e["type"] == "error"]
    assert err and "GGUF" in err[0]["msg"]
    assert evs[-1]["code"] == 1
