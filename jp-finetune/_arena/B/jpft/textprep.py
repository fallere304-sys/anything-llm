"""Japanese text loading and cleaning: encodings, Aozora notation, EPUB, normalisation."""
from __future__ import annotations

import re
import unicodedata
import zipfile
from html.parser import HTMLParser
from pathlib import Path, PurePosixPath

TEXT_EXTS = {".txt", ".text"}
EPUB_EXTS = {".epub"}


def decode_bytes(data: bytes) -> str:
    """Decode bytes trying UTF-8(BOM), UTF-16(BOM), CP932 then a detector."""
    if data.startswith(b"\xef\xbb\xbf"):
        return data[3:].decode("utf-8", errors="replace")
    if data.startswith((b"\xff\xfe", b"\xfe\xff")):
        return data.decode("utf-16", errors="replace")
    for enc in ("utf-8", "cp932"):
        try:
            return data.decode(enc)
        except UnicodeDecodeError:
            pass
    try:  # optional dependency
        from charset_normalizer import from_bytes

        best = from_bytes(data).best()
        if best is not None:
            return str(best)
    except Exception:
        pass
    return data.decode("cp932", errors="replace")


_RE_HEADER = re.compile(r"-{20,}\n【テキスト中に現れる記号について】.*?-{20,}\n", re.S)
_RE_FOOTER = re.compile(r"\n(?:底本：|底本:).*\Z", re.S)
_RE_RUBY_BAR = re.compile(r"｜")
_RE_RUBY = re.compile(r"《[^《》\n]*》")
_RE_NOTE = re.compile(r"(?:※)?［＃[^］\n]*］")
_RE_HTML_RUBY_RT = re.compile(r"<rt>.*?</rt>|<rp>.*?</rp>", re.S)


def strip_aozora(text: str) -> str:
    """Remove Aozora Bunko ruby (《》｜), ［＃…］ annotations, header and colophon."""
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = _RE_HEADER.sub("", text, count=1)
    text = _RE_FOOTER.sub("\n", text, count=1)
    text = _RE_RUBY_BAR.sub("", text)
    text = _RE_RUBY.sub("", text)
    text = _RE_NOTE.sub("", text)
    return text


def _is_fullwidth_alnum(ch: str) -> bool:
    o = ord(ch)
    return 0xFF10 <= o <= 0xFF19 or 0xFF21 <= o <= 0xFF3A or 0xFF41 <= o <= 0xFF5A


def _is_halfwidth_kana(ch: str) -> bool:
    return 0xFF61 <= ord(ch) <= 0xFF9F


_RE_CTRL = re.compile(r"[\x00-\x08\x0b\x0c\x0e-\x1f\x7f\u200b\ufeff]")


def normalize_text(text: str) -> str:
    """Light normalisation that keeps Japanese punctuation intact.

    Half-width kana and full-width alphanumerics are folded (NFKC); everything
    else (e.g. ！？「」) is left alone. Collapses blank lines and trailing spaces.
    """
    text = text.replace("\r\n", "\n").replace("\r", "\n")
    text = _RE_CTRL.sub("", text)
    if any(_is_halfwidth_kana(c) or _is_fullwidth_alnum(c) for c in text):
        text = "".join(
            unicodedata.normalize("NFKC", c) if (_is_halfwidth_kana(c) or _is_fullwidth_alnum(c)) else c
            for c in text
        )
        text = unicodedata.normalize("NFC", text)  # recombine kana + dakuten
    text = re.sub(r"[ \t\u3000]+\n", "\n", text)
    text = re.sub(r"\n{3,}", "\n\n", text)
    return text.strip()


class _EpubText(HTMLParser):
    BLOCK = {"p", "div", "br", "h1", "h2", "h3", "h4", "li", "tr"}

    def __init__(self) -> None:
        super().__init__()
        self.parts: list[str] = []
        self._skip = 0

    def handle_starttag(self, tag, attrs):  # noqa: D401
        if tag in ("rt", "rp", "script", "style"):
            self._skip += 1
        elif tag in self.BLOCK:
            self.parts.append("\n")

    def handle_endtag(self, tag):
        if tag in ("rt", "rp", "script", "style"):
            self._skip = max(0, self._skip - 1)
        elif tag in self.BLOCK:
            self.parts.append("\n")

    def handle_data(self, data):
        if not self._skip:
            self.parts.append(data)


def read_epub(path: str | Path) -> str:
    """Extract plain text from an EPUB (ruby <rt> dropped), in spine order when possible."""
    with zipfile.ZipFile(path) as zf:
        names = zf.namelist()
        ordered: list[str] = []
        opf = next((n for n in names if n.lower().endswith(".opf")), None)
        if opf:
            raw = zf.read(opf).decode("utf-8", errors="replace")
            manifest = dict(re.findall(r'<item[^>]*?id="([^"]+)"[^>]*?href="([^"]+)"', raw))
            manifest.update({i: h for h, i in re.findall(r'<item[^>]*?href="([^"]+)"[^>]*?id="([^"]+)"', raw)})
            base = PurePosixPath(opf).parent
            for idref in re.findall(r'<itemref[^>]*?idref="([^"]+)"', raw):
                href = manifest.get(idref)
                if href:
                    full = str(base / href) if str(base) != "." else href
                    if full in names:
                        ordered.append(full)
        if not ordered:
            ordered = sorted(n for n in names if n.lower().endswith((".xhtml", ".html", ".htm")))
        out: list[str] = []
        for n in ordered:
            parser = _EpubText()
            parser.feed(decode_bytes(zf.read(n)))
            out.append("".join(parser.parts))
    return "\n\n".join(out)


def load_document(path: str | Path) -> str:
    """Load one file as cleaned plain text (format chosen by extension)."""
    p = Path(path)
    if p.suffix.lower() in EPUB_EXTS:
        text = read_epub(p)
    else:
        text = decode_bytes(p.read_bytes())
    return normalize_text(strip_aozora(text))


def collect_files(paths: list[str]) -> list[Path]:
    """Expand files/folders (recursively) into a sorted unique list of readable novels."""
    found: dict[str, Path] = {}
    for raw in paths:
        p = Path(raw)
        cands = [p] if p.is_file() else sorted(p.rglob("*")) if p.is_dir() else []
        for c in cands:
            if c.is_file() and c.suffix.lower() in TEXT_EXTS | EPUB_EXTS:
                found[str(c.resolve())] = c
    return [found[k] for k in sorted(found)]
