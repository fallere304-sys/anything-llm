# -*- mode: python ; coding: utf-8 -*-
# Build: pyinstaller packaging/jpfinetune.spec --noconfirm   (run from the project root)
# The exe is only the GUI launcher (stdlib + tkinter). torch/transformers are NOT bundled:
# they are installed on first run into %LOCALAPPDATA%\JPFinetune\runtime.
from pathlib import Path

root = Path(SPECPATH).parent
src_files = [(str(p), "app_src/jpft") for p in (root / "jpft").glob("*.py")]
src_files.append((str(root / "requirements-runtime.txt"), "app_src"))

a = Analysis(
    [str(root / "run_gui.py")],
    pathex=[str(root)],
    datas=src_files,
    hiddenimports=[],
    excludes=["torch", "numpy", "transformers", "peft", "gguf", "pytest", "scipy", "pandas", "matplotlib"],
    noarchive=False,
)
pyz = PYZ(a.pure)
exe = EXE(pyz, a.scripts, [], exclude_binaries=True, name="JP-Finetune", console=False, icon=None)
coll = COLLECT(exe, a.binaries, a.datas, name="JP-Finetune")
