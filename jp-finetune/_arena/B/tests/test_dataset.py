import json

from jpft import dataset as ds


def enc(texts):  # 1 char = 1 token
    return [[ord(c) for c in t] for t in texts]


def test_chunk_bounds_and_overlap():
    text = "".join(f"文{i:03d}です。" for i in range(60))  # 7 chars/sentence
    chunks = ds.chunk_text(text, enc, 50, 14)
    assert len(chunks) > 3
    assert all(0 < len(c) <= 50 for c in chunks)
    # consecutive chunks share overlap
    assert chunks[0][-14:] == chunks[1][:14]
    covered = "".join(chr(t) for t in chunks[0])
    assert covered.startswith("文000です。")


def test_chunk_long_sentence_hard_split():
    chunks = ds.chunk_text("あ" * 130, enc, 50, 5)
    assert [len(c) for c in chunks] == [50, 50, 30]


def test_chunk_empty():
    assert ds.chunk_text("", enc, 50, 5) == []


def test_dedupe_and_split():
    c = [[1, 2], [3, 4], [1, 2], [5, 6]]
    assert ds.dedupe(c) == [[1, 2], [3, 4], [5, 6]]
    many = [[i, i + 1] for i in range(100)]
    tr, va = ds.split_train_val(many, 0.1, 1, 64)
    assert len(va) == 10 and len(tr) == 90
    assert ds.split_train_val(many, 0.1, 1, 64) == (tr, va)  # deterministic
    tr, va = ds.split_train_val(many, 0.5, 1, 7)
    assert len(va) == 7
    assert ds.split_train_val([[1, 2]], 0.1, 1, 8) == ([[1, 2]], [])
    assert len(ds.split_train_val([[1, 2], [3, 4]], 0.01, 1, 8)[1]) == 1


def test_instruction_formats(tmp_path):
    f = tmp_path / "i.jsonl"
    rows = [
        {"instruction": "要約して", "input": "本文", "output": "要約"},
        {"prompt": "こんにちは", "response": "どうも"},
        {"messages": [{"role": "user", "content": "a"}, {"role": "assistant", "content": "b"}]},
        {"bogus": 1},
    ]
    f.write_text("\n".join(json.dumps(r, ensure_ascii=False) for r in rows) + "\nnot json\n", encoding="utf-8")
    texts = ds.load_instruction_texts(f)
    assert len(texts) == 3
    assert "### 指示:\n要約して\n\n本文" in texts[0]
    assert ds.load_instruction_texts(f, lambda m: "|".join(x["content"] for x in m))[2] == "a|b"


def test_mix():
    train = [[i, i] for i in range(10)]
    mixed = ds.mix_instructions(train, ["ああああ"] * 5, enc, 0.2, 3, 0)
    assert len(mixed) == 12
    assert all(len(x) <= 3 for x in mixed if x not in train)
    assert ds.mix_instructions(train, [], enc, 0.2, 3, 0) == train
