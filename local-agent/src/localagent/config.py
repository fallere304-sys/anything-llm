"""設定。既定は「外部へ何も送らない・遅くても質を優先」。"""

from __future__ import annotations

import json
from dataclasses import dataclass, field, fields
from pathlib import Path


@dataclass
class Config:
    workspace: Path  # すべての保存物（DB・記憶・成果物）の置き場。ここの外へは書かない。
    llm_url: str = "http://127.0.0.1:8080"  # llama.cpp の llama-server。既定は自分のPC内だけ。
    llm_timeout_sec: int = 6 * 3600  # SSD展開は1回の応答に何時間もかかりうるので、待ち時間を長く取る。
    allow_remote_llm: bool = False  # 自分のPC以外のLLMへ送ることを許すか。既定は許さない。
    allow_domains: list[str] = field(default_factory=list)  # 読みに行ってよいサイト。空なら外へは出ない。
    allow_loopback_fetch: bool = False  # 試験用: 自分のPC内のサイトを読んでよいか。
    approval_ttl_sec: int = 24 * 3600  # 承認の有効期限。応答が遅い前提で長めにする。
    max_steps: int = 30  # 1つの依頼の操作の上限。
    verify_rounds: int = 1  # 最終回答の「批評→修正」の回数。0で無効。
    vote_samples: int = 1  # 最終回答の多数決の数。1で無効。
    max_tokens: int = 1024  # 1回の応答の長さの上限。
    temperature: float = 0.2
    notify_ntfy_url: str = ""  # 空なら、ファイルへ書くだけ。持ち主の端末に届く通知先を入れる。
    owner_label: str = "持ち主"  # 通知の宛名。
    mail_owner: str = ""  # 指示・承認を受け付ける、持ち主のメールアドレス。空ならメールは使わない。
    mail_bot: str = ""  # ツール専用のGmailアドレス。パスワードは環境変数 LOCALAGENT_SECRET_GMAIL_APP_PASSWORD に置く。

    @property
    def db_path(self) -> Path:
        return self.workspace / "agent.db"

    @property
    def memory_dir(self) -> Path:
        return self.workspace / "memory"

    @property
    def outbox_dir(self) -> Path:
        return self.workspace / "outbox"

    @property
    def skills_dir(self) -> Path:
        return self.workspace / "skills"

    @property
    def files_dir(self) -> Path:
        return self.workspace / "files"

    @classmethod
    def load(cls, path: str | Path) -> "Config":
        """JSONから読む。未知の項目は無視せず、エラーにする（打ち間違いを見逃さないため）。"""
        raw = json.loads(Path(path).read_text(encoding="utf-8"))
        known = {f.name for f in fields(cls)}
        unknown = set(raw) - known
        if unknown:
            raise ValueError(f"未知の設定項目: {sorted(unknown)}")
        raw["workspace"] = Path(raw["workspace"])
        return cls(**raw)

    def ensure_dirs(self) -> None:
        for d in (self.workspace, self.memory_dir, self.outbox_dir, self.files_dir):
            d.mkdir(parents=True, exist_ok=True)
