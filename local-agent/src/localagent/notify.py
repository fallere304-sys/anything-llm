"""持ち主への連絡。宛先は持ち主だけ。既定はファイルに書くだけ（外へは出ない）。"""

from __future__ import annotations

import json
import time
import urllib.request
from pathlib import Path
from typing import Callable

from .secrets_guard import redact


class Notifier:
    def __init__(self, outbox: Path, ntfy_url: str = "", clock: Callable[[], float] = time.time) -> None:
        self.outbox, self.ntfy_url, self.clock = outbox, ntfy_url, clock
        self.sinks: list[Callable[[str, str, str], None]] = []  # 持ち主宛ての追加の送り先（メールなど）。
        outbox.mkdir(parents=True, exist_ok=True)

    def send(self, title: str, body: str, kind: str = "info") -> None:
        title, body = redact(title), redact(body)
        with (self.outbox / "notifications.jsonl").open("a", encoding="utf-8") as f:
            f.write(json.dumps({"ts": self.clock(), "kind": kind, "title": title, "body": body}, ensure_ascii=False) + "\n")
        for sink in self.sinks:
            try:
                sink(title, body, kind)
            except Exception:
                pass  # 送り先の失敗で、本体は止めない。ファイルには残っている。
        if self.ntfy_url:  # 持ち主が自分で登録した宛先にだけ送る。
            try:
                req = urllib.request.Request(self.ntfy_url, data=body.encode("utf-8"), headers={"Title": title.encode("utf-8").decode("latin-1", "ignore")})
                urllib.request.urlopen(req, timeout=15).close()
            except Exception:
                pass  # 通知の失敗で、本体の処理は止めない。ファイルには残っている。

    def messages(self) -> list[dict]:
        p = self.outbox / "notifications.jsonl"
        return [json.loads(l) for l in p.read_text(encoding="utf-8").splitlines()] if p.exists() else []
