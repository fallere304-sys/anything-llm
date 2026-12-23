"""Text reading and cleaning: encoding detection, aozora/ruby stripping, epub, normalization (stdlib only)."""
from __future__ import annotations

import re
import unicodedata
import zipfile
from html.parser import HTMLParser
from pathlib import Path, PurePosixPath
from xml.etree import ElementTree as ET

TEXT_EXTS = {".txt", ".text", ".epub"}


def decode_bytes(data: bytes) -> str:
    """Decode bytes trying BOMs, UTF-8, then CP932 (superset of Shift_JIS), EUC-JP, UTF-16, finally charset_normalizer."""
    if data.startswith(b"\xef\xbb\xbf"):
        return data[3:].decode("utf-8", errors="replace")
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16", errors="replace")
    for enc in ("utf-8", "cp932", "euc_jp"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            continue
    try:  # last resort: statistical detector (optional dependency, listed in requirements-runtime.txt)
        from charset_normalizer import from_bytes

        best = from_bytes(data).best()
        if best is not None:
            return str(best)
    except Exception:
        pass
    return data.decode("cp932", errors="replace")


_HEADER_RULE = re.compile(r"-{20,}")
_RUBY = re.compile(r"《[^《》\n]*》")
_RUBY_MARK = re.compile(r"｜")
_ANNOT = re.compile(r"［＃[^］\n]*］")
_GAIJI = re.compile(r"※(?=［＃)")
_FOOTER = re.compile(r"^(底本[：:]|入力[：:]|校正[：:]|青空文庫作成ファイル)", re.M)


def strip_aozora(text: str) -> str:
    """Remove aozora-bunko notation: header legend block, ruby, input notes, footer."""
    lines = text.splitlines()
    # Legend block: two long dashed rules containing 【テキスト中に現れる記号について】
    rules = [i for i, ln in enumerate(lines[:80]) if _HEADER_RULE.fullmatch(ln.strip())]
    if len(rules) >= 2 and any("テキスト中に現れる記号" in ln for ln in lines[rules[0]:rules[1]]):
        lines = lines[:rules[0]] + lines[rules[1] + 1:]
    text = "\n".join(lines)
    m = _FOOTER.search(text)
    if m and m.start() > len(text) * 0.5:
        text = text[:m.start()]
    text = _GAIJI.sub("", text)
    text = _ANNOT.sub("", text)
    text = _RUBY.sub("", text)
    text = _RUBY_MARK.sub("", text)
    return text


_FW_ASCII = {c: c - 0xFEE0 for c in range(0xFF01, 0xFF5F) if chr(c).isalnum()}
_CTRL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f\u200b-\u200d\ufeff]")


def normalize_text(text: str) -> str:
    """NFC, full-width alnum -> ASCII, half-width kana -> full-width, tidy whitespace."""
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = unicodedata.normalize("NFC", text)
    text = text.translate(_FW_ASCII)
    text = "".join(unicodedata.normalize("NFKC", ch) if "\uff61" <= ch <= "\uff9f" else ch for ch in text)
    text = _CTRL.sub("", text)
    text = "\n".join(ln.strip(" \t　") for ln in text.split("\n"))
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


class _HtmlText(HTMLParser):
    SKIP = {"rt", "rp", "script", "style", "head"}
    BLOCK = {"p", "div", "br", "h1", "h2", "h3", "h4", "li", "section"}

    def __init__(self) -> None:
        super().__init__()
        self.parts: list[str] = []
        self._skip = 0

    def handle_starttag(self, tag: str, attrs: list) -> None:
        if tag in self.SKIP:
            self._skip += 1
        elif tag in self.BLOCK:
            self.parts.append("\n")

    def handle_endtag(self, tag: str) -> None:
        if tag in self.SKIP:
            self._skip = max(0, self._skip - 1)
        elif tag in self.BLOCK:
            self.parts.append("\n")

    def handle_data(self, data: str) -> None:
        if not self._skip:
            self.parts.append(data)


def read_epub(path: Path) -> str:
    """Extract text from an EPUB following the OPF spine; ruby <rt>/<rp> are dropped."""
    with zipfile.ZipFile(path) as z:
        names = z.namelist()
        order: list[str] = []
        try:
            container = ET.fromstring(z.read("META-INF/container.xml"))
            opf_path = next(e.get("full-path") for e in container.iter() if e.tag.endswith("rootfile"))
            opf = ET.fromstring(z.read(opf_path))
            base = PurePosixPath(opf_path).parent
            manifest = {e.get("id"): e.get("href") for e in opf.iter() if e.tag.endswith("}item")}
            for e in opf.iter():
                if e.tag.endswith("itemref") and manifest.get(e.get("idref")):
                    order.append(str(base / manifest[e.get("idref")]).lstrip("./"))
        except (KeyError, StopIteration, ET.ParseError):
            order = []
        if not order:
            order = sorted(n for n in names if n.lower().endswith((".xhtml", ".html", ".htm")))
        chunks = []
        for n in order:
            if n not in names:
                continue
            p = _HtmlText()
            p.feed(decode_bytes(z.read(n)))
            chunks.append("".join(p.parts))
    return "\n\n".join(chunks)


def read_novel(path: str | Path) -> str:
    """Read one novel file (.txt/.epub) and return cleaned, normalized text."""
    path = Path(path)
    if path.suffix.lower() == ".epub":
        raw = read_epub(path)
    else:
        raw = strip_aozora(decode_bytes(path.read_bytes()))
    return normalize_text(raw)


def collect_files(paths: list[str]) -> list[Path]:
    """Expand files/folders (recursive) into a sorted list of supported text files."""
    out: list[Path] = []
    for p in map(Path, paths):
        if p.is_dir():
            out += [f for f in p.rglob("*") if f.is_file() and f.suffix.lower() in TEXT_EXTS]
        elif p.is_file():
            out.append(p)
    return sorted(dict.fromkeys(out))
