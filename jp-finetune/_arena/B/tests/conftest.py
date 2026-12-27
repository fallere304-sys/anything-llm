import os
import sys
from pathlib import Path

import pytest

sys.path.insert(0, str(Path(__file__).resolve().parent.parent))

SCRATCH = Path(os.environ.get("JPFT_TEST_SCRATCH", "/tmp/claude-0/s/355886317461/scratchpad/ft"))
GGUF = Path(os.environ.get("JPFT_TEST_GGUF", SCRATCH / "q.gguf"))
LLAMA = Path(os.environ.get("JPFT_LLAMACPP", SCRATCH / "lc"))


@pytest.fixture(scope="session")
def e2e_assets():
    if not GGUF.is_file() or not (LLAMA / "convert_lora_to_gguf.py").is_file():
        pytest.skip("test GGUF / llama.cpp not available")
    pytest.importorskip("torch")
    pytest.importorskip("transformers")
    pytest.importorskip("peft")
    return GGUF, LLAMA
