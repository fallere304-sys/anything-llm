"""操作口。  python -m localagent <コマンド> --config 設定.json"""

from __future__ import annotations

import argparse
import json
import sys
import time
from pathlib import Path

from . import bench as bench_mod
from . import doctor as doctor_mod
from .agent import Agent, submit_task
from .config import Config
from .daemon import Daemon
from .llm import LlamaServerClient
from .mailbox import GmailMailbox, MailChannel
from .memory import Memory
from .notify import Notifier
from .power import keep_awake
from .secrets_guard import Vault
from .store import Store
from . import support as support_mod
from .tools import Context, build_tools


def build(cfg: Config, with_browser: bool = False):
    cfg.ensure_dirs()
    store = Store(cfg.db_path)
    memory, notifier, vault = Memory(cfg.memory_dir), Notifier(cfg.outbox_dir, cfg.notify_ntfy_url), Vault()
    llm = LlamaServerClient(cfg.llm_url, cfg.llm_timeout_sec, cfg.allow_remote_llm)
    ctx = Context(cfg, memory, notifier)
    tools = build_tools(ctx)
    if with_browser:
        from .browser import browser_tools
        tools.update(browser_tools(ctx, vault))
    agent = Agent(cfg, store, llm, tools, memory, notifier, vault)
    daemon = Daemon(cfg, store, agent, memory, notifier, llm)
    daemon.mail = MailChannel(store, GmailMailbox(cfg.mail_bot, vault), cfg.mail_owner, notifier) if cfg.mail_owner and cfg.mail_bot else None
    return store, daemon, llm, notifier


def main(argv: list[str] | None = None) -> int:
    ap = argparse.ArgumentParser(prog="localagent")
    ap.add_argument("--config", required=True)
    sub = ap.add_subparsers(dest="cmd", required=True)
    s = sub.add_parser("submit"); s.add_argument("prompt")
    r = sub.add_parser("run"); r.add_argument("--once", action="store_true"); r.add_argument("--interval", type=float, default=30); r.add_argument("--browser", action="store_true")
    sub.add_parser("status")
    sub.add_parser("approvals")
    for name in ("approve", "reject"):
        a = sub.add_parser(name); a.add_argument("code")
    rs = sub.add_parser("resume"); rs.add_argument("job", type=int); g = rs.add_mutually_exclusive_group(required=True); g.add_argument("--retry", action="store_true"); g.add_argument("--accept", action="store_true")
    sc = sub.add_parser("schedule"); sc.add_argument("name"); sc.add_argument("kind", choices=["interval", "daily", "file_changed"]); sc.add_argument("spec"); sc.add_argument("prompt")
    rm = sub.add_parser("remember"); rm.add_argument("text")
    sub.add_parser("nightly")
    sp = sub.add_parser("support"); sp.add_argument("dest")
    b = sub.add_parser("bench"); b.add_argument("--words", type=int, default=500)
    d = sub.add_parser("doctor"); d.add_argument("--model")
    ns = ap.parse_args(argv)
    cfg = Config.load(ns.config)

    if ns.cmd == "doctor":
        for state, item, todo in doctor_mod.run(cfg, ns.model):
            print(f"[{state}] {item}" + (f" … {todo}" if todo else ""))
        return 0
    if ns.cmd == "bench":
        m = bench_mod.measure(cfg.llm_url, ns.words)
        print(json.dumps(m, ensure_ascii=False, indent=2)); print(bench_mod.estimate(m))
        return 0

    store, daemon, llm, notifier = build(cfg, with_browser=getattr(ns, "browser", False))
    if ns.cmd == "submit":
        try:
            job_id, _ = submit_task(store, ns.prompt)
        except ValueError as e:
            print(e, file=sys.stderr); return 2
        print(f"依頼 #{job_id} を受け付けました")
    elif ns.cmd == "run":
        keep_awake()
        daemon.start()
        if not ns.once and not llm.wait_ready(0):
            print("llama-server の準備を待っています（モデルをSSDから読み込み中のことがあります）…")
            llm.wait_ready()
        while True:
            if daemon.mail:  # メールの指示・承認の取り込み。通信できなくても、本体は止めない。
                try:
                    daemon.mail.poll()
                except Exception as e:
                    print(f"メールの確認に失敗: {e}", file=sys.stderr)
            print(json.dumps(daemon.tick(), ensure_ascii=False))
            if ns.once:
                break
            time.sleep(ns.interval)
    elif ns.cmd == "status":
        for j in store.jobs():
            print(f"#{j['id']} [{j['status']}] {j['kind']} {j['prompt'][:50]!r} {j['note'] or ''}")
    elif ns.cmd == "approvals":
        for a in store.db.execute("SELECT * FROM approvals WHERE state='pending' ORDER BY created"):
            print(f"{a['code']}  依頼#{a['job_id']}  {a['summary']}  （{a['reason']}）")
    elif ns.cmd in ("approve", "reject"):
        print(store.decide(ns.code.strip().upper(), ns.cmd == "approve"))
    elif ns.cmd == "resume":
        daemon.resolve_unknown(ns.job, "retry" if ns.retry else "accept")
    elif ns.cmd == "schedule":
        store.add_schedule(ns.name, ns.kind, ns.spec, ns.prompt)
    elif ns.cmd == "remember":
        daemon.memory.remember(ns.text)
    elif ns.cmd == "support":
        print(support_mod.build(cfg, store, Path(ns.dest)))
    elif ns.cmd == "nightly":
        print(daemon.memory.consolidate(llm))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
