@echo off
setlocal

REM --- Check that Java is installed ---
where java >nul 2>nul
if errorlevel 1 (
  echo [ERROR] Java runtime not found.
  echo Please install JDK 17 or 21 and make sure "java.exe" is on PATH.
  pause
  exit /b 1
)

echo Starting QuadroFleet Operator...
"%~dp0gradlew.bat" :app:run

endlocal
pause
