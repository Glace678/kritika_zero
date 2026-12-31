@echo off
setlocal EnableDelayedExpansion
cd /d "%~dp0" || exit /b 1
set "APP_ARGS="
:parse_args
if "%~1"=="" goto :args_done
set "ARG=%~1"
if "!ARG!"=="--schema-only" (
  set "APP_ARGS=!APP_ARGS! --schema-only"
) else if "!ARG!"=="--localize" (
  set "APP_ARGS=!APP_ARGS! --localize"
) else if "!ARG!"=="--relink" (
  set "APP_ARGS=!APP_ARGS! --relink"
) else (
  echo Unsupported argument. Allowed: --schema-only --localize --relink
  exit /b 2
)
shift
goto :parse_args
:args_done
if not exist "runtime\bin\java.exe" (
  echo Missing runtime\bin\java.exe
  call :maybe_pause
  exit /b 1
)
if not exist "server-source\logs" mkdir "server-source\logs"
if not exist "server-source\run" mkdir "server-source\run"
echo Starting Kritika Server (Win7 SP1/8/8.1/10/11 Zero-PowerShell G1GC Mode)...
set "NAV_OPT="
set "OBS_OPT="
if exist "data\water_zones_nav.json" set "NAV_OPT=-Djfzr.p9.physics=true -Djfzr.p9.waterNav=data/water_zones_nav.json"
if exist "data\stage_obstacles.json" set "OBS_OPT=-Djfzr.p9.physics=true -Djfzr.p9.obstacleCatalog=data/stage_obstacles.json"
"runtime\bin\java.exe" -XX:+UseG1GC -XX:MaxGCPauseMillis=10 -Xms48m -Xmx384m -XX:ActiveProcessorCount=4 -XX:MinHeapFreeRatio=10 -XX:MaxHeapFreeRatio=30 -Dio.netty.allocator.numHeapArenas=2 -Dio.netty.allocator.numDirectArenas=2 -Djfzr.p9.aoi=true %NAV_OPT% %OBS_OPT% -Dfile.encoding=UTF-8 --enable-native-access=ALL-UNNAMED -Djfzr.config=config.properties -Djfzr.log.dir=server-source/logs -Djfzr.control.file=server-source/run/control.json -cp "server-source/build/server.jar;app/lib/*" org.jfzr.Bootstrap%APP_ARGS%
set "rc=%errorlevel%"
if not "%rc%"=="0" (
  echo Server exited with code %rc%.
  call :maybe_pause
)
exit /b %rc%

:maybe_pause
if "%KRITIKA_NONINTERACTIVE%"=="1" goto :eof
if not defined SESSIONNAME goto :eof
if /i "%SESSIONNAME%"=="Services" goto :eof
pause
goto :eof
