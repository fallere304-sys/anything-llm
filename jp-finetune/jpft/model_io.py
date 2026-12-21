"""GGUF loading through transformers and tokenization helpers (imports torch lazily)."""
from __future__ import annotations

from pathlib import Path
from typing import Any


def pick_device(pref: str = "auto") -> str:
    import torch

    if pref == "cpu":
        return "cpu"
    if pref == "cuda" or pref == "auto":
        return "cuda" if torch.cuda.is_available() else "cpu"
    return "cpu"


def load_tokenizer(gguf_path: str | Path) -> Any:
    from transformers import AutoTokenizer

    p = Path(gguf_path)
    return AutoTokenizer.from_pretrained(str(p.parent), gguf_file=p.name)


def load_model(gguf_path: str | Path, device: str) -> Any:
    """Load (dequantize) a GGUF into fp16 on CUDA or fp32 on CPU; returns the model on ``device``."""
    import torch
    from transformers import AutoModelForCausalLM

    p = Path(gguf_path)
    dtype = torch.float16 if device == "cuda" else torch.float32
    try:
        model = AutoModelForCausalLM.from_pretrained(str(p.parent), gguf_file=p.name, dtype=dtype)
    except TypeError:  # older transformers
        model = AutoModelForCausalLM.from_pretrained(str(p.parent), gguf_file=p.name, torch_dtype=dtype)
    return model.to(device)


def encode_chunk(tok: Any, text: str, max_len: int) -> list[int]:
    """Token ids for one training chunk: text + EOS, truncated to max_len."""
    ids = tok(text, add_special_tokens=False)["input_ids"]
    if tok.eos_token_id is not None:
        ids = ids + [tok.eos_token_id]
    return ids[:max_len]


def instruct_renderer(tok: Any):
    """Return a (user, assistant) -> text function using the chat template when available."""
    def render(user: str, assistant: str) -> str:
        if getattr(tok, "chat_template", None):
            try:
                return tok.apply_chat_template(
                    [{"role": "user", "content": user}, {"role": "assistant", "content": assistant}],
                    tokenize=False)
            except Exception:
                pass
        return f"### 指示\n{user}\n\n### 応答\n{assistant}"
    return render


def count_tokens_fn(tok: Any):
    return lambda s: len(tok(s, add_special_tokens=False)["input_ids"])
