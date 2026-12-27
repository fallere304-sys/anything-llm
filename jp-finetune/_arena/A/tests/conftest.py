import os
import sys
from pathlib import Path

import pytest

ROOT = Path(__file__).resolve().parent.parent
sys.path.insert(0, str(ROOT))

SCRATCH = Path("/tmp/claude-0/s/355886317461/scratchpad/ft")
GGUF = Path(os.environ.get("JPFT_TEST_GGUF", SCRATCH / "q.gguf"))
VENDOR = Path(os.environ.get("JPFT_VENDOR", SCRATCH / "lc"))

NOVEL = (
    "吾輩《わがはい》は猫である。名前はまだ無い。\n"
    "どこで生れたかとんと見当がつかぬ。何でも薄暗いじめじめした所でニャーニャー泣いていた事だけは記憶している。\n"
    "吾輩はここで始めて人間というものを見た。しかもあとで聞くとそれは書生という人間中で一番獰悪な種族であったそうだ。\n"
) * 6


@pytest.fixture
def model_env(monkeypatch):
    if not GGUF.is_file() or not (VENDOR / "convert_lora_to_gguf.py").is_file():
        pytest.skip("test GGUF / llama.cpp checkout not available (set JPFT_TEST_GGUF, JPFT_VENDOR)")
    monkeypatch.setenv("JPFT_VENDOR", str(VENDOR))
    return GGUF
