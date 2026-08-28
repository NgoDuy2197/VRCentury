@echo off
setlocal enabledelayedexpansion
title VR Century - build server EXE

rem ===========================================================================
rem  Builds the desktop server into a single VRCenturyServer.exe.
rem  Everything lands in .\dist\ ready to copy to another PC - no Python needed
rem  on the target machine.
rem ===========================================================================

set "HERE=%~dp0"
if "%HERE:~-1%"=="\" set "HERE=%HERE:~0,-1%"
set "VENV=%HERE%\.venv"
set "DIST=%HERE%\dist"

echo.
echo ================================================================
echo   VR CENTURY - building the server EXE
echo ================================================================

rem ------------------------------------------------------------ python ----
set "PY="
where py >nul 2>&1 && set "PY=py -3"
if not defined PY (
  where python >nul 2>&1 && set "PY=python"
)
if not defined PY (
  echo [X] Python 3 not found. Install it from https://www.python.org/downloads/windows/
  goto :fail
)

if exist "%VENV%\Scripts\python.exe" goto :have_venv
echo [1/4] Creating a private Python environment in .venv ...
%PY% -m venv "%VENV%"
if errorlevel 1 (
  echo [X] Could not create the virtual environment.
  goto :fail
)

:have_venv
set "VPY=%VENV%\Scripts\python.exe"
echo [1/4] Python environment: %VENV%

echo [2/4] Installing build dependencies (pyinstaller, pyaudiowpatch) ...
"%VPY%" -m pip install --upgrade --quiet pip
"%VPY%" -m pip install --upgrade --quiet pyinstaller pyaudiowpatch
if errorlevel 1 (
  echo [X] pip install failed. Check the internet connection or a proxy.
  goto :fail
)

echo [3/4] Running PyInstaller ...
if exist "%HERE%\build" rmdir /s /q "%HERE%\build"
"%VPY%" -m PyInstaller ^
  --noconfirm ^
  --onefile ^
  --console ^
  --name VRCenturyServer ^
  --icon "%HERE%\icon.ico" ^
  --distpath "%DIST%" ^
  --workpath "%HERE%\build" ^
  --specpath "%HERE%\build" ^
  --collect-binaries pyaudiowpatch ^
  --hidden-import pyaudiowpatch ^
  "%HERE%\server.py"
if errorlevel 1 (
  echo [X] PyInstaller failed.
  goto :fail
)

echo [4/4] Copying runtime files next to the EXE ...
copy /y "%HERE%\gamepad_map.json" "%DIST%\gamepad_map.json" >nul
if exist "%HERE%\bin\ffmpeg.exe" (
  if not exist "%DIST%\bin" mkdir "%DIST%\bin"
  copy /y "%HERE%\bin\ffmpeg.exe" "%DIST%\bin\ffmpeg.exe" >nul
  echo       ffmpeg bundled into dist\bin\
) else (
  echo       NOTE: no bin\ffmpeg.exe here yet. Run run-server.bat once to fetch it,
  echo             then re-run this script so the EXE ships with ffmpeg.
)

echo.
echo ================================================================
echo   DONE
echo   %DIST%\VRCenturyServer.exe
echo.
echo   Copy the whole dist\ folder to any Windows PC and run the EXE.
echo   Check the audio backend with:  VRCenturyServer.exe --list-audio
echo ================================================================
echo.
pause
exit /b 0

:fail
echo.
pause
exit /b 1
