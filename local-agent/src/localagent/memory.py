"""長期記憶。人が読めるMarkdownで持つ。夜間に整理する（元の記録は消さずに別名で残す）。"""

from __future__ import annotations

import json
import re
import time
from pathlib import Path
from typing import Callable

from .boost import extract_json
from .llm import LLM
from .secrets_guard import contains_secret, redact


def _grams(text: str) -> set[str]:
    """日本語にも効くよう、2文字の連なりと英数の語で照合する。"""
    t = re.sub(r"\s+", "", text.lower())
    words = set(re.findall(r"[a-z0-9]{2,}", text.lower()))
    return words | {t[i:i + 2] for i in range(len(t) - 1)}


class Memory:
    def __init__(self, directory: Path, clock: Callable[[], float] = time.time) -> None:
        self.dir, self.clock = directory, clock
        self.dir.mkdir(parents=True, exist_ok=True)
        self.inbox = self.dir / "inbox.jsonl"
        self.main = self.dir / "MEMORY.md"

    def remember(self, text: str, tags: list[str] | None = None) -> None:
        """鍵らしい内容は覚えない。覚えるのは、伏せ字にした後の文章だけ。"""
        if contains_secret(text):
            raise ValueError("鍵・パスワードらしい内容は、記憶に入れません")
        entry = {"ts": self.clock(), "text": redact(text)[:2000], "tags": tags or []}
        with self.inbox.open("a", encoding="utf-8") as f:
            f.write(json.dumps(entry, ensure_ascii=False) + "\n")

    def _inbox_entries(self) -> list[dict]:
        if not self.inbox.exists():
            return []
        out = []
        for line in self.inbox.read_text(encoding="utf-8").splitlines():
            try:
                out.append(json.loads(line))
            except ValueError:
                continue  # 壊れた1行は読み飛ばす（残りを失わないため）。
        return out

    def recall(self, query: str, limit: int = 5) -> list[str]:
        q = _grams(query)
        lines = [l.strip() for l in (self.main.read_text(encoding="utf-8").splitlines() if self.main.exists() else []) if l.strip() and not l.startswith("#")]
        lines += [e["text"] for e in self._inbox_entries()]
        scored = sorted(((len(q & _grams(l)) / (len(q) or 1), l) for l in lines), reverse=True)
        return [l for s, l in scored[:limit] if s > 0]

    def excerpt(self, query: str, limit_chars: int = 1500) -> str:
        head = self.main.read_text(encoding="utf-8")[:800] if self.main.exists() else ""
        hits = "\n".join("- " + h for h in self.recall(query))
        return (head + ("\n\n関連:\n" + hits if hits else ""))[:limit_chars]

    def consolidate(self, llm: LLM | None, max_tokens: int = 2048) -> dict:
        """夜間の整理。新しい記録を、既存の記憶に統合する。LLMが失敗しても、記録は失わない。"""
        entries = self._inbox_entries()
        if not entries:
            return {"merged": 0, "mode": "none"}
        old = self.main.read_text(encoding="utf-8") if self.main.exists() else ""
        new_lines = "\n".join(f"- {e['text']}" for e in entries)
        merged, mode = None, "append"
        if llm is not None:
            try:
                out = llm.chat(
                    [{"role": "system", "content": "記憶を整理する係です。既存の記憶と新しい記録を、重複を除き、事実ごとに短い箇条書きでまとめ直す。"
                      "鍵・パスワードは書かない。推測は書かない。JSONだけで答える: {\"memory\": \"Markdown本文\"}"},
                     {"role": "user", "content": f"既存の記憶:\n{old}\n\n新しい記録:\n{new_lines}"}],
                    max_tokens=max_tokens, temperature=0.0)
                obj = extract_json(out)
                text = obj.get("memory") if obj else None
                if isinstance(text, str) and text.strip() and not contains_secret(text):
                    merged, mode = redact(text.strip()) + "\n", "llm"
            except Exception:
                merged = None  # LLMが使えなくても、下の追記に切り替える。
        if merged is None:
            day = time.strftime("%Y-%m-%d", time.localtime(self.clock()))
            merged = (old.rstrip() + f"\n\n## {day} の記録\n{new_lines}\n").lstrip()
        if self.main.exists():
            (self.dir / "MEMORY.md.bak").write_text(old, encoding="utf-8")  # 直前の版を残す。
        tmp = self.main.with_suffix(".tmp")
        tmp.write_text(merged, encoding="utf-8")
        tmp.replace(self.main)  # 途中で止まっても、半端なファイルにならないよう置き換える。
        stamp = time.strftime("%Y%m%d-%H%M%S", time.localtime(self.clock()))
        self.inbox.replace(self.dir / f"inbox.processed-{stamp}.jsonl")
        return {"merged": len(entries), "mode": mode}
