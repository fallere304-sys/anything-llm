from pathlib import Path

from jpft import bootstrap, paths


def test_write_source_pth_is_rewritten_when_app_moves(tmp_path, monkeypatch):
    monkeypatch.setenv("JPFT_RUNTIME", str(tmp_path / "rt"))
    monkeypatch.setattr(bootstrap, "_site_packages", lambda py: tmp_path / "sp")
    py = Path("python")
    monkeypatch.setattr(paths, "source_dir", lambda: tmp_path / "app1")
    assert bootstrap.write_source_pth(py) is True
    assert (tmp_path / "sp" / "jpft_app.pth").read_text(encoding="utf-8").strip() == str(tmp_path / "app1")
    assert bootstrap.write_source_pth(py) is False  # unchanged -> no rewrite
    monkeypatch.setattr(paths, "source_dir", lambda: tmp_path / "app2")  # app moved / reinstalled
    assert bootstrap.write_source_pth(py) is True
    assert (tmp_path / "sp" / "jpft_app.pth").read_text(encoding="utf-8").strip() == str(tmp_path / "app2")


def test_popen_flags_platform():
    assert bootstrap.popen_flags() == (0x08000000 if __import__("os").name == "nt" else 0)


def test_install_torch_falls_back_when_arch_missing(monkeypatch):
    calls = []
    monkeypatch.setattr(bootstrap, "has_nvidia", lambda: True)
    monkeypatch.setattr(bootstrap, "_run", lambda cmd, log: calls.append(cmd) or 0)
    verdicts = iter([False, True])  # cu126 wheel lacks sm_61 -> cu118 works
    monkeypatch.setattr(bootstrap, "cuda_works", lambda py: next(verdicts))
    assert bootstrap.install_torch(Path("py"), lambda m: None) is True
    assert len(calls) == 2 and "torch==2.6.0+cu126" in calls[0] and "torch==2.6.0+cu118" in calls[1]
    assert all("--no-cache-dir" in c for c in calls)


def test_install_torch_cpu_without_nvidia(monkeypatch):
    calls = []
    monkeypatch.setattr(bootstrap, "has_nvidia", lambda: False)
    monkeypatch.setattr(bootstrap, "_run", lambda cmd, log: calls.append(cmd) or 0)
    assert bootstrap.install_torch(Path("py"), lambda m: None) is True
    assert len(calls) == 1 and "torch==2.6.0+cpu" in calls[0]
