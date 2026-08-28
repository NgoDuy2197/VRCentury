@echo off
setlocal enabledelayedexpansion
title VR Century - desktop server

rem ===========================================================================
rem  Starts the streaming server from source.
rem  First run: fetches a portable ffmpeg into .\bin and sets up a private
rem  Python environment with pyaudiowpatch so PC sound is streamed too.
rem
rem  Want a single .exe instead? Run build-exe.bat.
rem ===========================================================================

set "HERE=%~dp0"
if "%HERE:~-1%"=="\" set "HERE=%HERE:~0,-1%"
set "FFMPEG=%HERE%\bin\ffmpeg.exe"
set "VENV=%HERE%\.venv"
set "FFMPEG_URL=https://www.gyan.dev/ffmpeg/builds/ffmpeg-release-essentials.zip"

echo.
echo ================================================================
echo   VR CENTURY - desktop streaming server
echo ================================================================

rem ------------------------------------------------------------ python ----
set "PY="
where py >nul 2>&1 && set "PY=py -3"
if not defined PY (
  where python >nul 2>&1 && set "PY=python"
)
if not defined PY (
  echo [X] Python 3 not found.
  echo     Install it from https://www.python.org/downloads/windows/
  echo     ^(tick "Add python.exe to PATH" during setup^)
  goto :fail
)
echo [1/4] Python: %PY%

rem ------------------------------------------------------------ ffmpeg ----
if exist "%FFMPEG%" goto :have_ffmpeg
where ffmpeg >nul 2>&1
if not errorlevel 1 (
  set "FFMPEG=ffmpeg"
  goto :have_ffmpeg
)

echo [2/4] ffmpeg not found.
choice /c yn /n /m "Download a portable ffmpeg into .\bin now (about 80 MB)? [y/n] "
if errorlevel 2 (
  echo     Install ffmpeg yourself and re-run, or drop ffmpeg.exe into %HERE%\bin\
  goto :fail
)

where curl >nul 2>&1
if errorlevel 1 (
  echo [X] curl.exe not found ^(needs Windows 10 1803+^).
  goto :fail
)
if not exist "%HERE%\bin" mkdir "%HERE%\bin"
curl -L --fail --progress-bar -o "%HERE%\ffmpeg.zip" "%FFMPEG_URL%"
if errorlevel 1 (
  echo [X] Download failed.
  goto :fail
)
if exist "%HERE%\ff-tmp" rmdir /s /q "%HERE%\ff-tmp"
mkdir "%HERE%\ff-tmp"
tar -xf "%HERE%\ffmpeg.zip" -C "%HERE%\ff-tmp"
for /r "%HERE%\ff-tmp" %%F in (ffmpeg.exe) do copy /y "%%F" "%FFMPEG%" >nul
rmdir /s /q "%HERE%\ff-tmp" 2>nul
del "%HERE%\ffmpeg.zip" 2>nul
if not exist "%FFMPEG%" (
  echo [X] ffmpeg.exe was not extracted.
  goto :fail
)

:have_ffmpeg
echo [2/4] ffmpeg: %FFMPEG%

rem ------------------------------------------------------- audio backend --
rem  pyaudiowpatch captures the speakers through WASAPI loopback. No driver,
rem  no Stereo Mix, no settings to change - it just records whatever is playing.
if exist "%VENV%\Scripts\python.exe" goto :have_audio

echo [3/4] Setting up PC-sound capture ^(one time, ~10 MB^)...
%PY% -m venv "%VENV%" >nul 2>&1
if not exist "%VENV%\Scripts\python.exe" (
  echo     Could not create the environment - the server will stream VIDEO ONLY.
  goto :have_audio
)
"%VENV%\Scripts\python.exe" -m pip install --upgrade --quiet pip >nul 2>&1
"%VENV%\Scripts\python.exe" -m pip install --quiet pyaudiowpatch
if errorlevel 1 (
  echo     pyaudiowpatch install failed - the server will stream VIDEO ONLY.
  echo     Retry later with:  .venv\Scripts\python -m pip install pyaudiowpatch
)

:have_audio
if exist "%VENV%\Scripts\python.exe" (
  echo [3/4] Interpreter: %VENV%\Scripts\python.exe
) else (
  echo [3/4] Interpreter: %PY%  ^(no PC-sound capture^)
)

rem ---------------------------------------------------------- firewall ----
netsh advfirewall firewall show rule name="VR Century" >nul 2>&1
if errorlevel 1 (
  echo [4/4] Adding a firewall rule for ports 47810/47811 ^(may ask for admin^)...
  netsh advfirewall firewall add rule name="VR Century" dir=in action=allow protocol=TCP localport=47810 >nul 2>&1
  netsh advfirewall firewall add rule name="VR Century UDP" dir=in action=allow protocol=UDP localport=47811 >nul 2>&1
  if errorlevel 1 (
    echo     Could not add the rule automatically. If the phone cannot connect,
    echo     run this file as administrator once, or allow python.exe in Windows Firewall.
  )
) else (
  echo [4/4] Firewall rule already present.
)

echo.
if exist "%VENV%\Scripts\python.exe" (
  "%VENV%\Scripts\python.exe" "%HERE%\server.py" %*
) else (
  %PY% "%HERE%\server.py" %*
)
echo.
pause
exit /b 0

:fail
echo.
pause
exit /b 1
