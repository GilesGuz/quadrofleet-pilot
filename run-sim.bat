@echo off
setlocal
rem Starts the QuadroFleet aircraft-in-the-loop simulator in this console window.
rem Usage: run-sim.bat [simulator options], for example: run-sim.bat --no-video
cd /d "%~dp0"
call "%~dp0gradlew.bat" -q :app:simLauncher
if errorlevel 1 goto failed
call "%~dp0app\build\sim\run-sim.bat" %*
exit /b %ERRORLEVEL%

:failed
echo.
echo Building the simulator failed. Try: gradlew.bat :app:compileJava
pause
exit /b 1
