@echo off
cd /d "%~dp0"
powershell -NoProfile -File "%~dp0server-source\manage-server.ps1" Start -Eco
exit /b %errorlevel%
