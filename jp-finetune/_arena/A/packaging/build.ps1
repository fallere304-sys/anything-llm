# Local Windows build (same steps as ci/build-windows.yml). Run from the project root in PowerShell.
python -m pip install pyinstaller
python scripts/fetch_vendor.py
New-Item -ItemType Directory -Force build\python | Out-Null
Invoke-WebRequest https://www.python.org/ftp/python/3.11.9/python-3.11.9-embed-amd64.zip -OutFile build\embed.zip
Expand-Archive build\embed.zip -DestinationPath build\python -Force
Invoke-WebRequest https://bootstrap.pypa.io/get-pip.py -OutFile build\python\get-pip.py
pyinstaller packaging/jpfinetune.spec --noconfirm
& "${env:ProgramFiles(x86)}\Inno Setup 6\ISCC.exe" /DAppVersion=0.1.0 packaging\installer.iss
