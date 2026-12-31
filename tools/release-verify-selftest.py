#!/usr/bin/env python3
import importlib.util
import json
import os
import pathlib
import subprocess
import sys
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("release_verify", ROOT / "tools" / "release-verify.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

accepted = [
    "META-INF/com/android/build/gradle/app-metadata.properties",
    "classes.dex",
    "lib/arm64-v8a/libc.so",
]
assert module.forbidden_archive_members(accepted) == [], "legal archive members rejected"

rejected = [
    "build/intermediates/secrets.txt",
    ".scratch/debug-dump.txt",
    "private/config.json",
    "assets/keys/release-key.jks",
    "META-INF/signing.keystore.bak",
]
bad = module.forbidden_archive_members(rejected)
assert [name for name, _ in bad] == rejected, bad
assert all(reason for _, reason in bad), bad

# Test parse_approved_removed_classes
assert module.parse_approved_removed_classes(None) == []
assert module.parse_approved_removed_classes(["cn.xianhua.pocketkit.device.DailyNews,Lcn/xianhua/pocketkit/device/QqChatTool;"]) == [
    "Lcn/xianhua/pocketkit/device/DailyNews;",
    "Lcn/xianhua/pocketkit/device/QqChatTool;",
]

# End-to-end signed pack build + verification selftest
with tempfile.TemporaryDirectory(prefix="pk-release-verify-selftest-") as tmp:
    t = pathlib.Path(tmp)
    ks = t / "release.p12"
    subprocess.run(
        [
            "keytool", "-genkeypair", "-keystore", str(ks), "-storetype", "PKCS12",
            "-storepass", "testpass", "-keypass", "testpass", "-alias", "pocketkit",
            "-keyalg", "RSA", "-keysize", "2048", "-validity", "365",
            "-dname", "CN=PocketKit Selftest",
        ],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )

    packs_src = t / "packs"
    pk_dir = packs_src / "sample-pack" / "build" / "outputs" / "pkpack"
    pk_dir.mkdir(parents=True)
    meta = {
        "schemaVersion": 1,
        "packId": "sample-pack",
        "name": "Sample Pack",
        "description": "Selftest pack",
        "packApiVersion": 1,
        "appVersionName": "0.27.0",
        "appVersionCode": 61,
        "tools": ["010"],
        "entryClasses": {"010": "cn.xianhua.pocketkit.media.ImageLinkTool"},
    }
    with zipfile.ZipFile(pk_dir / "sample-pack.pkpack", "w") as z:
        z.writestr("classes.dex", b"dex\n035\x00Lcn/xianhua/pocketkit/media/ImageLinkTool;")
        z.writestr("pack-meta.json", json.dumps(meta, indent=2) + "\n")

    out_packs = t / "dist-packs"
    env = os.environ.copy()
    env["STORE_PASS"] = "testpass"
    env["KEY_PASS"] = "testpass"
    subprocess.run(
        [
            sys.executable, str(ROOT / "tools" / "build-packs.py"),
            "--packs-dir", str(packs_src),
            "--out-dir", str(out_packs),
            "--version-name", "0.27.0",
            "--version-code", "61",
            "--sign",
            "--keystore", str(ks),
            "--key-alias", "pocketkit",
        ],
        env=env,
        check=True,
        stdout=subprocess.DEVNULL,
    )

    # Create a minimal signed APK matching the same keystore
    apk = t / "PocketKit-0.27.0.apk"
    selftest_ids = ["010", "022", "034", "072", "095", "097", "106", "111", "113"]
    catalog = [{"id": tid, "name": f"Tool {tid}", "module": "LocalToolsActivity"} for tid in selftest_ids]
    with zipfile.ZipFile(apk, "w") as z:
        z.writestr("assets/selected-tools.json", json.dumps(catalog))
        z.writestr("classes.dex", b"dex\n035\x00Lcn/xianhua/pocketkit/MainActivity;Lcn/xianhua/pocketkit/MlKitBootstrap;Lcn/xianhua/pocketkit/device/DailyNews;")
        z.writestr("lib/arm64-v8a/libdummy.so", b"ELF", compress_type=zipfile.ZIP_DEFLATED)
        z.writestr("lib/armeabi-v7a/libdummy.so", b"ELF", compress_type=zipfile.ZIP_DEFLATED)
    subprocess.run(
        [
            "jarsigner", "-keystore", str(ks), "-storetype", "PKCS12",
            "-storepass", "testpass", "-keypass", "testpass",
            "-digestalg", "SHA-256", str(apk), "pocketkit",
        ],
        check=True,
        stdout=subprocess.DEVNULL,
        stderr=subprocess.DEVNULL,
    )

    manifest_xml = t / "AndroidManifest.xml"
    manifest_xml.write_text(
        '<?xml version="1.0" encoding="utf-8"?>'
        '<manifest xmlns:android="http://schemas.android.com/apk/res/android" '
        'android:versionCode="61" android:versionName="0.27.0">'
        '<application><meta-data android:name="cn.xianhua.pocketkit.PACK_API_VERSION" android:value="1" /></application>'
        '</manifest>',
        encoding="utf-8",
    )
    catalog_path = t / "selected-tools.json"
    catalog_path.write_text(json.dumps(catalog), encoding="utf-8")
    coverage_path = t / "coverage.json"
    coverage_path.write_text(json.dumps({"source": "compiled-reflection", "supportedIds": selftest_ids}), encoding="utf-8")

    base_cmd = [
        sys.executable, str(ROOT / "tools" / "release-verify.py"),
        "--apk", str(apk),
        "--manifest", str(manifest_xml),
        "--catalog", str(catalog_path),
        "--coverage", str(coverage_path),
        "--version-name", "0.27.0",
        "--version-code", "61",
        "--packs-dir", str(out_packs),
        "--require-signed-packs",
    ]
    # 1. Valid signed release + packs must pass (even with DailyNews still in base APK)
    subprocess.run(base_cmd, check=True, stdout=subprocess.DEVNULL)

    # 2. Owner-approved removal check must FAIL when DailyNews is still in base APK
    r_excl = subprocess.run(base_cmd + ["--approved-removed-classes", "cn.xianhua.pocketkit.device.DailyNews"], capture_output=True, text=True)
    assert r_excl.returncode != 0, "expected failure when owner-approved removed class is still in base APK"

    # 3. packApiVersion mismatch must FAIL
    manifest_bad_api = t / "AndroidManifest-bad-api.xml"
    manifest_bad_api.write_text(manifest_xml.read_text(encoding="utf-8").replace('android:value="1"', 'android:value="2"'), encoding="utf-8")
    r_api = subprocess.run(
        [x if x != str(manifest_xml) else str(manifest_bad_api) for x in base_cmd],
        capture_output=True,
        text=True,
    )
    assert r_api.returncode != 0, "expected failure on packApiVersion mismatch"

    # 4. Tampered packs-manifest.json.sig must FAIL
    sig_file = out_packs / "packs-manifest.json.sig"
    orig_sig = sig_file.read_bytes()
    sig_file.write_bytes(bytes([orig_sig[0] ^ 0xFF]) + orig_sig[1:])
    r_sig = subprocess.run(base_cmd, capture_output=True, text=True)
    assert r_sig.returncode != 0, "expected failure on tampered packs-manifest.json.sig"
    sig_file.write_bytes(orig_sig)

    # 5. Tampered .pkpack.sha256 must FAIL
    sha_file = out_packs / "PocketKit-pack-sample-pack-0.27.0.pkpack.sha256"
    sha_file.write_text("0" * 64 + "  PocketKit-pack-sample-pack-0.27.0.pkpack\n", encoding="utf-8")
    r_sha = subprocess.run(base_cmd, capture_output=True, text=True)
    assert r_sha.returncode != 0, "expected failure on .pkpack.sha256 mismatch"

print("PASS: release archive classifier, signed pack verification, packApiVersion alignment, and owner-approved exclusion checks passed")
