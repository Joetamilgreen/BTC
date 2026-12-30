#!/usr/bin/env bash
set -euo pipefail

PKG="com.btcticker.tv"
TOGGLE_PACKAGE_VERIFIER="${TOGGLE_PACKAGE_VERIFIER:-0}"

APK_PATH=""
for f in btc-tv-ticker*.apk app/build/outputs/apk/release/app-release-signed.apk app/build/outputs/apk/release/app-release.apk; do
  if [[ -f "$f" ]]; then
    APK_PATH="$f"
    break
  fi
done

if [[ -z "$APK_PATH" ]]; then
  echo "[ERROR] Signed release APK not found."
  echo "Download btc-tv-ticker-v*.apk from GitHub Releases or run the align+sign build."
  exit 1
fi

if ! command -v adb >/dev/null 2>&1; then
  echo "[ERROR] adb not found in PATH."
  exit 1
fi

TV_IP="${1:-}"
if [[ -z "$TV_IP" ]]; then
  read -r -p "Enter Android TV local IP address (e.g. 192.168.1.50): " TV_IP
fi
if [[ -z "$TV_IP" ]]; then
  echo "[ERROR] TV IP address is required."
  exit 1
fi

if [[ "${2:-}" == "--toggle-package-verifier" ]]; then
  TOGGLE_PACKAGE_VERIFIER=1
fi

if [[ "$TV_IP" == *:* ]]; then
  TV_TARGET="$TV_IP"
else
  TV_TARGET="${TV_IP}:5555"
fi

echo "[1/7] Connecting to $TV_TARGET..."
adb connect "$TV_TARGET"

DEV_STATE="$(adb -s "$TV_TARGET" get-state 2>&1 || true)"
if [[ "$DEV_STATE" != "device" ]]; then
  echo "[ERROR] Device '$TV_TARGET' is not ready (state: $DEV_STATE)."
  echo "Accept the Network Debugging authorization dialog on the TV screen and retry."
  exit 1
fi

restore_verifier() {
  echo "[4/7] Restoring ADB install verification..."
  adb -s "$TV_TARGET" shell settings put global verifier_verify_adb_installs 1 >/dev/null 2>&1 || true
  if [[ "$TOGGLE_PACKAGE_VERIFIER" == "1" ]]; then
    adb -s "$TV_TARGET" shell settings put global package_verifier_enable 1 >/dev/null 2>&1 || true
  fi
}
trap restore_verifier EXIT

echo "[2/7] Temporarily disabling ADB install verification..."
adb -s "$TV_TARGET" shell settings put global verifier_verify_adb_installs 0
if [[ "$TOGGLE_PACKAGE_VERIFIER" == "1" ]]; then
  adb -s "$TV_TARGET" shell settings put global package_verifier_enable 0
fi

echo "[3/7] Installing $APK_PATH with runtime permissions..."
if ! adb -s "$TV_TARGET" install -r -g "$APK_PATH"; then
  echo "[ERROR] Android TV rejected the APK. Check the failure reason above."
  echo "If INSTALL_FAILED_UPDATE_INCOMPATIBLE appears, uninstall the old copy first:"
  echo "  adb -s \"$TV_TARGET\" uninstall \"$PKG\""
  exit 1
fi

restore_verifier
trap - EXIT

echo "[5/7] Granting overlay permission (SYSTEM_ALERT_WINDOW)..."
adb -s "$TV_TARGET" shell appops set "$PKG" SYSTEM_ALERT_WINDOW allow

echo "[6/7] Exempting from Doze / battery optimization..."
adb -s "$TV_TARGET" shell dumpsys deviceidle whitelist +"$PKG"

echo "[7/7] Launching BTC/USD floating ticker service..."
adb -s "$TV_TARGET" shell am start-foreground-service -n "$PKG/.TickerOverlayService"

echo ""
echo "[SUCCESS] BTC TV Ticker deployed and live on $TV_TARGET!"
echo "To open TV settings UI later, run:"
echo "  adb -s $TV_TARGET shell am start -n $PKG/.MainActivity"
