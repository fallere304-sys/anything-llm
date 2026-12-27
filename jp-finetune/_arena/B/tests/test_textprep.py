import zipfile

from jpft import textprep as tp

AOZORA = (
    "吾輩は猫である\n夏目漱石\n\n-------------------------------------------------------\n"
    "【テキスト中に現れる記号について】\n\n《》：ルビ\n（例）吾輩《わがはい》\n"
    "-------------------------------------------------------\n\n"
    "［＃ここから２字下げ］\n吾輩《わがはい》は｜猫《ねこ》である。※［＃「口＋勞」、第3水準1-15-21］\n"
    "名前はまだ無い。\n\n\n\n底本：「吾輩は猫である」新潮文庫\n入力：誰か\n"
)


def test_strip_aozora():
    out = tp.normalize_text(tp.strip_aozora(AOZORA))
    assert "吾輩は猫である。" in out
    for bad in ("《", "》", "｜", "［＃", "底本", "テキスト中に現れる記号"):
        assert bad not in out
    assert "\n\n\n" not in out


def test_decode_encodings():
    s = "日本語のテスト。吾輩は猫である。"
    assert tp.decode_bytes(s.encode("utf-8")) == s
    assert tp.decode_bytes(s.encode("utf-8-sig")) == s
    assert tp.decode_bytes(s.encode("cp932")) == s
    assert tp.decode_bytes(s.encode("shift_jis")) == s
    assert tp.decode_bytes(s.encode("utf-16")) == s


def test_normalize_keeps_fullwidth_punct_folds_kana_and_alnum():
    out = tp.normalize_text("ｱｲｳ　ＡＢＣ１２３！？「」\r\n\r\n\r\n\r\nｶﾞ  \n")
    assert out == "アイウ　ABC123！？「」\n\nガ"


def test_load_document_and_collect(tmp_path):
    (tmp_path / "a.txt").write_bytes("吾輩《わがはい》は猫である。".encode("cp932"))
    (tmp_path / "sub").mkdir()
    (tmp_path / "sub" / "b.txt").write_text("名前はまだ無い。", encoding="utf-8")
    (tmp_path / "skip.md").write_text("x")
    files = tp.collect_files([str(tmp_path), str(tmp_path / "a.txt")])
    assert [f.name for f in files] == ["a.txt", "b.txt"]
    assert tp.load_document(files[0]) == "吾輩は猫である。"


def test_epub(tmp_path):
    p = tmp_path / "x.epub"
    with zipfile.ZipFile(p, "w") as z:
        z.writestr("OEBPS/content.opf",
                   '<package><manifest><item id="c2" href="b.xhtml"/><item id="c1" href="a.xhtml"/></manifest>'
                   '<spine><itemref idref="c1"/><itemref idref="c2"/></spine></package>')
        z.writestr("OEBPS/a.xhtml", "<html><body><p><ruby>吾輩<rp>(</rp><rt>わがはい</rt><rp>)</rp></ruby>は猫。</p></body></html>")
        z.writestr("OEBPS/b.xhtml", "<html><body><p>名前はまだ無い。</p></body></html>")
    text = tp.load_document(p)
    assert text.index("吾輩は猫。") < text.index("名前")
    assert "わがはい" not in text
