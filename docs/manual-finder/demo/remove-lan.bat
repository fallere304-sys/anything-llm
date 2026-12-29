@echo off
net session >nul 2>&1 || (echo このファイルを右クリックして「管理者として実行」してください。& pause & exit /b 1)
netsh advfirewall firewall delete rule name="ManualFinderDemo"
pause
