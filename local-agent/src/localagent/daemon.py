"""常駐の本体。定期ジョブ・条件監視・承認待ちの再開・夜間整理を、1周ずつ回す。止まっても、次の周で続きから。"""

from __future__ import annotations

import hashlib
import time
from datetime import datetime
from pathlib import Path
from typing import Callable

from .agent import Agent, submit_task
from .config import Config
from .llm import LLM
from .memory import Memory
from .notify import Notifier
from .store import Store, args_hash

NIGHTLY = "nightly-consolidate"


class Daemon:
    def __init__(self, cfg: Config, store: Store, agent: Agent, memory: Memory, notifier: Notifier,
                 llm: LLM | None, clock: Callable[[], float] = time.time) -> None:
        self.cfg, self.store, self.agent, self.memory, self.notifier, self.llm, self.clock = cfg, store, agent, memory, notifier, llm, clock
        self.store.add_schedule(NIGHTLY, "daily", "03:00", "記憶の整理", job_kind="builtin:consolidate")

    # ---- 予定の発火 ----
    def _due(self, row, now: float) -> str | None:
        """発火するなら、その回を表す印（二重発火を防ぐ鍵）を返す。"""
        kind, spec, last = row["kind"], row["spec"], row["last_run"]
        if kind == "interval":
            every = int(spec)
            return f"{int(now // every)}" if last is None or now - last >= every else None
        if kind == "daily":
            hh, mm = (int(x) for x in spec.split(":"))
            dt = datetime.fromtimestamp(now)
            slot = dt.replace(hour=hh, minute=mm, second=0, microsecond=0)
            if dt >= slot and (last is None or datetime.fromtimestamp(last) < slot):  # 電源が切れていた日も、起きた後に1回だけ実行する。
                return slot.strftime("%Y-%m-%d")
            return None
        if kind == "file_changed":
            p = Path(spec)
            digest = hashlib.sha256(p.read_bytes()).hexdigest()[:16] if p.is_file() else "none"
            if row["state"] is None:  # 最初は基準を覚えるだけ。
                self.store.mark_schedule(row["name"], now, digest)
                return None
            return digest if digest != row["state"] else None
        raise ValueError(f"未知の予定の種類: {kind}")

    def fire_schedules(self) -> list[int]:
        fired, now = [], self.clock()
        for row in self.store.schedules():
            slot = self._due(row, now)
            if slot is None:
                continue
            job_id, created = self.store.submit(row["prompt"], dedupe_key=f"sched:{row['name']}:{slot}", kind=row["job_kind"])
            state = slot if row["kind"] == "file_changed" else None
            self.store.mark_schedule(row["name"], now, state)
            if created:
                fired.append(job_id)
        return fired

    # ---- 承認待ちの再開 ----
    def resume_waiting(self) -> list[int]:
        self.store.expire_approvals()
        resumed = []
        for job in self.store.jobs("waiting_approval"):
            if not job["pending"]:
                continue
            idx = len(self.store.steps(job["id"]))
            decided = [a for a in self.store.approvals_for(job["id"], idx) if a["state"] in ("approved", "rejected", "expired")]
            if decided:
                self.store.set_status(job["id"], "queued")
                resumed.append(job["id"])
        return resumed

    def resolve_unknown(self, job_id: int, how: str) -> None:
        """人が確かめた後の再開。retry=もう一度やる / accept=実行済みとして続ける。"""
        for s in self.store.steps(job_id):
            if s["state"] == "unknown":
                if how == "retry":
                    self.store.drop_step(job_id, s["idx"])
                else:
                    self.store.finish_step(job_id, s["idx"], "done", "（実行済みと人が確認）")
        self.store.audit("resolve_unknown", job_id, how)
        self.store.set_status(job_id, "queued")

    # ---- 組み込みの仕事 ----
    def _builtin(self, job) -> None:
        if job["kind"] == "builtin:consolidate":
            r = self.memory.consolidate(self.llm)
            self.store.set_status(job["id"], "done", result=f"記憶を整理しました: {r}")
        else:
            self.store.set_status(job["id"], "failed", note=f"未知の組み込み: {job['kind']}")

    def tick(self) -> dict:
        """1周。起動直後は recover() を先に呼ぶこと。"""
        self.store.meta_set("heartbeat", str(self.clock()))
        report = {"fired": self.fire_schedules(), "resumed": self.resume_waiting(), "ran": None}
        job = self.store.claim_next()
        if job:
            if job["kind"].startswith("builtin:"):
                self._builtin(job)
                report["ran"] = (job["id"], "builtin")
            else:
                report["ran"] = (job["id"], self.agent.run_job(job["id"]))
        return report

    def start(self) -> list[int]:
        """起動時の復旧。実行したか不明な操作に印を付け、止まった依頼を戻す。"""
        unknown = self.store.recover()
        if unknown:
            self.notifier.send("再起動後の確認", f"依頼 {sorted(set(unknown))} に、実行されたか不明な操作があります。自動ではやり直しません", "stop")
        return unknown
