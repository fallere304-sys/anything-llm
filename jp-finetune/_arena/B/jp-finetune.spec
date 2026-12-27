# PyInstaller spec: builds the lightweight tkinter launcher (no torch inside).
# Heavy ML code runs in the bundled embeddable Python (see ci/prepare_runtime.ps1).
# Build: pyinstaller jp-finetune.spec --noconfirm
block_cipher = None

a = Analysis(
    ["run_gui.py"],
    pathex=["."],
    hiddenimports=["jpft.gui", "jpft.jobrunner", "jpft.config", "jpft.runtime", "jpft.worker"],
    excludes=["torch", "transformers", "peft", "numpy", "scipy", "pandas", "matplotlib", "PIL"],
    noarchive=False,
)
pyz = PYZ(a.pure)
exe = EXE(
    pyz,
    a.scripts,
    [],
    exclude_binaries=True,
    name="JP-Finetune",
    console=False,
    upx=False,
)
coll = COLLECT(exe, a.binaries, a.datas, name="JP-Finetune", upx=False)
