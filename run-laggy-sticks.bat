@echo off
setlocal
rem Practice for drone games: delays the radio like the LTE link would. Needs vJoy. See LAGGY-STICKS.md.
rem Usage: run-laggy-sticks.bat [preset 0-4, or a delay in ms]
cd /d "%~dp0"
call "%~dp0gradlew.bat" -q :app:simLauncher
if errorlevel 1 goto failed
call "%~dp0app\build\sim\laggy-sticks.bat" %*
pause
exit /b %ERRORLEVEL%

:failed
echo.
echo Building failed. Try: gradlew.bat :app:compileJava
pause
exit /b 1
