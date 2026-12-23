# Local Windows build (same steps as ci/build-windows.yml). Run from the jp-finetune directory in PowerShell.
python -m pip install pyinstaller
python scripts/fetch_vendor.py            # or: pwsh ci/fetch_llama_cpp.ps1  (gh-based alternative)
pwsh ci/prepare_runtime.ps1               # embeddable Python + pip -> build\python
pyinstaller packaging/jpfinetune.spec --noconfirm
& "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe" /DAppVersion=0.1.0 packaging\installer.iss
