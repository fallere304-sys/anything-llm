@echo off
net session >nul 2>&1 || (echo このファイルを右クリックして「管理者として実行」してください。& pause & exit /b 1)
netsh advfirewall firewall delete rule name=all program="%~dp0manualfinder.exe" >nul
netsh advfirewall firewall add rule name="ManualFinderDemo" dir=in action=allow program="%~dp0manualfinder.exe" protocol=TCP localport=8765 remoteip=localsubnet profile=domain,private
pause
