"""実測の道具。「推定」を「実測」に置き換えるために、利用者のPCで最初に走らせる。"""

from __future__ import annotations

import json
import time
import urllib.request


def measure(url: str, prompt_words: int = 500, gen_tokens: int = 64, timeout: int = 6 * 3600) -> dict:
    """llama-server に、長い入力と短い出力を1回ずつ頼み、入力処理と生成の速さを測る。"""
    text = ("これは速度を測るための文章です。 " * (prompt_words // 8 + 1))[: prompt_words * 4]
    body = json.dumps({"messages": [{"role": "user", "content": text + "\n上の文章を一言で要約してください。"}],
                       "max_tokens": gen_tokens, "temperature": 0.0, "stream": False}).encode()
    t0 = time.time()
    req = urllib.request.Request(url.rstrip("/") + "/v1/chat/completions", data=body, headers={"Content-Type": "application/json"})
    with urllib.request.urlopen(req, timeout=timeout) as r:
        data = json.loads(r.read().decode("utf-8"))
    wall = time.time() - t0
    usage, timings = data.get("usage", {}), data.get("timings", {}) or {}
    return {
        "wall_sec": round(wall, 2),
        "prompt_tokens": usage.get("prompt_tokens"),
        "completion_tokens": usage.get("completion_tokens"),
        "prefill_tok_per_sec": timings.get("prompt_per_second"),
        "decode_tok_per_sec": timings.get("predicted_per_second"),
    }


def estimate(m: dict, steps: int = 30, in_tokens_per_step: int = 3000, out_tokens_per_step: int = 300) -> str:
    """実測値から、典型的な依頼1件（30手）の所要時間を見積もる。測れていない値があれば、見積もらない。"""
    p, d = m.get("prefill_tok_per_sec"), m.get("decode_tok_per_sec")
    if not p or not d:
        return "サーバが速度を返さなかったため、見積もれません（wall_sec と token 数から手計算してください）"
    sec = steps * (in_tokens_per_step / p + out_tokens_per_step / d)
    return f"依頼1件（{steps}手）の目安: 約{sec / 3600:.1f}時間（入力処理{p:.1f} tok/s、生成{d:.2f} tok/s で計算。履歴の再処理を含まない下限）"
