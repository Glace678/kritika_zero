@echo off
setlocal
cd /d "%~dp0" || exit /b 1
powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "%~dp0tools\rotate-local-log.ps1" %*
exit /b %ERRORLEVEL%
