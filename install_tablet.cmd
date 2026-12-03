@echo off
rem Installs Sofia on the Galaxy Tab connected by USB (USB debugging on).
title Install Sofia on tablet
set ADB=D:\android-sdk\platform-tools\adb.exe
set APK=%~dp0Sofia-tablet.apk

for /f "skip=1 tokens=1,2" %%a in ('"%ADB%" devices') do (
    if "%%b"=="device" echo %%a | findstr /b /c:"emulator-" >nul || set SERIAL=%%a
    if "%%b"=="unauthorized" echo Tap "Allow USB debugging" on the tablet, then run this again.& goto end
)
if not defined SERIAL (
    echo No tablet found. Connect it by USB-C and turn on USB debugging.
    goto end
)
echo Installing on %SERIAL% ...
"%ADB%" -s %SERIAL% install -r "%APK%" && "%ADB%" -s %SERIAL% shell am start -n com.jarvis.tab/.MainActivity
:end
pause
