"""自己診断。読むだけで、何も変えない。調べられない項目は「？」とし、推測で安心させない。"""

from __future__ import annotations

import os
import shutil
import sys
import urllib.parse
import urllib.request
from pathlib import Path

from .config import Config
from .llm import LOOPBACK
from .power import keep_awake


def ram_bytes() -> int | None:
    try:
        if sys.platform == "win32":
            import ctypes

            class MS(ctypes.Structure):
                _fields_ = [("l", ctypes.c_ulong), ("load", ctypes.c_ulong), ("total", ctypes.c_ulonglong), ("avail", ctypes.c_ulonglong),
                            ("pt", ctypes.c_ulonglong), ("pa", ctypes.c_ulonglong), ("vt", ctypes.c_ulonglong), ("va", ctypes.c_ulonglong), ("ve", ctypes.c_ulonglong)]
            ms = MS()
            ms.l = ctypes.sizeof(MS)
            ctypes.windll.kernel32.GlobalMemoryStatusEx(ctypes.byref(ms))
            return int(ms.total)
        for line in Path("/proc/meminfo").read_text().splitlines():
            if line.startswith("MemTotal:"):
                return int(line.split()[1]) * 1024
    except Exception:
        return None
    return None


def run(cfg: Config, model_path: str | None = None) -> list[tuple[str, str, str]]:
    """（状態, 項目, やること）の一覧。状態は OK / 要対応 / ?"""
    out: list[tuple[str, str, str]] = []
    out.append(("OK" if sys.version_info >= (3, 10) else "要対応", f"Python {sys.version.split()[0]}", "3.10以上を入れてください" if sys.version_info < (3, 10) else ""))
    try:
        cfg.ensure_dirs()
        probe = cfg.workspace / ".probe"
        probe.write_text("x")
        probe.unlink()
        out.append(("OK", "作業場所に書ける", ""))
    except Exception as e:
        out.append(("要対応", "作業場所に書けない", f"{cfg.workspace} の権限を確認: {e}"))
    free = shutil.disk_usage(cfg.workspace if cfg.workspace.exists() else Path(".")).free
    out.append(("OK" if free > 5 * 2**30 else "要対応", f"空き容量 {free / 2**30:.0f}GB", "記録用に5GB以上の空きを" if free <= 5 * 2**30 else ""))
    ram = ram_bytes()
    if model_path and Path(model_path).is_file():
        size = Path(model_path).stat().st_size
        if ram is None:
            out.append(("?", f"モデル {size / 2**30:.1f}GB", "メモリ容量を調べられませんでした"))
        elif size < ram * 0.7:
            out.append(("OK", f"モデル {size / 2**30:.1f}GB はメモリ {ram / 2**30:.0f}GB に収まる見込み", ""))
        else:
            out.append(("OK", f"モデル {size / 2**30:.1f}GB はメモリ {ram / 2**30:.0f}GB を超える → SSDから読みながら動く（遅い）",
                        "SSDはNVMeを推奨。--no-mmap や --mlock は付けない。実測は `localagent bench`"))
    else:
        out.append(("?", "モデルファイル", "未指定、または見つかりません（--model で指定）"))
    host = urllib.parse.urlparse(cfg.llm_url).hostname
    if host not in LOOPBACK and not cfg.allow_remote_llm:
        out.append(("要対応", f"LLMの宛先 {host} は自分のPCではない", "自分のPCの llama-server に向けてください"))
    else:
        try:
            urllib.request.urlopen(cfg.llm_url.rstrip("/") + "/health", timeout=5).close()
            out.append(("OK", "llama-server に接続できた", ""))
        except Exception:
            out.append(("?", "llama-server に接続できない", "起動中（モデル読み込みは数分かかることがある）か、未起動です。scripts/start-llama.ps1"))
    out.append(("OK" if sys.platform != "win32" or keep_awake() else "要対応", "スリープ防止", "Windowsの電源設定で『スリープしない』にしてください" if sys.platform == "win32" else "Windows以外では不要"))
    out.append(("?" if not os.environ.get("LOCALAGENT_SECRET_PROBE") else "OK", "鍵の登録", "必要な鍵は環境変数 LOCALAGENT_SECRET_<名前> に入れる（依頼文には書かない）"))
    return out
