@echo off
setlocal enabledelayedexpansion

set "PKG=com.btcticker.tv"
set "APK_PATH=%~2"
set "TOGGLE_PACKAGE_VERIFIER=0"

if "%APK_PATH%"=="" (
    for /f "delims=" %%F in ('dir /b /o-d btc-tv-ticker*.apk 2^>nul') do (
        if not defined APK_PATH set "APK_PATH=%%F"
    )
)
if "%APK_PATH%"=="" (
    if exist "app\build\outputs\apk\release\app-release-signed.apk" (
        set "APK_PATH=app\build\outputs\apk\release\app-release-signed.apk"
    ) else if exist "app\build\outputs\apk\release\app-release.apk" (
        set "APK_PATH=app\build\outputs\apk\release\app-release.apk"
    )
)
if "%APK_PATH%"=="" (
    echo [ERROR] Signed release APK not found.
    echo Place btc-tv-ticker-v*.apk in this directory or pass its path as arg 2.
    exit /b 1
)

where adb >nul 2>nul
if errorlevel 1 (
    if exist "%LOCALAPPDATA%\Android\Sdk\platform-tools\adb.exe" (
        set "PATH=%LOCALAPPDATA%\Android\Sdk\platform-tools;%PATH%"
    ) else (
        echo [ERROR] adb not found on PATH or in "%LOCALAPPDATA%\Android\Sdk\platform-tools".
        exit /b 1
    )
)

set "TV_IP=%~1"
if "%TV_IP%"=="" (
    set /p "TV_IP=Enter Android TV local IP address (e.g. 192.168.1.50): "
)
if "%TV_IP%"=="" (
    echo [ERROR] TV IP address is required.
    exit /b 1
)

if /I "%~2"=="--toggle-package-verifier" (
    set "TOGGLE_PACKAGE_VERIFIER=1"
    set "APK_PATH="
    for /f "delims=" %%F in ('dir /b /o-d btc-tv-ticker*.apk 2^>nul') do (
        if not defined APK_PATH set "APK_PATH=%%F"
    )
)
if /I "%~3"=="--toggle-package-verifier" set "TOGGLE_PACKAGE_VERIFIER=1"

echo %TV_IP% | findstr ":" >nul
if errorlevel 1 (
    set "TV_TARGET=%TV_IP%:5555"
) else (
    set "TV_TARGET=%TV_IP%"
)

echo.
echo [1/7] Connecting to %TV_TARGET%...
adb connect %TV_TARGET%
if errorlevel 1 (
    echo [ERROR] adb connect failed.
    exit /b 1
)

for /f "delims=" %%S in ('adb -s %TV_TARGET% get-state 2^>^&1') do set "DEV_STATE=%%S"
if /I not "%DEV_STATE%"=="device" (
    echo [ERROR] Device "%TV_TARGET%" is not ready ^(state: %DEV_STATE%^).
    echo Check the TV screen to accept the RSA USB/Network Debugging prompt.
    exit /b 1
)

echo [2/7] Temporarily disabling ADB install verification...
adb -s %TV_TARGET% shell settings put global verifier_verify_adb_installs 0
if "%TOGGLE_PACKAGE_VERIFIER%"=="1" (
    adb -s %TV_TARGET% shell settings put global package_verifier_enable 0
)

echo [3/7] Installing %APK_PATH% with runtime permissions...
adb -s %TV_TARGET% install -r -g "%APK_PATH%"
set "INSTALL_EXIT=%ERRORLEVEL%"

echo [4/7] Restoring ADB install verification...
adb -s %TV_TARGET% shell settings put global verifier_verify_adb_installs 1
if "%TOGGLE_PACKAGE_VERIFIER%"=="1" (
    adb -s %TV_TARGET% shell settings put global package_verifier_enable 1
)

if not "%INSTALL_EXIT%"=="0" (
    echo [ERROR] APK installation failed with exit code %INSTALL_EXIT%.
    echo Run scripts\install-tv-diagnose.bat %TV_TARGET% "%APK_PATH%" for full PackageManager logs.
    exit /b %INSTALL_EXIT%
)

echo [5/7] Granting overlay permission ^(SYSTEM_ALERT_WINDOW^)...
adb -s %TV_TARGET% shell appops set %PKG% SYSTEM_ALERT_WINDOW allow

echo [6/7] Exempting from Doze / battery optimization...
adb -s %TV_TARGET% shell dumpsys deviceidle whitelist +%PKG%

echo [7/7] Launching BTC/USD floating ticker service...
adb -s %TV_TARGET% shell am start-foreground-service -n %PKG%/.TickerOverlayService

echo.
echo [SUCCESS] BTC TV Ticker deployed and live on %TV_TARGET%!
echo To open TV settings UI later, run:
echo   adb -s %TV_TARGET% shell am start -n %PKG%/.MainActivity
endlocal
