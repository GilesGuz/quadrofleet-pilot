@echo off
setlocal
rem Runs Betaflight SITL in WSL for the simulator. Leave this window open. See BETAFLIGHT.md.
rem run-betaflight.bat --reset   forgets Configurator changes and reapplies your diff
wsl --cd "%~dp0." bash betaflight/run-sitl.sh %*
if errorlevel 1 (
  echo.
  echo Betaflight SITL stopped with an error. See BETAFLIGHT.md, Troubleshooting.
  pause
)
