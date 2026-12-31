@echo off
setlocal
cd /d "%~dp0" || exit /b 1
powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "%~dp0server-source\manage-server.ps1" Start -Eco
exit /b %errorlevel%
