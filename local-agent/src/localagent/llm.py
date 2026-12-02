"""頭脳への接続。llama.cpp の llama-server（OpenAI互換）へ、自分のPC内だけで話す。"""

from __future__ import annotations

import json
import time
import urllib.error
import urllib.parse
import urllib.request
from typing import Protocol

LOOPBACK = {"127.0.0.1", "localhost", "::1"}


class LLM(Protocol):
    def chat(self, messages: list[dict], max_tokens: int = 1024, temperature: float = 0.2) -> str: ...


class LLMUnavailable(RuntimeError):
    pass


def check_local(url: str, allow_remote: bool) -> None:
    """既定では、自分のPC以外へ会話を送らない（X4）。"""
    host = urllib.parse.urlparse(url).hostname or ""
    if host not in LOOPBACK and not allow_remote:
        raise ValueError(f"LLMの宛先 {host} は自分のPCではありません。allow_remote_llm を明示しない限り使えません")


class LlamaServerClient:
    def __init__(self, url: str, timeout: int = 6 * 3600, allow_remote: bool = False,
                 retries: int = 3, backoff: float = 5.0, sleep=time.sleep) -> None:
        check_local(url, allow_remote)
        self.url, self.timeout, self.retries, self.backoff, self.sleep = url.rstrip("/"), timeout, retries, backoff, sleep
        self.last_timings: dict = {}

    def wait_ready(self, max_wait: float = 1800.0, poll: float = 5.0) -> bool:
        """モデルをSSDから読み込み中は /health が失敗する。読み込みが終わるまで待つ。"""
        waited = 0.0
        while waited <= max_wait:
            try:
                with urllib.request.urlopen(self.url + "/health", timeout=10) as r:
                    if r.status == 200:
                        return True
            except (urllib.error.URLError, OSError):
                pass
            self.sleep(poll)
            waited += poll
        return False

    def chat(self, messages: list[dict], max_tokens: int = 1024, temperature: float = 0.2) -> str:
        body = json.dumps({"messages": messages, "max_tokens": max_tokens, "temperature": temperature, "stream": False}).encode()
        last: Exception | None = None
        for attempt in range(self.retries):
            try:
                req = urllib.request.Request(self.url + "/v1/chat/completions", data=body, headers={"Content-Type": "application/json"})
                with urllib.request.urlopen(req, timeout=self.timeout) as r:
                    data = json.loads(r.read().decode("utf-8"))
                self.last_timings = data.get("timings", {}) or {}
                return data["choices"][0]["message"]["content"] or ""
            except (urllib.error.URLError, OSError, KeyError, ValueError) as e:
                last = e
                self.sleep(self.backoff * (attempt + 1))
        raise LLMUnavailable(f"LLMに接続できません: {last}")


class FakeLLM:
    """試験用。台本の返事を順に返す。足りなければ例外にして、台本の不足を見逃さない。"""

    def __init__(self, replies: list[str]) -> None:
        self.replies, self.calls = list(replies), []

    def chat(self, messages: list[dict], max_tokens: int = 1024, temperature: float = 0.2) -> str:
        self.calls.append(messages)
        if not self.replies:
            raise AssertionError("FakeLLM の台本が足りません")
        return self.replies.pop(0)
