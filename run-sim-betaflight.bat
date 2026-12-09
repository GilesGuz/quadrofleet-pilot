@echo off
setlocal
rem Runs the simulator with Betaflight SITL flying the quad. Start run-betaflight.bat too (either order).
set BFHOST=127.0.0.1
set WSLMODE=nat
for /f "delims=" %%m in ('wsl -e sh -c "wslinfo --networking-mode 2>/dev/null || echo nat"') do set WSLMODE=%%m
if /i not "%WSLMODE%"=="mirrored" (
  for /f "tokens=1" %%i in ('wsl -e hostname -I') do set BFHOST=%%i
)
echo Betaflight SITL address: %BFHOST% (WSL networking: %WSLMODE%)
call "%~dp0run-sim.bat" --betaflight --bf-host %BFHOST% %*
