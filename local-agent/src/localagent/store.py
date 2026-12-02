"""永続の記録（SQLite）。電源が切れても、「何を実行したか／したか不明か」が残る。"""

from __future__ import annotations

import hashlib
import json
import sqlite3
import time
from pathlib import Path
from typing import Any, Callable

from .secrets_guard import redact

SCHEMA = """
CREATE TABLE IF NOT EXISTS jobs(
  id INTEGER PRIMARY KEY AUTOINCREMENT, dedupe_key TEXT UNIQUE, kind TEXT NOT NULL DEFAULT 'task',
  prompt TEXT NOT NULL, status TEXT NOT NULL, tainted INTEGER NOT NULL DEFAULT 0,
  pending TEXT, result TEXT, note TEXT, created REAL NOT NULL, updated REAL NOT NULL);
CREATE TABLE IF NOT EXISTS steps(
  job_id INTEGER NOT NULL, idx INTEGER NOT NULL, tool TEXT NOT NULL, args TEXT NOT NULL,
  args_hash TEXT NOT NULL, state TEXT NOT NULL, result TEXT, ts REAL NOT NULL, PRIMARY KEY(job_id, idx));
CREATE TABLE IF NOT EXISTS approvals(
  code TEXT PRIMARY KEY, job_id INTEGER NOT NULL, idx INTEGER NOT NULL, tool TEXT NOT NULL,
  args_hash TEXT NOT NULL, summary TEXT NOT NULL, reason TEXT NOT NULL,
  created REAL NOT NULL, expires REAL NOT NULL, state TEXT NOT NULL);
CREATE TABLE IF NOT EXISTS schedules(
  name TEXT PRIMARY KEY, kind TEXT NOT NULL, spec TEXT NOT NULL, prompt TEXT NOT NULL,
  job_kind TEXT NOT NULL DEFAULT 'task', enabled INTEGER NOT NULL DEFAULT 1, last_run REAL, state TEXT);
CREATE TABLE IF NOT EXISTS audit(ts REAL NOT NULL, event TEXT NOT NULL, job_id INTEGER, detail TEXT);
CREATE TABLE IF NOT EXISTS meta(key TEXT PRIMARY KEY, value TEXT);
"""


def args_hash(tool: str, args: dict) -> str:
    """操作の中身の指紋。承認は、この指紋が同じ操作にだけ効く。"""
    blob = json.dumps({"tool": tool, "args": args}, sort_keys=True, ensure_ascii=False)
    return hashlib.sha256(blob.encode("utf-8")).hexdigest()[:32]


class Store:
    def __init__(self, path: Path, clock: Callable[[], float] = time.time) -> None:
        self.clock = clock
        self.db = sqlite3.connect(str(path), isolation_level=None, timeout=30)
        self.db.row_factory = sqlite3.Row
        self.db.execute("PRAGMA journal_mode=WAL")
        self.db.execute("PRAGMA synchronous=FULL")  # 電源断でも直前の記録を失わないため。
        self.db.executescript(SCHEMA)

    def close(self) -> None:
        self.db.close()

    # ---- 記録 ----
    def audit(self, event: str, job_id: int | None = None, detail: str = "") -> None:
        self.db.execute("INSERT INTO audit VALUES(?,?,?,?)", (self.clock(), event, job_id, redact(detail)[:2000]))

    def meta_get(self, key: str, default: str | None = None) -> str | None:
        row = self.db.execute("SELECT value FROM meta WHERE key=?", (key,)).fetchone()
        return row["value"] if row else default

    def meta_set(self, key: str, value: str) -> None:
        self.db.execute("INSERT INTO meta VALUES(?,?) ON CONFLICT(key) DO UPDATE SET value=excluded.value", (key, value))

    # ---- 依頼 ----
    def submit(self, prompt: str, dedupe_key: str | None = None, kind: str = "task") -> tuple[int, bool]:
        """依頼を入れる。同じ dedupe_key は二度入らない（同じ指示を二度実行しないため）。"""
        now = self.clock()
        try:
            cur = self.db.execute(
                "INSERT INTO jobs(dedupe_key,kind,prompt,status,created,updated) VALUES(?,?,?,?,?,?)",
                (dedupe_key, kind, redact(prompt), "queued", now, now),
            )
            self.audit("submit", cur.lastrowid, f"kind={kind}")
            return int(cur.lastrowid), True
        except sqlite3.IntegrityError:
            row = self.db.execute("SELECT id FROM jobs WHERE dedupe_key=?", (dedupe_key,)).fetchone()
            return int(row["id"]), False

    def job(self, job_id: int) -> sqlite3.Row:
        return self.db.execute("SELECT * FROM jobs WHERE id=?", (job_id,)).fetchone()

    def jobs(self, status: str | None = None) -> list[sqlite3.Row]:
        if status:
            return self.db.execute("SELECT * FROM jobs WHERE status=? ORDER BY id", (status,)).fetchall()
        return self.db.execute("SELECT * FROM jobs ORDER BY id").fetchall()

    def set_status(self, job_id: int, status: str, note: str | None = None, result: str | None = None) -> None:
        self.db.execute(
            "UPDATE jobs SET status=?, note=COALESCE(?,note), result=COALESCE(?,result), updated=? WHERE id=?",
            (status, None if note is None else redact(note), None if result is None else redact(result), self.clock(), job_id),
        )
        self.audit("status", job_id, f"{status} {note or ''}")

    def set_pending(self, job_id: int, action: dict | None) -> None:
        self.db.execute("UPDATE jobs SET pending=? WHERE id=?", (None if action is None else json.dumps(action, ensure_ascii=False), job_id))

    def set_tainted(self, job_id: int) -> None:
        self.db.execute("UPDATE jobs SET tainted=1 WHERE id=?", (job_id,))
        self.audit("tainted", job_id, "外から読んだ文章に命令らしい文面。以後の操作は承認が要る")

    def claim_next(self) -> sqlite3.Row | None:
        row = self.db.execute("SELECT * FROM jobs WHERE status='queued' ORDER BY id LIMIT 1").fetchone()
        if row:
            self.set_status(row["id"], "running")
        return row

    # ---- 操作の記録（二重実行を防ぐ印） ----
    def steps(self, job_id: int) -> list[sqlite3.Row]:
        return self.db.execute("SELECT * FROM steps WHERE job_id=? ORDER BY idx", (job_id,)).fetchall()

    def begin_step(self, job_id: int, idx: int, tool: str, args: dict, approval_code: str | None = None) -> None:
        """実行の直前に「これから実行する」印を書く。承認は、同じ取引の中で使用済みにする。"""
        self.db.execute("BEGIN IMMEDIATE")
        try:
            if approval_code:
                cur = self.db.execute("UPDATE approvals SET state='used' WHERE code=? AND state='approved'", (approval_code,))
                if cur.rowcount != 1:
                    raise PermissionError("承認が使えません（未承認・使用済み・取り消し）")
            self.db.execute(
                "INSERT INTO steps VALUES(?,?,?,?,?,?,?,?)",
                (job_id, idx, tool, redact(json.dumps(args, ensure_ascii=False)), args_hash(tool, args), "intent", None, self.clock()),
            )
            self.db.execute("COMMIT")
        except BaseException:
            self.db.execute("ROLLBACK")
            raise

    def finish_step(self, job_id: int, idx: int, state: str, result: str) -> None:
        self.db.execute("UPDATE steps SET state=?, result=?, ts=? WHERE job_id=? AND idx=?", (state, redact(result)[:20000], self.clock(), job_id, idx))

    def drop_step(self, job_id: int, idx: int) -> None:
        self.db.execute("DELETE FROM steps WHERE job_id=? AND idx=?", (job_id, idx))

    def recover(self) -> list[int]:
        """起動時: 途中だった依頼を戻し、「実行したか不明」な操作に印を付ける。自動ではやり直さない。"""
        unknown: list[int] = []
        for row in self.db.execute("SELECT job_id, idx FROM steps WHERE state='intent'").fetchall():
            self.db.execute("UPDATE steps SET state='unknown' WHERE job_id=? AND idx=?", (row["job_id"], row["idx"]))
            self.audit("unknown_step", row["job_id"], f"idx={row['idx']}")
            unknown.append(row["job_id"])
        self.db.execute("UPDATE jobs SET status='queued' WHERE status='running'")
        return unknown

    # ---- 承認 ----
    def add_approval(self, code: str, job_id: int, idx: int, tool: str, ahash: str, summary: str, reason: str, ttl: float) -> None:
        now = self.clock()
        self.db.execute(
            "INSERT INTO approvals VALUES(?,?,?,?,?,?,?,?,?,?)",
            (code, job_id, idx, tool, ahash, redact(summary), redact(reason), now, now + ttl, "pending"),
        )
        self.audit("approval_requested", job_id, f"{tool} {code}")

    def approval(self, code: str) -> sqlite3.Row | None:
        return self.db.execute("SELECT * FROM approvals WHERE code=?", (code,)).fetchone()

    def approvals_for(self, job_id: int, idx: int) -> list[sqlite3.Row]:
        return self.db.execute("SELECT * FROM approvals WHERE job_id=? AND idx=? ORDER BY created", (job_id, idx)).fetchall()

    def decide(self, code: str, approve: bool) -> str:
        """承認・却下を1回だけ受け付ける。期限切れ・決定済みは受け付けない。"""
        row = self.approval(code)
        if row is None:
            return "unknown"
        if row["state"] != "pending":
            return "already_" + row["state"]
        if self.clock() > row["expires"]:
            self.db.execute("UPDATE approvals SET state='expired' WHERE code=?", (code,))
            return "expired"
        self.db.execute("UPDATE approvals SET state=? WHERE code=?", ("approved" if approve else "rejected", code))
        self.audit("approval_decided", row["job_id"], f"{code} {'approved' if approve else 'rejected'}")
        return "approved" if approve else "rejected"

    def expire_approvals(self) -> None:
        self.db.execute("UPDATE approvals SET state='expired' WHERE state='pending' AND expires<?", (self.clock(),))

    # ---- 予定 ----
    def add_schedule(self, name: str, kind: str, spec: str, prompt: str, job_kind: str = "task") -> None:
        self.db.execute(
            "INSERT INTO schedules(name,kind,spec,prompt,job_kind) VALUES(?,?,?,?,?) "
            "ON CONFLICT(name) DO UPDATE SET kind=excluded.kind, spec=excluded.spec, prompt=excluded.prompt, job_kind=excluded.job_kind",
            (name, kind, spec, redact(prompt), job_kind),
        )

    def schedules(self) -> list[sqlite3.Row]:
        return self.db.execute("SELECT * FROM schedules WHERE enabled=1 ORDER BY name").fetchall()

    def mark_schedule(self, name: str, last_run: float, state: str | None = None) -> None:
        self.db.execute("UPDATE schedules SET last_run=?, state=COALESCE(?,state) WHERE name=?", (last_run, state, name))
