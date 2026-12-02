"""鍵・パスワードの扱い。モデル・ログ・記憶・通知には、値を一切渡さない。"""

from __future__ import annotations

import os
import re

MASK = "［伏せ字］"

# 強い目印: 受け付け時に「入れないでください」と断る。
_STRONG = [
    re.compile(r"(?i)(password|passwd|pwd|パスワード|暗証番号|api[_-]?key|secret|token|トークン|秘密鍵)\s*[:=：は]\s*\S+"),
    re.compile(r"\bsk-[A-Za-z0-9_\-]{16,}"),
    re.compile(r"\bgh[pousr]_[A-Za-z0-9]{20,}"),
    re.compile(r"\bAKIA[0-9A-Z]{16}\b"),
    re.compile(r"-----BEGIN [A-Z ]*PRIVATE KEY-----"),
]
# 弱い目印: 受け付けは断らないが、保存・通知の前に伏せる。
_WEAK = [re.compile(r"(?<![/\w])[A-Za-z0-9+_\-]{40,}={0,2}(?![/\w])")]
PLACEHOLDER = re.compile(r"\{\{secret:([A-Z0-9_]{1,40})\}\}")


def contains_secret(text: str) -> bool:
    """依頼文に、鍵らしい内容が直接書かれていないか。{{secret:名前}} は「名前」であって値ではないので除く。"""
    text = PLACEHOLDER.sub("", text)
    return any(p.search(text) for p in _STRONG)


def redact(text: str) -> str:
    """保存・通知・ログの前に、鍵らしい部分を伏せる。{{secret:名前}} の書き方は壊さない。"""
    holders: list[str] = []

    def keep(m: re.Match) -> str:
        holders.append(m.group(0))
        return f"\x00{len(holders) - 1}\x00"

    text = PLACEHOLDER.sub(keep, text)
    for p in _STRONG + _WEAK:
        text = p.sub(MASK, text)
    return re.sub(r"\x00(\d+)\x00", lambda m: holders[int(m.group(1))], text)


class Vault:
    """鍵の置き場。値は環境変数 LOCALAGENT_SECRET_<名前> にだけ置く。モデルは「名前」しか知らない。"""

    PREFIX = "LOCALAGENT_SECRET_"

    def __init__(self, environ: dict[str, str] | None = None) -> None:
        self._env = os.environ if environ is None else environ

    def names(self) -> list[str]:
        return sorted(k[len(self.PREFIX):] for k in self._env if k.startswith(self.PREFIX))

    def resolve(self, text: str) -> str:
        """実行の直前にだけ、{{secret:名前}} を値に置き換える。"""
        def sub(m: re.Match) -> str:
            key = self.PREFIX + m.group(1)
            if key not in self._env:
                raise KeyError(f"鍵 {m.group(1)} が登録されていません")
            return self._env[key]
        return PLACEHOLDER.sub(sub, text)

    def mask(self, text: str) -> str:
        """結果の中に、登録済みの値がそのまま出ていたら伏せる（画面が入力を写し返す場合の備え）。"""
        for k, v in self._env.items():
            if k.startswith(self.PREFIX) and len(v) >= 4:
                text = text.replace(v, MASK)
        return text
