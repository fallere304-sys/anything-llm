# Fetch llama.cpp scripts + Windows binaries into vendor\llama.cpp inside the stage dir.
# Needs the GitHub CLI (preinstalled on windows-latest) and GH_TOKEN.
param([string]$Stage = "build\stage", [string]$Tag = "")
$ErrorActionPreference = "Stop"
if (-not $Tag) { $Tag = (gh release view --repo ggml-org/llama.cpp --json tagName -q .tagName) }
Write-Host "llama.cpp tag: $Tag"
$dest = Join-Path $Stage "vendor\llama.cpp"
New-Item -ItemType Directory -Force "$dest\bin" | Out-Null
# 1) conversion scripts (source archive)
$src = "build\llama-src.zip"
Invoke-WebRequest "https://github.com/ggml-org/llama.cpp/archive/refs/tags/$Tag.zip" -OutFile $src
Expand-Archive $src -DestinationPath "build\llama-src" -Force
$root = Get-ChildItem "build\llama-src" | Select-Object -First 1
Copy-Item "$($root.FullName)\convert_*.py" $dest
Copy-Item "$($root.FullName)\gguf-py" $dest -Recurse
if (Test-Path "$($root.FullName)\conversion") { Copy-Item "$($root.FullName)\conversion" $dest -Recurse }
Copy-Item "$($root.FullName)\LICENSE" $dest
# 2) prebuilt CPU binaries (llama-quantize.exe); asset naming differs across releases
$ok = $false
foreach ($pat in @("llama-*-bin-win-cpu-x64.zip", "llama-*-bin-win-avx2-x64.zip")) {
  gh release download $Tag --repo ggml-org/llama.cpp --pattern $pat --dir build --clobber 2>$null
  $z = Get-ChildItem build -Filter $pat.Replace("*", "*") -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($z) { Expand-Archive $z.FullName -DestinationPath "$dest\bin" -Force; $ok = $true; break }
}
if (-not $ok -or -not (Test-Path "$dest\bin\llama-quantize.exe")) { throw "llama-quantize.exe not found in release assets" }
