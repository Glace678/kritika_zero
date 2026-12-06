@echo off
rem Rotate oversized server log so logs\server.log never grows unbounded.
cd /d "%~dp0"
if not exist logs mkdir logs
if not exist logs\archive mkdir logs\archive
if not exist logs\server.log goto :eof
for %%A in (logs\server.log) do set SZ=%%~zA
if %SZ% LSS 52428800 goto :eof
for /f "tokens=2 delims==" %%D in ('wmic os get localdatetime /value') do set DT=%%D
set TS=%DT:~0,8%-%DT:~8,6%
move /y logs\server.log "logs\archive\server-%TS%.log" >nul
echo rotated to logs\archive\server-%TS%.log