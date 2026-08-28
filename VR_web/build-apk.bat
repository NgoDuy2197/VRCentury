@echo off
setlocal enabledelayedexpansion
title VR Century - build APK

rem ===========================================================================
rem  Downloads everything needed (JDK 17, Android SDK, Gradle) into .\tools\
rem  and builds the phone app into .\output\VRCentury.apk
rem  Nothing is installed system-wide; delete .\tools to undo everything.
rem ===========================================================================

set "ROOT=%~dp0"
if "%ROOT:~-1%"=="\" set "ROOT=%ROOT:~0,-1%"
set "TOOLS=%ROOT%\tools"
set "SDK=%TOOLS%\android-sdk"
set "OUT=%ROOT%\output"
set "APPDIR=%ROOT%\android-app"

set "JDK_URL=https://api.adoptium.net/v3/binary/latest/17/ga/windows/x64/jdk/hotspot/normal/eclipse"
set "CMDLINE_URL=https://dl.google.com/android/repository/commandlinetools-win-11076708_latest.zip"
set "GRADLE_VER=8.7"
set "GRADLE_URL=https://services.gradle.org/distributions/gradle-%GRADLE_VER%-bin.zip"

set "ANDROID_PLATFORM=platforms;android-34"
set "ANDROID_BUILDTOOLS=build-tools;34.0.0"

echo.
echo ================================================================
echo   VR CENTURY - Android build
echo ================================================================
echo   Root : %ROOT%
echo.

if not exist "%TOOLS%" mkdir "%TOOLS%"
if not exist "%OUT%" mkdir "%OUT%"

where curl >nul 2>&1
if errorlevel 1 (
  echo [X] curl.exe not found. Windows 10 1803+ is required.
  goto :fail
)
where tar >nul 2>&1
if errorlevel 1 (
  echo [X] tar.exe not found. Windows 10 1803+ is required.
  goto :fail
)

rem ---------------------------------------------------------------- JDK ----
rem  Reuse a JDK that is already on the machine before downloading one.
set "JAVA_HOME_LOCAL=%TOOLS%\jdk"
if exist "%JAVA_HOME_LOCAL%\bin\javac.exe" goto :have_jdk

if defined JAVA_HOME if exist "%JAVA_HOME%\bin\javac.exe" (
  set "JAVA_HOME_LOCAL=%JAVA_HOME%"
  goto :have_jdk
)
if exist "%ProgramFiles%\Android\Android Studio\jbr\bin\javac.exe" (
  set "JAVA_HOME_LOCAL=%ProgramFiles%\Android\Android Studio\jbr"
  goto :have_jdk
)
if exist "%LOCALAPPDATA%\Programs\Android Studio\jbr\bin\javac.exe" (
  set "JAVA_HOME_LOCAL=%LOCALAPPDATA%\Programs\Android Studio\jbr"
  goto :have_jdk
)

set "JAVA_HOME_LOCAL=%TOOLS%\jdk"
echo [1/5] Downloading JDK 17 (about 180 MB)...
curl -L --fail --progress-bar -o "%TOOLS%\jdk.zip" "%JDK_URL%"
if errorlevel 1 (
  echo [X] JDK download failed. Check the internet connection or a proxy.
  goto :fail
)
if exist "%TOOLS%\jdk-tmp" rmdir /s /q "%TOOLS%\jdk-tmp"
mkdir "%TOOLS%\jdk-tmp"
tar -xf "%TOOLS%\jdk.zip" -C "%TOOLS%\jdk-tmp"
if errorlevel 1 (
  echo [X] Could not unpack the JDK archive.
  goto :fail
)
for /d %%D in ("%TOOLS%\jdk-tmp\*") do (
  move "%%D" "%JAVA_HOME_LOCAL%" >nul
)
rmdir /s /q "%TOOLS%\jdk-tmp" 2>nul
del "%TOOLS%\jdk.zip" 2>nul
if not exist "%JAVA_HOME_LOCAL%\bin\javac.exe" (
  echo [X] JDK layout unexpected: %JAVA_HOME_LOCAL%
  goto :fail
)

:have_jdk
set "JAVA_HOME=%JAVA_HOME_LOCAL%"
set "PATH=%JAVA_HOME%\bin;%PATH%"
echo [1/5] JDK ready: %JAVA_HOME%

rem ------------------------------------------------------- Android SDK ----
rem  Reuse an existing SDK (Android Studio installs one) when present.
if exist "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" goto :have_cmdline
if defined ANDROID_HOME if exist "%ANDROID_HOME%\platforms\android-34" (
  set "SDK=%ANDROID_HOME%"
  goto :sdk_ready
)
if exist "%LOCALAPPDATA%\Android\Sdk\platforms\android-34" (
  set "SDK=%LOCALAPPDATA%\Android\Sdk"
  goto :sdk_ready
)

echo [2/5] Downloading Android command line tools...
curl -L --fail --progress-bar -o "%TOOLS%\cmdline.zip" "%CMDLINE_URL%"
if errorlevel 1 (
  echo [X] Command line tools download failed.
  goto :fail
)
if exist "%TOOLS%\cmdline-tmp" rmdir /s /q "%TOOLS%\cmdline-tmp"
mkdir "%TOOLS%\cmdline-tmp"
tar -xf "%TOOLS%\cmdline.zip" -C "%TOOLS%\cmdline-tmp"
if not exist "%SDK%\cmdline-tools" mkdir "%SDK%\cmdline-tools"
move "%TOOLS%\cmdline-tmp\cmdline-tools" "%SDK%\cmdline-tools\latest" >nul
rmdir /s /q "%TOOLS%\cmdline-tmp" 2>nul
del "%TOOLS%\cmdline.zip" 2>nul
if not exist "%SDK%\cmdline-tools\latest\bin\sdkmanager.bat" (
  echo [X] sdkmanager not found after extraction.
  goto :fail
)

:have_cmdline
set "SDKMANAGER=%SDK%\cmdline-tools\latest\bin\sdkmanager.bat"
echo [2/5] Android command line tools ready.

echo [3/5] Accepting licenses and installing SDK packages...
(for /l %%i in (1,1,50) do @echo y) | call "%SDKMANAGER%" --sdk_root="%SDK%" --licenses >nul 2>&1
call "%SDKMANAGER%" --sdk_root="%SDK%" "platform-tools" "%ANDROID_PLATFORM%" "%ANDROID_BUILDTOOLS%"
if errorlevel 1 (
  echo [X] SDK package installation failed.
  goto :fail
)
goto :sdk_ready

:sdk_ready
echo [3/5] Android SDK: %SDK%

rem ------------------------------------------------------------ Gradle ----
set "GRADLE_HOME=%TOOLS%\gradle\gradle-%GRADLE_VER%"
if exist "%GRADLE_HOME%\bin\gradle.bat" goto :have_gradle

echo [4/5] Downloading Gradle %GRADLE_VER%...
if not exist "%TOOLS%\gradle" mkdir "%TOOLS%\gradle"
curl -L --fail --progress-bar -o "%TOOLS%\gradle.zip" "%GRADLE_URL%"
if errorlevel 1 (
  echo [X] Gradle download failed.
  goto :fail
)
tar -xf "%TOOLS%\gradle.zip" -C "%TOOLS%\gradle"
del "%TOOLS%\gradle.zip" 2>nul
if not exist "%GRADLE_HOME%\bin\gradle.bat" (
  echo [X] Gradle layout unexpected: %GRADLE_HOME%
  goto :fail
)

:have_gradle
echo [4/5] Gradle ready: %GRADLE_HOME%

rem ------------------------------------------------------------- build ----
set "SDK_FWD=%SDK:\=/%"
> "%APPDIR%\local.properties" echo sdk.dir=%SDK_FWD%

set "ANDROID_HOME=%SDK%"
set "ANDROID_SDK_ROOT=%SDK%"

echo.
echo [5/5] Building the APK (first run downloads Gradle plugins, be patient)...
echo.
call "%GRADLE_HOME%\bin\gradle.bat" -p "%APPDIR%" clean assembleDebug --no-daemon %*
if errorlevel 1 (
  echo.
  echo [X] Build failed. Scroll up for the Gradle error.
  goto :fail
)

set "APK=%APPDIR%\app\build\outputs\apk\debug\app-debug.apk"
if not exist "%APK%" (
  echo [X] APK not found at %APK%
  goto :fail
)
copy /y "%APK%" "%OUT%\VRCentury.apk" >nul

echo.
echo ================================================================
echo   BUILD OK
echo   APK: %OUT%\VRCentury.apk
echo ================================================================
echo.

set "ADB=%SDK%\platform-tools\adb.exe"
if not exist "%ADB%" goto :done
"%ADB%" get-state >nul 2>&1
if errorlevel 1 (
  echo No device over USB. Copy the APK to the phone and install it manually.
  goto :done
)
choice /c yn /n /m "A device is connected. Install now? [y/n] "
if errorlevel 2 goto :done
"%ADB%" install -r "%OUT%\VRCentury.apk"

:done
echo.
pause
exit /b 0

:fail
echo.
pause
exit /b 1
