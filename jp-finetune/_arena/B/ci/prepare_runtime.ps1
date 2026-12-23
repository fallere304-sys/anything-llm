# Stage the embeddable Python runtime (torch is NOT installed here; first-run setup does it).
param([string]$Stage = "build\stage", [string]$PyVersion = "3.11.9")
$ErrorActionPreference = "Stop"
$rt = Join-Path $Stage "runtime"
New-Item -ItemType Directory -Force $rt | Out-Null
$zip = "build\python-embed.zip"
Invoke-WebRequest "https://www.python.org/ftp/python/$PyVersion/python-$PyVersion-embed-amd64.zip" -OutFile $zip
Expand-Archive $zip -DestinationPath $rt -Force
# enable site-packages + the app source dir (..\app relative to runtime\)
$pth = Get-ChildItem $rt -Filter "python*._pth" | Select-Object -First 1
$stem = $pth.BaseName
Set-Content -Path $pth.FullName -Encoding ASCII -Value @("$stem.zip", ".", "Lib\site-packages", "..\app", "import site")
New-Item -ItemType Directory -Force (Join-Path $rt "Lib\site-packages") | Out-Null
Invoke-WebRequest "https://bootstrap.pypa.io/get-pip.py" -OutFile (Join-Path $rt "get-pip.py")
& (Join-Path $rt "python.exe") (Join-Path $rt "get-pip.py") --no-warn-script-location
if ($LASTEXITCODE -ne 0) { throw "get-pip failed" }
Remove-Item (Join-Path $rt "get-pip.py")
