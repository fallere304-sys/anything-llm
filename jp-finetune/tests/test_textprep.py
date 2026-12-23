import zipfile

from jpft import textprep as tp

AOZORA = """吾輩は猫である
夏目漱石

-------------------------------------------------------
【テキスト中に現れる記号について】

《》：ルビ
-------------------------------------------------------

［＃ここから２字下げ］
吾輩《わがはい》は｜猫《ねこ》である。※［＃「ほめる」、U+XXXX］名前はまだ無い。［＃「無い」に傍点］
""" + ("本文。\n" * 40) + """
底本：「吾輩は猫である」岩波文庫
入力：誰か
"""


def test_strip_aozora():
    out = tp.normalize_text(tp.strip_aozora(AOZORA))
    assert "吾輩は猫である。名前はまだ無い。" in out
    for bad in ("《", "》", "［＃", "テキスト中に現れる記号", "底本", "｜"):
        assert bad not in out


def test_decode_variants():
    s = "日本語のテスト。吾輩は猫である。"
    assert tp.decode_bytes(s.encode("utf-8")) == s
    assert tp.decode_bytes(s.encode("utf-8-sig")) == s
    assert tp.decode_bytes(s.encode("cp932")) == s
    assert tp.decode_bytes(s.encode("shift_jis")) == s
    assert tp.decode_bytes(s.encode("euc_jp")) == s
    assert tp.decode_bytes(s.encode("utf-16")) == s


def test_normalize():
    out = tp.normalize_text("ＡＢＣ１２３ ｶﾀｶﾅ\r\n　　行頭\n\n\n\n次…")
    assert out == "ABC123 カタカナ\n行頭\n\n次…"


def test_epub_ruby_dropped(tmp_path):
    p = tmp_path / "a.epub"
    with zipfile.ZipFile(p, "w") as z:
        z.writestr("META-INF/container.xml",
                   '<container><rootfiles><rootfile full-path="OEBPS/c.opf"/></rootfiles></container>')
        z.writestr("OEBPS/c.opf",
                   '<package xmlns="http://www.idpf.org/2007/opf"><manifest><item id="b" href="b.xhtml"/>'
                   '<item id="a" href="a.xhtml"/></manifest><spine><itemref idref="a"/><itemref idref="b"/></spine></package>')
        z.writestr("OEBPS/a.xhtml", "<html><body><p><ruby>吾輩<rp>(</rp><rt>わがはい</rt><rp>)</rp></ruby>は猫</p></body></html>")
        z.writestr("OEBPS/b.xhtml", "<html><body><p>二章</p></body></html>")
    out = tp.read_novel(p)
    assert out.replace("\n", "") == "吾輩は猫二章"


def test_collect_and_read(tmp_path):
    (tmp_path / "sub").mkdir()
    (tmp_path / "sub" / "a.txt").write_bytes("あ。".encode("cp932"))
    (tmp_path / "x.png").write_bytes(b"")
    files = tp.collect_files([str(tmp_path)])
    assert [f.name for f in files] == ["a.txt"]
    assert tp.read_novel(files[0]) == "あ。"
