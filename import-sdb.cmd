@echo off
setlocal DisableDelayedExpansion
rem Offline ONLY: build a fresh catalog at the configured db.path. Existing saves are never replaced.
cd /d "%~dp0" || exit /b 1
if not exist "server-source\build\server.jar" (
  echo Build the source server first: python server-source\build.py
  exit /b 1
)
if not exist "runtime\bin\java.exe" (
  echo Missing runtime\bin\java.exe
  exit /b 1
)
if not exist "server-source\logs" mkdir "server-source\logs"
"runtime\bin\java.exe" -Dfile.encoding=UTF-8 --enable-native-access=ALL-UNNAMED -Djfzr.config=config.properties -Djfzr.log.dir=server-source/logs -cp "server-source/build/server.jar;app/lib/*" org.jfzr.ServerEntry --import-sdb
set "RC=%ERRORLEVEL%"
if not "%RC%"=="0" echo SDB import failed. No existing save was replaced.
exit /b %RC%
