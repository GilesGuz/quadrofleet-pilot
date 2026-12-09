@echo off
setlocal
rem Starts the unmodified QuadroFleet station with control sent to the local simulator (127.0.0.1:2225).
cd /d "%~dp0"
call "%~dp0gradlew.bat" :app:runLoopback
if errorlevel 1 pause
