@echo off
setlocal
powershell -ExecutionPolicy Bypass -File "%~dp0restore-network.ps1"
pause
endlocal
