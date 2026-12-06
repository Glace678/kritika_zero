@echo off
rem One-shot SDB import: builds data\jfzr.db catalog from the unpacked XML resource
rem (E:\疾风之刃\Resource\Common\Database). Exits automatically when done.
rem Run only when a fresh database is needed; never run it with the server online.
cd /d "%~dp0"
if not exist data mkdir data
if not exist logs mkdir logs
echo Importing SDB from ..\..\Resource ... (this may take a few minutes)
runtime\bin\java.exe -Dfile.encoding=UTF-8 --enable-native-access=ALL-UNNAMED -Djfzr.config=config.properties -Djfzr.resource.root=../../Resource -Djfzr.resourceRoot=../../Resource -cp "app/server.jar;app/lib/*" org.jfzr.Bootstrap --import-sdb
echo.
echo Import finished. Check logs\server.log for the table list.
pause
