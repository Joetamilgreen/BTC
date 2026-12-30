@echo off
setlocal enabledelayedexpansion

set "PKG=com.btcticker.tv"

where adb >nul 2>nul
if errorlevel 1 (
    if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" (
        set "PATH=%LOCALAPPDATA%\Android\Sdk\platform-tools;%PATH%"
    ) else (
        echo [ERROR] adb.exe not found on PATH or in "%LOCALAPPDATA%\Android\Sdk\platform-tools".
        exit /b 1
    )
)

set "TV_IP=%~1"
if "%TV_IP%"=="" (
    set /p "TV_IP=Enter Android TV IP address (e.g. 192.168.1.50 or 192.168.1.50:5555): "
)
if "%TV_IP%"=="" (
    echo [ERROR] TV IP address is required.
    exit /b 1
)

echo %TV_IP% | findstr ":" >nul
if errorlevel 1 (
    set "TV_TARGET=%TV_IP%:5555"
) else (
    set "TV_TARGET=%TV_IP%"
)

set "APK_PATH=%~2"
if "%APK_PATH%"=="" (
    for /f "delims=" %%F in ('dir /b /o-d btc-tv-ticker*.apk 2^>nul') do (
        if not defined APK_PATH set "APK_PATH=%%F"
    )
)
if "%APK_PATH%"=="" (
    for /f "delims=" %%F in ('dir /b /o-d app\build\outputs\apk\release\*.apk 2^>nul') do (
        if not defined APK_PATH set "APK_PATH=app\build\outputs\apk\release\%%F"
    )
)
if "%APK_PATH%"=="" (
    echo [ERROR] No APK file found in current directory or app\build\outputs\apk\release\.
    echo Usage: scripts\install-tv-diagnose.bat ^<TV_IP^> [path\to\app.apk]
    exit /b 1
)
if not exist "%APK_PATH%" (
    echo [ERROR] APK not found: "%APK_PATH%"
    exit /b 1
)

echo.
echo [1/6] Connecting to %TV_TARGET%...
adb connect %TV_TARGET%
for /f "delims=" %%S in ('adb -s %TV_TARGET% get-state 2^>^&1') do set "DEV_STATE=%%S"
if /I not "%DEV_STATE%"=="device" (
    echo [ERROR] TV is not authorized/connected ^(state: %DEV_STATE%^).
    echo Accept the Network Debugging RSA dialog on your TV screen and retry.
    exit /b 1
)

echo.
echo [2/6] Android TV System Diagnostics:
for /f "delims=" %%V in ('adb -s %TV_TARGET% shell getprop ro.build.version.release 2^>^&1') do echo   Android Version : %%V
for /f "delims=" %%K in ('adb -s %TV_TARGET% shell getprop ro.build.version.sdk 2^>^&1') do echo   API Level       : %%K
for /f "delims=" %%A in ('adb -s %TV_TARGET% shell getprop ro.product.cpu.abilist 2^>^&1') do echo   CPU ABIs        : %%A
echo   Internal Storage (/data):
adb -s %TV_TARGET% shell df -h /data

echo.
echo [3/6] Checking existing or orphaned copies of %PKG%...
set "EXISTING_PKG="
for /f "delims=" %%P in ('adb -s %TV_TARGET% shell pm list packages -u %PKG% 2^>^&1') do set "EXISTING_PKG=%%P"
if defined EXISTING_PKG (
    echo   Found existing package entry: !EXISTING_PKG!
    set /p "DO_UNINSTALL=Uninstall existing/orphaned %PKG% cleanly before installing? (Y/N): "
    if /I "!DO_UNINSTALL!"=="Y" (
        echo   Uninstalling %PKG%...
        adb -s %TV_TARGET% uninstall %PKG%
        adb -s %TV_TARGET% shell pm uninstall --user 0 %PKG%
    )
) else (
    echo   No existing or orphaned copy of %PKG% found.
)

echo.
echo [4/6] Disabling ADB install verification temporarily...
adb -s %TV_TARGET% shell settings put global verifier_verify_adb_installs 0

echo.
echo [5/6] Installing "%APK_PATH%"...
adb -s %TV_TARGET% logcat -c
set "LOG_TMP=%TEMP%\adb_install_diag.txt"
adb -s %TV_TARGET% install -r "%APK_PATH%" > "%LOG_TMP%" 2>&1
set "INSTALL_EXIT=%ERRORLEVEL%"
type "%LOG_TMP%"

echo.
echo [6/6] Restoring ADB install verification...
adb -s %TV_TARGET% shell settings put global verifier_verify_adb_installs 1

if not "%INSTALL_EXIT%"=="0" (
    echo.
    echo ====================================================================
    echo [FAILED] APK installation failed ^(exit code %INSTALL_EXIT%^).
    echo Raw Failure Details:
    findstr /I "Failure INSTALL_FAILED" "%LOG_TMP%"
    echo.
    echo Last 40 lines of PackageManager / PackageParser logcat:
    adb -s %TV_TARGET% logcat -d -s PackageManager PackageParser | powershell -NoProfile -Command "$input | Select-Object -Last 40"
    echo ====================================================================
    del "%LOG_TMP%" >nul 2>nul
    exit /b %INSTALL_EXIT%
)
del "%LOG_TMP%" >nul 2>nul

echo.
echo Granting SYSTEM_ALERT_WINDOW, battery exemption, and launching ticker...
adb -s %TV_TARGET% shell appops set %PKG% SYSTEM_ALERT_WINDOW allow
adb -s %TV_TARGET% shell dumpsys deviceidle whitelist +%PKG%
adb -s %TV_TARGET% shell am start-foreground-service -n %PKG%/.TickerOverlayService
adb -s %TV_TARGET% shell am start -n %PKG%/.MainActivity

echo.
echo [SUCCESS] %PKG% installed and started cleanly on %TV_TARGET%!
endlocal
