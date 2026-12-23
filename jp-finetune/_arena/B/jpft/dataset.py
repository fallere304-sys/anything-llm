"""Chunking, de-duplication, splitting and instruction-data mixing."""
from __future__ import annotations

import json
import random
import re
from dataclasses import dataclass
from pathlib import Path
from typing import Callable

EncodeFn = Callable[[list[str]], list[list[int]]]
"""Batch tokenizer: list of strings -> list of token-id lists (no special tokens)."""

_SENT_SPLIT = re.compile(r"(?<=[。！？!?」』）\n])")


def split_sentences(text: str) -> list[str]:
    """Split text after sentence-final punctuation / newlines, keeping delimiters."""
    return [s for s in _SENT_SPLIT.split(text) if s]


def chunk_text(text: str, encode: EncodeFn, max_len: int, overlap: int) -> list[list[int]]:
    """Pack sentences into token chunks of at most ``max_len`` with ~``overlap`` token overlap."""
    if overlap >= max_len:
        raise ValueError("overlap must be smaller than max_len")
    sents = split_sentences(text)
    if not sents:
        return []
    enc = encode(sents)
    # hard-split over-long sentences
    pieces: list[list[int]] = []
    for ids in enc:
        for i in range(0, len(ids), max_len):
            if ids[i : i + max_len]:
                pieces.append(ids[i : i + max_len])
    chunks: list[list[int]] = []
    cur: list[list[int]] = []
    cur_len = 0
    for ids in pieces:
        if cur and cur_len + len(ids) > max_len:
            chunks.append([t for p in cur for t in p])
            # carry trailing pieces as overlap
            carry: list[list[int]] = []
            n = 0
            for p in reversed(cur):
                if n + len(p) > overlap:
                    break
                carry.insert(0, p)
                n += len(p)
            cur, cur_len = carry, n
        cur.append(ids)
        cur_len += len(ids)
    if cur:
        tail = [t for p in cur for t in p]
        if not chunks or len(tail) > overlap:  # skip tail that is only overlap
            chunks.append(tail)
    return chunks


def dedupe(chunks: list[list[int]]) -> list[list[int]]:
    """Drop exact duplicate chunks, preserving order."""
    seen: set[tuple[int, ...]] = set()
    out = []
    for c in chunks:
        key = tuple(c)
        if key not in seen:
            seen.add(key)
            out.append(c)
    return out


def split_train_val(
    chunks: list[list[int]], val_ratio: float, seed: int, val_max: int
) -> tuple[list[list[int]], list[list[int]]]:
    """Shuffle and split. With >=2 chunks at least one goes to validation."""
    items = list(chunks)
    random.Random(seed).shuffle(items)
    if len(items) < 2:
        return items, []
    n_val = max(1, int(len(items) * val_ratio))
    n_val = min(n_val, val_max, len(items) - 1)
    return items[n_val:], items[:n_val]


def _first(d: dict, *keys: str) -> str:
    for k in keys:
        v = d.get(k)
        if isinstance(v, str) and v.strip():
            return v.strip()
    return ""


def format_instruction(rec: dict, chat_template: Callable[[list[dict]], str] | None = None) -> str:
    """Turn one JSONL record (Alpaca / prompt-response / messages) into training text."""
    msgs = rec.get("messages") or rec.get("conversations")
    if isinstance(msgs, list) and msgs:
        norm = []
        for m in msgs:
            role = m.get("role") or m.get("from") or "user"
            role = {"human": "user", "gpt": "assistant"}.get(role, role)
            norm.append({"role": role, "content": str(m.get("content") or m.get("value") or "")})
        if chat_template:
            return chat_template(norm)
        return "\n".join(f"### {m['role']}:\n{m['content']}" for m in norm)
    instr = _first(rec, "instruction", "prompt", "question")
    inp = _first(rec, "input")
    out = _first(rec, "output", "response", "answer")
    if not instr or not out:
        return ""
    user = instr + (f"\n\n{inp}" if inp else "")
    if chat_template:
        return chat_template([{"role": "user", "content": user}, {"role": "assistant", "content": out}])
    return f"### 指示:\n{user}\n\n### 応答:\n{out}"


def load_instruction_texts(
    path: str | Path, chat_template: Callable[[list[dict]], str] | None = None
) -> list[str]:
    """Read an instruction-style JSONL file into training strings (bad lines skipped)."""
    texts = []
    for line in Path(path).read_text(encoding="utf-8-sig").splitlines():
        line = line.strip()
        if not line:
            continue
        try:
            rec = json.loads(line)
        except json.JSONDecodeError:
            continue
        if isinstance(rec, dict):
            t = format_instruction(rec, chat_template)
            if t:
                texts.append(t)
    return texts


def mix_instructions(
    train: list[list[int]], instr_texts: list[str], encode: EncodeFn, ratio: float,
    max_len: int, seed: int,
) -> list[list[int]]:
    """Append up to ``ratio * len(train)`` instruction samples (truncated) to the train set."""
    if not instr_texts or ratio <= 0 or not train:
        return train
    n = max(1, int(len(train) * ratio))
    rng = random.Random(seed)
    picked = rng.sample(instr_texts, min(n, len(instr_texts)))
    ids = [x[:max_len] for x in encode(picked) if x]
    mixed = train + ids
    rng.shuffle(mixed)
    return mixed
