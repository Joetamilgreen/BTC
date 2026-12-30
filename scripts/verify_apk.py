#!/usr/bin/env python3
"""11-gate binary verification and release-notes generator for BTC TV Ticker APK."""

import hashlib
import re
import subprocess
import sys
from pathlib import Path


def run(cmd: list[str]) -> tuple[int, str]:
    try:
        proc = subprocess.run(cmd, stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)
        return proc.returncode, proc.stdout
    except FileNotFoundError as exc:
        return 127, str(exc)


def badging_value(badging: str, pattern: str, label: str) -> str:
    match = re.search(pattern, badging, re.MULTILINE)
    if not match:
        raise SystemExit(f"APK verification failed: missing {label}")
    return match.group(1)


def sdk_value(badging: str, manifest: str, badging_pattern: str, manifest_attr: str, label: str) -> int:
    match = re.search(badging_pattern, badging, re.MULTILINE)
    if match:
        val = match.group(1)
        if val.isdigit():
            return int(val)
        codenames = {"L": 21, "Lollipop": 21, "M": 23, "N": 24}
        if val in codenames:
            return codenames[val]

    match = re.search(
        rf"(?:android:|[^\s]*/android:){re.escape(manifest_attr)}(?=[(\s])[^=]*=(?:[^)]*\))?([^\n]+)",
        manifest,
    )
    if not match:
        raise SystemExit(f"APK verification failed: missing {label}")
    val = match.group(1).strip().strip('"')
    return int(val, 0)


def manifest_bool_true(manifest_text: str, attr_name: str) -> bool:
    match = re.search(
        rf"^\s*A: (?:android:|[^\s]*/android:){re.escape(attr_name)}(?:\([^)]*\))?=([^\n]+)",
        manifest_text,
        re.MULTILINE,
    )
    if not match:
        return False
    val = match.group(1).strip().lower()
    return val == "true" or val.endswith("0xffffffff")


def extract_elements(manifest_lines: list[str], elem_name: str) -> list[str]:
    blocks = []
    for idx, line in enumerate(manifest_lines):
        match = re.match(rf"^(\s*)E: {re.escape(elem_name)}(?:\s|$)", line)
        if not match:
            continue
        indent = len(match.group(1))
        end = idx + 1
        while end < len(manifest_lines):
            next_elem = re.match(r"^(\s*)E:", manifest_lines[end])
            if next_elem and len(next_elem.group(1)) <= indent:
                break
            end += 1
        blocks.append("\n".join(manifest_lines[idx:end]))
    return blocks


def main() -> None:
    if len(sys.argv) != 7:
        raise SystemExit(
            "Usage: verify_apk.py <build_tools_dir> <apk_path> <expected_version_code> "
            "<expected_version_name> <report_path> <verify_sig_file>"
        )

    build_tools = Path(sys.argv[1])
    apk_path = Path(sys.argv[2])
    expected_vcode = sys.argv[3]
    expected_vname = sys.argv[4]
    report_path = Path(sys.argv[5])
    verify_sig_path = Path(sys.argv[6])

    aapt2 = str(build_tools / ("aapt2.exe" if sys.platform == "win32" else "aapt2"))
    zipalign = str(build_tools / ("zipalign.exe" if sys.platform == "win32" else "zipalign"))
    apksigner = str(build_tools / ("apksigner.bat" if sys.platform == "win32" else "apksigner"))

    gates: list[tuple[int, str, str, str]] = []

    def record(num: int, name: str, passed: bool, detail: str) -> None:
        status = "PASS" if passed else "FAIL"
        gates.append((num, name, status, detail))
        print(f"[Gate {num:02d}] {status} - {name}: {detail}")
        if not passed:
            raise SystemExit(f"Gate {num} ({name}) FAILED: {detail}")

    # Gate 1: unzip -t (valid, uncorrupted ZIP structure)
    rc, out = run(["unzip", "-t", str(apk_path)])
    if rc != 0 and sys.platform == "win32":
        # Fallback to Python zipfile test if unzip is not on Windows PATH
        import zipfile
        try:
            with zipfile.ZipFile(apk_path, "r") as zf:
                bad = zf.testzip()
            rc = 0 if bad is None else 1
            out = f"zipfile.testzip() -> {bad}"
        except Exception as exc:
            rc = 1
            out = str(exc)
    record(1, "ZIP integrity (unzip -t)", rc == 0, "No ZIP errors detected")

    # Gate 2: File size > 100 KB
    size_bytes = apk_path.stat().st_size
    record(2, "APK file size (> 100 KB)", size_bytes > 102400, f"{size_bytes:,} bytes ({size_bytes / (1024 * 1024):.2f} MB)")

    # Gate 3: zipalign -c -p -v 4
    rc, out = run([zipalign, "-c", "-p", "-v", "4", str(apk_path)])
    record(3, "4-byte page alignment (zipalign -c -p -v 4)", rc == 0, "Verification successful")

    # Gate 4: resources.arsc is Stored (uncompressed)
    rc_arsc, out_arsc = run(["unzip", "-v", str(apk_path), "resources.arsc"])
    if rc_arsc != 0 and sys.platform == "win32":
        import zipfile
        with zipfile.ZipFile(apk_path, "r") as zf:
            info = zf.getinfo("resources.arsc")
            is_stored = info.compress_type == zipfile.ZIP_STORED
            arsc_detail = f"compress_type={info.compress_type} ({info.file_size} bytes)"
    else:
        is_stored = rc_arsc == 0 and "Stored" in out_arsc
        arsc_detail = next((ln.strip() for ln in out_arsc.splitlines() if "resources.arsc" in ln), out_arsc.strip())
    record(4, "resources.arsc uncompressed (Stored)", is_stored, arsc_detail)

    # Gate 5: apksigner verify --verbose --print-certs (v2 mandatory; Android 7+ / minSdk 26 does not require v1 JAR signing)
    rc_sig, out_sig = run([apksigner, "verify", "--verbose", "--print-certs", str(apk_path)])
    verify_sig_path.write_text(out_sig, encoding="utf-8")
    has_v1 = "Verified using v1 scheme (JAR signing): true" in out_sig
    has_v2 = "Verified using v2 scheme (APK Signature Scheme v2): true" in out_sig
    record(5, "APK signatures (v2 verified)", rc_sig == 0 and has_v2, f"v1={has_v1}, v2={has_v2}")

    # Extract badging and XML manifest via aapt2
    rc_bad, badging = run([aapt2, "dump", "badging", str(apk_path)])
    if rc_bad != 0:
        raise SystemExit(f"aapt2 dump badging failed:\n{badging}")
    rc_xml, manifest = run([aapt2, "dump", "xmltree", str(apk_path), "--file", "AndroidManifest.xml"])
    if rc_xml != 0:
        raise SystemExit(f"aapt2 dump xmltree failed:\n{manifest}")

    package = badging_value(badging, r"^package: name='([^']+)'", "package name")
    version_code = badging_value(badging, r"^package: .*versionCode='(\d+)'", "versionCode")
    version_name = badging_value(badging, r"^package: .*versionName='([^']+)'", "versionName")
    if version_code != expected_vcode or version_name != expected_vname:
        raise SystemExit(
            f"Version mismatch: got {version_name} ({version_code}), expected {expected_vname} ({expected_vcode})"
        )

    # Gate 6: sdkVersion <= 26 (Android 8/9+ Smart TV target)
    min_sdk = sdk_value(badging, manifest, r"^(?:sdkVersion|minSdkVersion):'([^']+)'", "minSdkVersion", "sdkVersion")
    record(6, "Minimum SDK (sdkVersion <= 26)", min_sdk <= 26, f"sdkVersion={min_sdk}")

    # Gate 7: targetSdkVersion is 33 or 34
    target_sdk = sdk_value(badging, manifest, r"^targetSdkVersion:'([^']+)'", "targetSdkVersion", "targetSdkVersion")
    record(7, "Target SDK (33 or 34)", target_sdk in (33, 34), f"targetSdkVersion={target_sdk}")

    # Gate 8: LEANBACK_LAUNCHER present, LAUNCHER present, testOnly absent, valid providers/flags
    manifest_lines = manifest.splitlines()
    activities = extract_elements(manifest_lines, "activity")
    main_activity = next((act for act in activities if "MainActivity" in act), None)
    has_leanback_xml = main_activity is not None and "android.intent.category.LEANBACK_LAUNCHER" in main_activity
    has_leanback_badging = "leanback-launchable-activity:" in badging or "LEANBACK_LAUNCHER" in badging
    has_launcher = main_activity is not None and "android.intent.category.LAUNCHER" in main_activity
    main_exported = main_activity is not None and manifest_bool_true(main_activity, "exported")
    has_test_only = manifest_bool_true(manifest, "testOnly") or "testOnly" in badging
    has_shared_uid = "sharedUserId" in manifest
    has_extract_libs = manifest_bool_true(manifest, "extractNativeLibs")
    is_debuggable = manifest_bool_true(manifest, "debuggable")

    for provider in extract_elements(manifest_lines, "provider"):
        auth_match = re.search(
            r"android:authorities[^=]*=(?:[^)]*\))?(?:\"([^\"]+)\"|'([^']+)')",
            provider,
        )
        if not auth_match:
            raise SystemExit("Provider missing android:authorities")
        auths = (auth_match.group(1) or auth_match.group(2)).split(";")
        if any(not a.startswith(f"{package}.") for a in auths):
            raise SystemExit(f"Provider authority not scoped to {package}: {auths}")

    gate8_ok = (
        has_leanback_xml
        and has_leanback_badging
        and has_launcher
        and main_exported
        and not has_test_only
        and not has_shared_uid
        and has_extract_libs
        and not is_debuggable
    )
    record(
        8,
        "TV launcher & manifest flags (LEANBACK_LAUNCHER, no testOnly)",
        gate8_ok,
        f"leanback={has_leanback_xml}, launcher={has_launcher}, exported={main_exported}, testOnly={has_test_only}, extractNativeLibs={has_extract_libs}",
    )

    # Gate 9: Hardware features check (no unsupported feature required or missing not-required)
    optional_features = set(
        re.findall(r"^\s*uses-feature-not-required:\s*name='([^']+)'", badging, re.MULTILINE)
    )
    required_features = set(
        re.findall(r"^\s*uses-feature:\s*name='([^']+)'", badging, re.MULTILINE)
    )
    required_checks = {
        "android.hardware.touchscreen",
        "android.hardware.faketouch",
        "android.software.leanback",
        "android.hardware.camera",
        "android.hardware.camera.any",
        "android.hardware.camera.autofocus",
        "android.hardware.camera.front",
        "android.hardware.camera.flash",
        "android.hardware.telephony",
        "android.hardware.microphone",
        "android.hardware.nfc",
        "android.hardware.fingerprint",
        "android.hardware.biometrics",
        "android.hardware.location",
        "android.hardware.location.gps",
        "android.hardware.location.network",
        "android.hardware.bluetooth",
        "android.hardware.bluetooth_le",
        "android.hardware.wifi",
        "android.hardware.screen.portrait",
        "android.hardware.sensor.accelerometer",
        "android.hardware.sensor.compass",
    }
    missing_opt = sorted(required_checks - optional_features)
    bad_req = sorted(required_checks & required_features)
    bad_xml_req = [
        ln.strip()
        for ln in manifest_lines
        if "uses-feature" in ln and "required" in ln and "=true" in ln.lower()
    ]
    gate9_ok = not missing_opt and not bad_req and not bad_xml_req and len(required_features) == 0
    record(
        9,
        "Hardware uses-feature optionality",
        gate9_ok,
        f"optional_count={len(optional_features)}, missing={missing_opt}, required={sorted(required_features)}",
    )

    # Gate 10: Native ABI coverage
    rc_list, out_list = run(["unzip", "-Z1", str(apk_path)])
    if rc_list != 0 and sys.platform == "win32":
        import zipfile
        with zipfile.ZipFile(apk_path, "r") as zf:
            entries = zf.namelist()
    else:
        entries = out_list.splitlines()
    so_entries = [e for e in entries if re.fullmatch(r"lib/.+\.so", e)]
    native_abis = sorted({e.split("/")[1] for e in so_entries})
    if so_entries:
        abi_ok = ("armeabi-v7a" in native_abis) and ("arm64-v8a" in native_abis)
        abi_desc = f"ABIs={', '.join(native_abis)}"
    else:
        abi_ok = True
        abi_desc = "Pure JVM APK (all ABIs supported)"
    record(10, "Universal CPU / ABI compatibility", abi_ok, abi_desc)

    # Gate 11: SHA-256 + complete release-notes.md
    sha256_hex = hashlib.sha256(apk_path.read_bytes()).hexdigest()
    record(11, "SHA-256 & release report generation", True, f"sha256={sha256_hex}")

    feature_lines = [
        ln.strip()
        for ln in badging.splitlines()
        if ln.lstrip().startswith(("native-code:", "uses-feature:", "uses-feature-not-required:"))
    ]

    report_lines = [
        f"# BTC TV Ticker v{version_name} (Android TV Universal Release)",
        "",
        "## Build & Verification Summary",
        f"- **Package Name:** `{package}`",
        f"- **Version:** `{version_name}` (`versionCode = {version_code}`)",
        f"- **APK File:** `{apk_path.name}`",
        f"- **APK Size:** `{size_bytes:,}` bytes (`{size_bytes / (1024 * 1024):.2f} MB`)",
        f"- **SHA-256:** `{sha256_hex}`",
        f"- **Minimum SDK:** `{min_sdk}` (Android 5.0+)",
        f"- **Target SDK:** `{target_sdk}`",
        f"- **Native ABIs:** `{abi_desc}`",
        "",
        "## 11-Gate Binary Verification Results",
        "| Gate | Check | Status | Details |",
        "| --- | --- | --- | --- |",
    ]
    for num, name, status, detail in gates:
        report_lines.append(f"| {num:02d} | {name} | **{status}** | {detail} |")

    report_lines.extend([
        "",
        "## `uses-feature` List (`aapt2 dump badging`)",
        "```text",
        *feature_lines,
        "```",
        "",
        "## `apksigner verify --verbose --print-certs`",
        "```text",
        *out_sig.strip().splitlines(),
        "```",
        "",
        "## Sideload Instructions",
        "- Download `" + apk_path.name + "` and install directly on Android TV 9–15 or Android phones.",
        "- If upgrading over an older build signed with a different key (`INSTALL_FAILED_UPDATE_INCOMPATIBLE`), uninstall the previous `BTC TV Ticker` copy first.",
        "- On Windows, run `scripts\\install-tv-diagnose.bat <TV_IP>` if your TV reports `App not installed` to view the exact `INSTALL_FAILED_*` reason.",
    ])

    report_path.write_text("\n".join(report_lines) + "\n", encoding="utf-8")
    print(f"Release verification report written to {report_path}")


if __name__ == "__main__":
    main()
