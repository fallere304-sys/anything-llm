"""道具箱。危険度で分け、取り消せない操作は必ず承認を取る。モデルが指定できるのは、ここに登録した道具だけ。"""

from __future__ import annotations

import urllib.parse
import urllib.request
from dataclasses import dataclass, field
from html.parser import HTMLParser
from pathlib import Path
from typing import Callable

from .config import Config
from .memory import Memory
from .notify import Notifier
from .secrets_guard import contains_secret

# 危険度: read=読むだけ / write=新しい物を作る / send=持ち主へ送る / irreversible=取り消せない
RISKS = ("read", "write", "send", "irreversible")
MAX_FETCH_BYTES = 1_000_000
MAX_WRITE_BYTES = 200_000


@dataclass
class Tool:
    name: str
    risk: str
    doc: str  # モデルに見せる説明。
    run: Callable[[dict], str]
    describe: Callable[[dict], str]  # 承認の依頼に書く「行うこと」。
    validate: Callable[[dict], None] = lambda a: None
    external: bool = False  # 結果が外の文章（命令が混ざりうる）か。
    always_approve: bool = False  # 危険度に関わらず必ず承認を取るか。
    fingerprint: Callable[[dict], str] = lambda a: ""  # 承認と同じ「画面・対象」にだけ効かせる指紋。


class _TextExtractor(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.parts: list[str] = []
        self._skip = 0

    def handle_starttag(self, tag, attrs):
        if tag in ("script", "style", "noscript"):
            self._skip += 1

    def handle_endtag(self, tag):
        if tag in ("script", "style", "noscript") and self._skip:
            self._skip -= 1

    def handle_data(self, data):
        if not self._skip and data.strip():
            self.parts.append(data.strip())


def html_to_text(html: str) -> str:
    p = _TextExtractor()
    p.feed(html)
    return "\n".join(p.parts)


def safe_path(root: Path, rel: str) -> Path:
    """作業場所の外へ出る指定（..、絶対パス、リンク）は断る。"""
    if not isinstance(rel, str) or not rel or "\x00" in rel:
        raise ValueError("パスが不正です")
    target = (root / rel).resolve()
    if not target.is_relative_to(root.resolve()):
        raise ValueError("作業場所の外は扱えません")
    return target


def check_url(url: str, cfg: Config) -> urllib.parse.ParseResult:
    """読みに行ってよい宛先か。許可したサイトだけ。鍵らしい内容や認証情報つきの宛先は断る。"""
    u = urllib.parse.urlparse(url)
    host = u.hostname or ""
    if u.username or u.password:
        raise ValueError("認証情報つきの宛先は開きません")
    if contains_secret(url):
        raise ValueError("宛先に鍵らしい内容が含まれています")
    loop = host in ("127.0.0.1", "localhost", "::1")
    if loop:
        if not cfg.allow_loopback_fetch:
            raise ValueError("自分のPC内の宛先は許可されていません")
    else:
        if u.scheme != "https":
            raise ValueError("https の宛先だけ開けます")
        if not any(host == d or host.endswith("." + d) for d in cfg.allow_domains):
            raise ValueError(f"{host} は許可したサイトの一覧にありません")
    return u


def default_fetcher(url: str) -> str:
    req = urllib.request.Request(url, headers={"User-Agent": "localagent/0.1"})
    with urllib.request.urlopen(req, timeout=30) as r:
        raw = r.read(MAX_FETCH_BYTES + 1)
    if len(raw) > MAX_FETCH_BYTES:
        raise ValueError("大きすぎるため読みません")
    return raw.decode("utf-8", "replace")


@dataclass
class Context:
    cfg: Config
    memory: Memory
    notifier: Notifier
    fetcher: Callable[[str], str] = default_fetcher
    extra: dict = field(default_factory=dict)


def build_tools(ctx: Context) -> dict[str, Tool]:
    cfg, root = ctx.cfg, ctx.cfg.files_dir
    root.mkdir(parents=True, exist_ok=True)

    def read_file(a):
        p = safe_path(root, a["path"])
        if not p.is_file():
            raise ValueError("ファイルがありません")
        return p.read_text(encoding="utf-8", errors="replace")[:20000]

    def list_dir(a):
        p = safe_path(root, a.get("path", "."))
        return "\n".join(sorted(x.name + ("/" if x.is_dir() else "") for x in p.iterdir())) or "(空)"

    def write_file(a):
        p = safe_path(root, a["path"])
        data = a["content"]
        if len(data.encode("utf-8")) > MAX_WRITE_BYTES:
            raise ValueError("大きすぎます")
        existed = p.exists()
        if existed and not a.get("overwrite"):
            raise ValueError("すでにあります。上書きするなら overwrite=true（承認が要ります）")
        p.parent.mkdir(parents=True, exist_ok=True)
        if existed:
            (p.with_name(p.name + ".bak")).write_bytes(p.read_bytes())  # 上書き前の版を残す。
        p.write_text(data, encoding="utf-8")
        return f"{a['path']} を{'上書き' if existed else '作成'}しました"

    def delete_file(a):
        p = safe_path(root, a["path"])
        if not p.is_file():
            raise ValueError("ファイルがありません")
        trash = root / ".trash"
        trash.mkdir(exist_ok=True)
        p.replace(trash / (p.name + f".{int(ctx.memory.clock())}"))  # 消さずに退避する。
        return f"{a['path']} を削除しました（.trash に退避）"

    def remember(a):
        ctx.memory.remember(a["text"], a.get("tags"))
        return "記憶に追加しました（夜間に整理します）"

    def recall(a):
        hits = ctx.memory.recall(a["query"])
        return "\n".join("- " + h for h in hits) or "(該当なし)"

    def fetch_url(a):
        u = check_url(a["url"], cfg)
        body = ctx.fetcher(a["url"])
        text = html_to_text(body) if "<" in body[:2000] else body
        return f"宛先: {u.hostname}\n{text[:8000]}"

    def notify_owner(a):
        ctx.notifier.send(a.get("title", "お知らせ"), a["text"], "agent")
        return "持ち主に知らせました"

    def need(*keys):
        def v(a):
            for k in keys:
                if not isinstance(a.get(k), str) or not a[k].strip():
                    raise ValueError(f"引数 {k} が必要です（文字列）")
        return v

    tools = [
        Tool("read_file", "read", "作業場所のファイルを読む。args: path", read_file, lambda a: f"ファイル「{a.get('path')}」を読みます", need("path"), external=True),
        Tool("list_dir", "read", "作業場所の一覧。args: path(省略可)", list_dir, lambda a: "一覧を見ます"),
        Tool("recall", "read", "記憶を探す。args: query", recall, lambda a: "記憶を探します", need("query")),
        Tool("remember", "write", "覚えておく。args: text, tags(省略可)", remember, lambda a: "記憶に追加します", need("text")),
        Tool("write_file", "write", "新しいファイルを作る。上書きは overwrite=true（承認が要る）。args: path, content, overwrite", write_file,
             lambda a: f"ファイル「{a.get('path')}」を{'上書き' if a.get('overwrite') else '作成'}します", need("path", "content"),
             always_approve=False),
        Tool("delete_file", "irreversible", "ファイルを削除する（退避される）。args: path", delete_file, lambda a: f"ファイル「{a.get('path')}」を削除します", need("path")),
        Tool("fetch_url", "read", "許可したサイトのページを読む。args: url", fetch_url, lambda a: f"{a.get('url')} を読みます", need("url"), external=True),
        Tool("notify_owner", "send", "持ち主にだけ連絡する。args: text, title(省略可)", notify_owner, lambda a: "持ち主に知らせます", need("text")),
    ]
    return {t.name: t for t in tools}


def needs_approval(tool: Tool, args: dict, tainted: bool) -> tuple[bool, str]:
    """承認が要るか、と、その理由。迷うときは承認を求める側に倒す。"""
    if tool.always_approve:
        return True, "この道具は、毎回確認する決まりです"
    if tool.risk == "irreversible":
        return True, "取り消しにくい操作のため"
    if tool.name == "write_file" and args.get("overwrite"):
        return True, "既存の内容が置き換わるため"
    if tainted and tool.risk in ("write", "send"):
        return True, "読んだ文章に命令らしい文面があったため、すべての変更を確認しています"
    return False, ""
