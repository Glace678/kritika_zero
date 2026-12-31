@echo off
setlocal DisableDelayedExpansion
cd /d "%~dp0" || exit /b 1
if not [%1]==[] (
  echo rotate-logs.cmd does not accept arguments. Run tools\rotate-local-log.ps1 directly for custom options.
  exit /b 2
)
powershell.exe -NoProfile -NonInteractive -ExecutionPolicy Bypass -File "%~dp0tools\rotate-local-log.ps1"
exit /b %ERRORLEVEL%
