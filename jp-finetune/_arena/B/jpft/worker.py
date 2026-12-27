"""Worker process entry: ``python -m jpft.worker {env|inspect|run} ...``.

Emits one JSON event per stdout line prefixed with ``@@``. Cancel = existence of
``<work_dir>/cancel.flag`` (polled), which works the same on Windows and Linux.
"""
from __future__ import annotations

import json
import sys
import traceback
from pathlib import Path

PREFIX = "@@"


def emit(ev: dict) -> None:
    sys.stdout.write(PREFIX + json.dumps(ev, ensure_ascii=False) + "\n")
    sys.stdout.flush()


def cancel_flag_path(work_dir: str) -> Path:
    return Path(work_dir) / "cancel.flag"


def main(argv: list[str]) -> int:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8")
    cmd = argv[0] if argv else ""
    try:
        if cmd == "env":
            from .envcheck import check_environment

            emit({"type": "env", "report": check_environment().to_dict()})
        elif cmd == "inspect":
            from .envcheck import check_environment, check_model_suitability
            from .modelio import inspect_gguf

            info = inspect_gguf(argv[1])
            env = check_environment()
            ok, msgs = check_model_suitability(info.arch, info.n_params, env.vram_gb, env.cuda_available)
            emit({"type": "inspect", "ok": ok, "arch": info.arch, "params": info.n_params,
                  "name": info.name, "messages": msgs})
        elif cmd == "run":
            from .config import JobConfig
            from .pipeline import Pipeline
            from .trainer import Cancelled

            cfg = JobConfig.load(argv[1])
            flag = cancel_flag_path(cfg.work_dir)
            Path(cfg.work_dir).mkdir(parents=True, exist_ok=True)
            flag.unlink(missing_ok=True)
            try:
                result = Pipeline(cfg, emit, flag.exists).run()
                emit({"type": "result", "result": result})
            except Cancelled:
                emit({"type": "cancelled"})
                return 2
        else:
            emit({"type": "error", "msg": "不明なコマンドです", "detail": cmd})
            return 64
    except Exception as e:  # report every failure to the GUI as an event
        emit({"type": "error", "msg": str(e) or type(e).__name__, "detail": traceback.format_exc()})
        return 1
    return 0


if __name__ == "__main__":
    sys.exit(main(sys.argv[1:]))
