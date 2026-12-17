@echo off
setlocal
powershell -ExecutionPolicy Bypass -File "%~dp0launch-chrome-test.ps1" %*
endlocal
