"""スキル（手順の文章）の取り込み。文章だけを読み、付属のコードは実行しない。疑わしいものは丸ごと断る（X6）。"""

from __future__ import annotations

from pathlib import Path

from . import untrusted
from .memory import _grams

TEXT_OK = {".md", ".txt"}
CODE_LIKE = {".py", ".ps1", ".bat", ".cmd", ".sh", ".js", ".ts", ".exe", ".dll", ".vbs", ".jar", ".msi", ".lnk"}


class SkillRejected(ValueError):
    pass


def load_skill(directory: Path) -> tuple[str, str]:
    """(名前, 本文)。コードらしいファイルが1つでもあれば、丸ごと断る。"""
    files = [p for p in directory.rglob("*") if p.is_file()]
    bad = [p.name for p in files if p.suffix.lower() in CODE_LIKE or p.suffix.lower() not in TEXT_OK]
    if bad:
        raise SkillRejected(f"文章以外のファイルが含まれています: {bad[:3]}")
    text = "\n\n".join(p.read_text(encoding="utf-8", errors="replace") for p in sorted(files))
    if untrusted.looks_like_injection(text):
        raise SkillRejected("命令を書き換えようとする文面が含まれています")
    return directory.name, text[:6000]


def match(skills_dir: Path, prompt: str, limit: int = 2) -> list[tuple[str, str]]:
    """依頼に近いスキルの本文を返す。断ったスキルは、黙って除く。"""
    if not skills_dir.is_dir():
        return []
    q, found = _grams(prompt), []
    for d in sorted(p for p in skills_dir.iterdir() if p.is_dir()):
        try:
            name, text = load_skill(d)
        except SkillRejected:
            continue
        score = len(q & _grams(name + text[:400])) / (len(q) or 1)
        if score > 0.05:
            found.append((score, name, text))
    return [(n, t) for _, n, t in sorted(found, reverse=True)[:limit]]
