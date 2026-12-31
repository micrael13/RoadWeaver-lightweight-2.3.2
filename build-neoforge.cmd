@echo off
cd /d "%~dp0"
call gradlew.bat --no-daemon clean :neoforge:build
echo.
if errorlevel 1 (echo BUILD FAILED) else (echo BUILD OK - jar is in neoforge\build\libs)
pause
