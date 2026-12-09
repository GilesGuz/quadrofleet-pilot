@echo off
setlocal
rem One-time setup: builds Betaflight SITL inside WSL Ubuntu. See BETAFLIGHT.md.
rem Optional: setup-betaflight.bat 2026.12.1   (Betaflight version to build)
wsl --cd "%~dp0." bash betaflight/setup-sitl.sh %*
echo.
pause
