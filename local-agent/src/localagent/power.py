"""PCが眠らないようにする。常時稼働の弱点（電源・スリープ）への備え。Windows以外では何もしない。"""

from __future__ import annotations

import sys

ES_CONTINUOUS = 0x80000000
ES_SYSTEM_REQUIRED = 0x00000001


def keep_awake() -> bool:
    """実行中はスリープさせない。成功したらTrue。停電には効かない（UPSかノートのバッテリーが要る）。"""
    if sys.platform != "win32":
        return False
    try:
        import ctypes
        return bool(ctypes.windll.kernel32.SetThreadExecutionState(ES_CONTINUOUS | ES_SYSTEM_REQUIRED))
    except Exception:
        return False
