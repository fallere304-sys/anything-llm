import json

from jpft import dataset as ds

TEXT = "".join(f"これは第{i}の文です。" for i in range(200)) + "\n" + "".join(f"二段落目の{i}番です！" for i in range(50))


def count(s: str) -> int:
    return len(s)  # 1 char = 1 token for tests


def test_chunk_lengths_and_overlap():
    chunks = ds.chunk_text(TEXT, count, 100, 20)
    assert len(chunks) > 5
    assert all(0 < len(c) <= 100 for c in chunks)
    # overlap: end of a chunk reappears at the start of the next
    assert chunks[1][:5] in chunks[0]
    # coverage: every sentence appears somewhere
    joined = "".join(chunks)
    assert "これは第199の文です。" in joined and "二段落目の49番です！" in joined


def test_chunk_no_overlap_and_long_sentence():
    long = "あ" * 1000 + "。"
    chunks = ds.chunk_text(long, count, 100, 0)
    assert all(len(c) <= 100 for c in chunks)
    assert sum(len(c) for c in chunks) == 1001


def test_dedupe_and_split():
    cs = ["a b", "ab", "c", "d"]
    assert ds.dedupe(cs) == ["a b", "c", "d"]
    chunks = [f"c{i}" for i in range(100)]
    tr, va = ds.split_train_val(chunks, 0.1, seed=1)
    assert len(va) == 10 and len(tr) == 90 and not set(tr) & set(va)
    assert ds.split_train_val(chunks, 0.1, seed=1) == (tr, va)  # deterministic
    tr, va = ds.split_train_val(["x", "y"], 0.05)
    assert len(tr) == 1 and len(va) == 1
    assert ds.split_train_val(["x"], 0.5) == (["x"], [])


def test_instruct_loading_and_mixing(tmp_path):
    p = tmp_path / "i.jsonl"
    rows = [{"instruction": "挨拶して", "output": "こんにちは"},
            {"prompt": "P", "response": "R"},
            {"messages": [{"role": "user", "content": "Q"}, {"role": "assistant", "content": "A"}]},
            {"conversations": [{"from": "system", "value": "S"}, {"from": "human", "value": "SQ"},
                               {"from": "gpt", "value": "SA"}]},
            {"instruction": "空", "output": ""}]
    p.write_text("\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + "\nnot json\n", encoding="utf-8")
    items = ds.load_instruct_jsonl(p)
    assert len(items) == 4 and any("SQ" in i and "SA" in i and "S\n" not in i for i in items) and "挨拶して" in items[0]
    mixed = ds.mix_instructions(["t"] * 10, items, 0.2)
    assert len(mixed) == 12
    assert len(ds.mix_instructions(["t"] * 100, items, 0.2)) == 104
