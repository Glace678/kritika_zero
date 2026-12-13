@echo off
cd /d "%~dp0"
powershell -NoProfile -ExecutionPolicy Bypass -File "%~dp0server-source\manage-server.ps1" Start
exit /b %errorlevel%
