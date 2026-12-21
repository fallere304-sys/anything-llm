# Fetch llama.cpp convert scripts + prebuilt Windows CPU binaries (llama-quantize.exe) into vendor\llama.cpp.
# Alternative to scripts/fetch_vendor.py; needs the GitHub CLI (preinstalled on windows-latest) and GH_TOKEN.
# Run from the jp-finetune directory:  pwsh ci/fetch_llama_cpp.ps1 [-Dest vendor\llama.cpp] [-Tag bXXXX]
param([string]$Dest = "vendor\llama.cpp", [string]$Tag = "")
$ErrorActionPreference = "Stop"
if (-not $Tag) { $Tag = (gh release view --repo ggml-org/llama.cpp --json tagName -q .tagName) }
Write-Host "llama.cpp tag: $Tag"
New-Item -ItemType Directory -Force "build" | Out-Null
if (Test-Path $Dest) { Remove-Item $Dest -Recurse -Force }
New-Item -ItemType Directory -Force "$Dest\bin" | Out-Null
# 1) conversion scripts (source archive)
Invoke-WebRequest "https://github.com/ggml-org/llama.cpp/archive/refs/tags/$Tag.zip" -OutFile "build\llama-src.zip"
if (Test-Path "build\llama-src") { Remove-Item "build\llama-src" -Recurse -Force }
Expand-Archive "build\llama-src.zip" -DestinationPath "build\llama-src" -Force
$root = Get-ChildItem "build\llama-src" | Select-Object -First 1
Copy-Item "$($root.FullName)\convert_*.py" $Dest
Copy-Item "$($root.FullName)\gguf-py" $Dest -Recurse
if (Test-Path "$($root.FullName)\conversion") { Copy-Item "$($root.FullName)\conversion" $Dest -Recurse }
Copy-Item "$($root.FullName)\LICENSE" $Dest
# 2) prebuilt CPU binaries; asset naming differs across releases (cpu-x64 first, avx2 as fallback)
$ok = $false
foreach ($pat in @("llama-*-bin-win-cpu-x64.zip", "llama-*-bin-win-avx2-x64.zip")) {
  gh release download $Tag --repo ggml-org/llama.cpp --pattern $pat --dir build --clobber 2>$null
  $z = Get-ChildItem build -Filter $pat -ErrorAction SilentlyContinue | Select-Object -First 1
  if ($z) { Expand-Archive $z.FullName -DestinationPath "$Dest\bin" -Force; $ok = $true; break }
}
if (-not $ok -or -not (Test-Path "$Dest\bin\llama-quantize.exe")) { throw "llama-quantize.exe not found in release assets" }
Set-Content "$Dest\TAG.txt" $Tag
