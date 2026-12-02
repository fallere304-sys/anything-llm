"""サポート用の書き出し（Rの support_bundle の考え方）。依頼文・回答・記憶・鍵は含めない。"""

from __future__ import annotations

import json
import sys
import zipfile
from pathlib import Path

from . import __version__
from .config import Config
from .doctor import run as run_doctor
from .store import Store


def build(cfg: Config, store: Store, dest: Path) -> Path:
    jobs = [{"id": j["id"], "kind": j["kind"], "status": j["status"], "tainted": j["tainted"], "note": j["note"]} for j in store.jobs()]
    steps = [dict(r) for r in store.db.execute("SELECT job_id, idx, tool, state FROM steps ORDER BY job_id, idx")]
    audit = [dict(r) for r in store.db.execute("SELECT ts, event, job_id FROM audit ORDER BY ts DESC LIMIT 500")]  # 詳細(detail)は含めない。
    config = {k: v for k, v in cfg.__dict__.items() if k not in ("workspace", "mail_owner", "mail_bot", "notify_ntfy_url")}
    info = {"version": __version__, "python": sys.version.split()[0], "platform": sys.platform,
            "doctor": [list(r) for r in run_doctor(cfg)], "config": config}
    with zipfile.ZipFile(dest, "w", zipfile.ZIP_DEFLATED) as z:
        z.writestr("info.json", json.dumps(info, ensure_ascii=False, indent=2, default=str))
        z.writestr("jobs.json", json.dumps(jobs, ensure_ascii=False, indent=2))
        z.writestr("steps.json", json.dumps(steps, ensure_ascii=False, indent=2))
        z.writestr("audit.json", json.dumps(audit, ensure_ascii=False, indent=2))
    return dest
