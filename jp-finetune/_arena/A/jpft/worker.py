"""Worker-process entry point. Usage:
  python -m jpft.worker run settings.json     # full pipeline, JSON events on stdout
  python -m jpft.worker envcheck              # environment report (JSON)
  python -m jpft.worker inspect model.gguf    # GGUF header info + fit check (JSON)
"""
from __future__ import annotations

import json
import sys
import traceback
from pathlib import Path


def main(argv: list[str]) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    if len(argv) < 2:
        print(__doc__)
        return 2
    cmd = argv[1]
    if cmd == "envcheck":
        from .envcheck import check_environment

        print(json.dumps(check_environment().to_dict(), ensure_ascii=False))
        return 0
    if cmd == "inspect":
        from . import envcheck
        from .gguf_info import read_gguf_info

        info = read_gguf_info(argv[2])
        env = envcheck.check_environment()
        fit = envcheck.check_model_fit(info.arch, info.n_params, env.vram_gb, env.cuda_available)
        print(json.dumps({"arch": info.arch, "name": info.name, "n_params": info.n_params,
                          "issues": [i.__dict__ for i in fit]}, ensure_ascii=False))
        return 0
    if cmd == "run":
        from .config import Settings
        from .events import Cancelled, StdoutReporter
        from .pipeline import run_pipeline

        s = Settings.from_json(argv[2])
        cancel_file = s.run_dir() / "CANCEL"
        cancel_file.parent.mkdir(parents=True, exist_ok=True)
        cancel_file.unlink(missing_ok=True)
        rep = StdoutReporter(Path(cancel_file))
        try:
            rep.result(run_pipeline(s, rep))
            return 0
        except Cancelled:
            rep._emit({"type": "cancelled"})
            return 3
        except Exception as e:  # report to GUI, keep full trace in the log
            rep.log(traceback.format_exc())
            rep._emit({"type": "error", "msg": str(e) or type(e).__name__})
            return 1
    print(__doc__)
    return 2


if __name__ == "__main__":
    sys.exit(main(sys.argv))
