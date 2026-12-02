"""質の補強。遅くてよい前提で、時間を質に換える（批評→修正、多数決）。モデルに無い能力は足せない。"""

from __future__ import annotations

import json
import re
from collections import Counter

from .llm import LLM


def extract_json(text: str) -> dict | None:
    """返事の中から、最初の正しいJSONの塊を取り出す（コードの囲みや前置きがあってもよい）。"""
    text = re.sub(r"```(?:json)?", "", text)
    depth, start, in_str, esc = 0, -1, False, False
    for i, ch in enumerate(text):
        if in_str:
            if esc:
                esc = False
            elif ch == "\\":
                esc = True
            elif ch == '"':
                in_str = False
            continue
        if ch == '"':
            in_str = True
        elif ch == "{":
            if depth == 0:
                start = i
            depth += 1
        elif ch == "}" and depth:
            depth -= 1
            if depth == 0:
                try:
                    obj = json.loads(text[start:i + 1])
                    if isinstance(obj, dict):
                        return obj
                except ValueError:
                    pass
    return None


CRITIC = (
    "あなたは厳しい査読者です。依頼と回答案を読み、次を点検してください。\n"
    "1) 依頼に答えているか 2) 根拠なく断定していないか 3) 数値・固有名詞の誤りがないか 4) 確かめられないことを確かめたように書いていないか。\n"
    'JSONだけで答える: {"ok": true|false, "problems": "問題点", "revised": "直した回答（ok=falseのとき）"}'
)


def verify_final(llm: LLM, task: str, answer: str, rounds: int, max_tokens: int = 1024) -> tuple[str, int]:
    """回答案を批評させ、直す。直す必要がなくなれば止める。返すのは（回答, 実際に直した回数）。"""
    fixed = 0
    for _ in range(max(0, rounds)):
        out = llm.chat(
            [{"role": "system", "content": CRITIC}, {"role": "user", "content": f"依頼:\n{task}\n\n回答案:\n{answer}"}],
            max_tokens=max_tokens, temperature=0.0,
        )
        verdict = extract_json(out)
        if not verdict or verdict.get("ok") is True:
            break
        revised = verdict.get("revised")
        if not isinstance(revised, str) or not revised.strip():
            break
        answer, fixed = revised.strip(), fixed + 1
    return answer, fixed


def _norm(s: str) -> str:
    return re.sub(r"\s+", "", s).lower()


def vote_final(candidates: list[str]) -> str:
    """表記ゆれを除いて数え、最も多い回答を選ぶ。同数なら最初のもの。"""
    if not candidates:
        raise ValueError("候補がありません")
    counts = Counter(_norm(c) for c in candidates)
    top = max(counts.values())
    for c in candidates:
        if counts[_norm(c)] == top:
            return c
    return candidates[0]
