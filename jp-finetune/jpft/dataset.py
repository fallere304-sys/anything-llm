"""Chunking, dedupe, train/validation split and instruction JSONL mixing (no torch needed)."""
from __future__ import annotations

import hashlib
import json
import random
import re
from pathlib import Path
from typing import Callable, Iterable

CountFn = Callable[[str], int]
_SENT = re.compile(r"[^。！？!?\n]*[。！？!?]+[」』）)]*|[^。！？!?\n]+|\n+")


def split_sentences(text: str) -> list[str]:
    """Split Japanese text into sentence-ish units, keeping newlines as separate tokens."""
    return [m.group(0) for m in _SENT.finditer(text) if m.group(0)]


def _hard_split(piece: str, count: CountFn, max_tokens: int) -> list[str]:
    """Split an over-long unit by characters so every part fits max_tokens."""
    n = max(count(piece), 1)
    step = max(1, int(len(piece) * max_tokens / n * 0.9))
    parts = [piece[i:i + step] for i in range(0, len(piece), step)]
    out: list[str] = []
    for p in parts:
        out += _hard_split(p, count, max_tokens) if count(p) > max_tokens and len(p) > 1 else [p]
    return out


def chunk_text(text: str, count: CountFn, max_tokens: int, overlap_tokens: int = 0) -> list[str]:
    """Pack sentences into chunks of <= max_tokens, carrying ~overlap_tokens of trailing context."""
    units: list[tuple[str, int]] = []
    for s in split_sentences(text):
        c = count(s)
        if c > max_tokens:
            units += [(p, count(p)) for p in _hard_split(s, count, max_tokens)]
        else:
            units.append((s, c))
    chunks: list[str] = []
    cur: list[tuple[str, int]] = []
    total = 0
    for u, c in units:
        if total + c > max_tokens and cur:
            chunks.append("".join(x for x, _ in cur).strip())
            keep: list[tuple[str, int]] = []
            acc = 0
            for x, xc in reversed(cur):
                if acc + xc > overlap_tokens:
                    break
                keep.insert(0, (x, xc))
                acc += xc
            cur, total = keep, acc
            while cur and total + c > max_tokens:  # overlap must leave room for the new unit
                total -= cur.pop(0)[1]
        cur.append((u, c))
        total += c
    if cur:
        chunks.append("".join(x for x, _ in cur).strip())
    return [c for c in chunks if c]


def dedupe(chunks: Iterable[str]) -> list[str]:
    """Drop chunks that are identical after removing whitespace."""
    seen: set[str] = set()
    out: list[str] = []
    for c in chunks:
        h = hashlib.md5(re.sub(r"\s+", "", c).encode("utf-8")).hexdigest()
        if h not in seen:
            seen.add(h)
            out.append(c)
    return out


def split_train_val(chunks: list[str], val_ratio: float, seed: int = 42) -> tuple[list[str], list[str]]:
    """Block-wise split (neighbouring chunks overlap, so keep blocks together) with a fixed seed."""
    n = len(chunks)
    if n < 2 or val_ratio <= 0:
        return list(chunks), []
    n_val = max(1, round(n * val_ratio))
    block = max(1, min(8, n_val))
    blocks = [list(range(i, min(i + block, n))) for i in range(0, n, block)]
    random.Random(seed).shuffle(blocks)
    val_idx: set[int] = set()
    for b in blocks:
        if len(val_idx) >= n_val:
            break
        val_idx.update(b[: n_val - len(val_idx)])
    if len(val_idx) >= n:  # always keep something to train on
        val_idx = set(sorted(val_idx)[: n - 1])
    train = [c for i, c in enumerate(chunks) if i not in val_idx]
    val = [c for i, c in enumerate(chunks) if i in val_idx]
    return train, val


# OpenAI-style roles and ShareGPT "from" values
_ROLES = {"user": "user", "human": "user", "assistant": "assistant", "gpt": "assistant", "bot": "assistant",
          "model": "assistant"}


def load_instruct_jsonl(path: str | Path, render: Callable[[str, str], str] | None = None) -> list[str]:
    """Load instruction data. Accepts {instruction,input,output}, {prompt,response}, {messages:[{role,content}]},
    {conversations:[{from,value}]} (ShareGPT: human/gpt).

    ``render(user, assistant)`` formats a pair (e.g. with a chat template); a plain format is the default.
    """
    render = render or (lambda u, a: f"### 指示\n{u}\n\n### 応答\n{a}")
    out: list[str] = []
    for line in Path(path).read_text(encoding="utf-8-sig").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            obj = json.loads(line)
        except json.JSONDecodeError:
            continue
        user = assistant = ""
        msgs = obj.get("messages") if isinstance(obj.get("messages"), list) else obj.get("conversations")
        if isinstance(msgs, list):
            for m in msgs:
                if not isinstance(m, dict):
                    continue
                role = _ROLES.get(str(m.get("role") or m.get("from") or "").lower())
                text = str(m.get("content") if m.get("content") is not None else m.get("value", ""))
                if role == "user" and not user:
                    user = text
                elif role == "assistant" and user and not assistant:
                    assistant = text
        else:
            user = str(obj.get("instruction") or obj.get("prompt") or "")
            if obj.get("input"):
                user += "\n" + str(obj["input"])
            assistant = str(obj.get("output") or obj.get("response") or "")
        if user.strip() and assistant.strip():
            out.append(render(user.strip(), assistant.strip()))
    return out


def mix_instructions(train: list[str], instr: list[str], ratio: float, seed: int = 42) -> list[str]:
    """Add up to ratio*len(train) instruction samples and shuffle deterministically."""
    k = min(len(instr), int(len(train) * ratio))
    rng = random.Random(seed)
    mixed = train + rng.sample(instr, k)
    rng.shuffle(mixed)
    return mixed
