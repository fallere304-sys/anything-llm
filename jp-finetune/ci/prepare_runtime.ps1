# Build the embeddable Python 3.11 runtime shipped in the installer (torch is NOT installed here;
# the app's first run copies this to %LOCALAPPDATA%\JPFinetune\runtime and installs torch there).
# pip is installed NOW so the first run needs no get-pip/patching. The app source path is written
# by the app on every launch (Lib\site-packages\jpft_app.pth), so moving/reinstalling the app is safe.
# Run from the jp-finetune directory:  pwsh ci/prepare_runtime.ps1 [-Dest build\python]
param([string]$Dest = "build\python", [string]$PyVersion = "3.11.9")
$ErrorActionPreference = "Stop"
New-Item -ItemType Directory -Force "build" | Out-Null
if (Test-Path $Dest) { Remove-Item $Dest -Recurse -Force }
New-Item -ItemType Directory -Force $Dest | Out-Null
Invoke-WebRequest "https://www.python.org/ftp/python/$PyVersion/python-$PyVersion-embed-amd64.zip" -OutFile "build\python-embed.zip"
Expand-Archive "build\python-embed.zip" -DestinationPath $Dest -Force
# enable site (-> site-packages and *.pth files)
$pth = Get-ChildItem $Dest -Filter "python*._pth" | Select-Object -First 1
Set-Content -Path $pth.FullName -Encoding ASCII -Value @("$($pth.BaseName).zip", ".", "Lib\site-packages", "import site")
New-Item -ItemType Directory -Force (Join-Path $Dest "Lib\site-packages") | Out-Null
Invoke-WebRequest "https://bootstrap.pypa.io/get-pip.py" -OutFile "build\get-pip.py"
& (Join-Path $Dest "python.exe") "build\get-pip.py" --no-warn-script-location --no-cache-dir
if ($LASTEXITCODE -ne 0) { throw "get-pip failed" }
& (Join-Path $Dest "python.exe") -m pip --version
if ($LASTEXITCODE -ne 0) { throw "pip is not usable in the embeddable runtime" }
