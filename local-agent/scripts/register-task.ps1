# ログオン時に localagent を自動で起動する（Windows用。※実機では未確認）。
param([Parameter(Mandatory=$true)][string]$Config, [string]$Python = "python")
$src = Join-Path $PSScriptRoot "..\src"
$cmd = "cmd /c set PYTHONPATH=$src&& $Python -m localagent --config `"$Config`" run"
schtasks /Create /TN "localagent" /TR "$cmd" /SC ONLOGON /RL LIMITED /F
Write-Host "電源設定で『スリープしない』にしてください。停電には効きません。"
