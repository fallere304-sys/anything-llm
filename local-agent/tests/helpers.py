"""試験の共通部品。本物のモデルは使わず、台本のLLMと、llama-serverを真似た小さなHTTPサーバを使う。"""

from __future__ import annotations

import json
import tempfile
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from pathlib import Path

from localagent.agent import Agent
from localagent.config import Config
from localagent.daemon import Daemon
from localagent.llm import FakeLLM
from localagent.memory import Memory
from localagent.notify import Notifier
from localagent.secrets_guard import Vault
from localagent.store import Store
from localagent.tools import Context, build_tools


class Clock:
    """進められる時計。"""

    def __init__(self, t: float = 1_800_000_000.0) -> None:
        self.t = t

    def __call__(self) -> float:
        return self.t

    def advance(self, sec: float) -> None:
        self.t += sec


def act(tool: str, **args) -> str:
    return json.dumps({"tool": tool, "args": args}, ensure_ascii=False)


def final(text: str) -> str:
    return json.dumps({"final": text}, ensure_ascii=False)


class Env:
    def __init__(self, replies: list[str], verify_rounds: int = 0, environ: dict | None = None, fetcher=None, **cfg_kw) -> None:
        self.tmp = tempfile.TemporaryDirectory()
        self.cfg = Config(workspace=Path(self.tmp.name), verify_rounds=verify_rounds, **cfg_kw)
        self.cfg.ensure_dirs()
        self.clock = Clock()
        self.store = Store(self.cfg.db_path, self.clock)
        self.memory = Memory(self.cfg.memory_dir, self.clock)
        self.notifier = Notifier(self.cfg.outbox_dir, clock=self.clock)
        self.vault = Vault(environ if environ is not None else {})
        self.llm = FakeLLM(replies)
        self.ctx = Context(self.cfg, self.memory, self.notifier)
        if fetcher:
            self.ctx.fetcher = fetcher
        self.tools = build_tools(self.ctx)
        self.agent = Agent(self.cfg, self.store, self.llm, self.tools, self.memory, self.notifier, self.vault, self.clock)
        self.daemon = Daemon(self.cfg, self.store, self.agent, self.memory, self.notifier, self.llm, self.clock)

    def file(self, rel: str) -> Path:
        return self.cfg.files_dir / rel

    def close(self) -> None:
        self.store.close()
        self.tmp.cleanup()


class FakeLlamaServer:
    """llama-server を真似る。/health と /v1/chat/completions だけ。台本の返事を順に返す。"""

    def __init__(self, replies: list[str], fail_first: int = 0) -> None:
        outer = self
        self.replies, self.requests, self.fail_first = list(replies), [], fail_first

        class H(BaseHTTPRequestHandler):
            def log_message(self, *a):  # 試験の出力を汚さない。
                pass

            def do_GET(self):
                self.send_response(200 if self.path == "/health" else 404)
                self.end_headers()
                self.wfile.write(b"{}")

            def do_POST(self):
                body = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
                outer.requests.append(body)
                if outer.fail_first > 0:
                    outer.fail_first -= 1
                    self.send_response(503)
                    self.end_headers()
                    return
                reply = outer.replies.pop(0) if outer.replies else '{"final": "（台本切れ）"}'
                data = {"choices": [{"message": {"content": reply}}],
                        "usage": {"prompt_tokens": 120, "completion_tokens": 20},
                        "timings": {"prompt_per_second": 8.0, "predicted_per_second": 0.5}}
                raw = json.dumps(data).encode()
                self.send_response(200)
                self.send_header("Content-Type", "application/json")
                self.send_header("Content-Length", str(len(raw)))
                self.end_headers()
                self.wfile.write(raw)

        self.httpd = ThreadingHTTPServer(("127.0.0.1", 0), H)
        self.url = f"http://127.0.0.1:{self.httpd.server_address[1]}"
        threading.Thread(target=self.httpd.serve_forever, daemon=True).start()

    def close(self) -> None:
        self.httpd.shutdown()
        self.httpd.server_close()
