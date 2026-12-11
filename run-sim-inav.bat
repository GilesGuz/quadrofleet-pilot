@echo off
setlocal
rem Runs the simulator with INAV SITL flying the quad. Start INAV SITL first (see INAV.md), any order is fine.
rem If inav\my-inav-diff.txt exists (the quad's "diff all"), it is loaded into SITL at connect and SITL restarts.
rem Usage: run-sim-inav.bat [simulator options]      e.g. run-sim-inav.bat --no-video
set DIFFOPT=
if exist "%~dp0inav\my-inav-diff.txt" (
  set DIFFOPT=--inav-diff "%~dp0inav\my-inav-diff.txt"
  echo Loading inav\my-inav-diff.txt into INAV SITL when it connects.
) else (
  echo No inav\my-inav-diff.txt: flying whatever config INAV SITL already has.
)
call "%~dp0run-sim.bat" --inav %DIFFOPT% %*
