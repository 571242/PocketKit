#!/usr/bin/env python3
"""Self-test for tools/sign-pack.py using an ephemeral PKCS12 keystore and apksigner."""

import hashlib
import json
import os
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

ROOT = Path(__file__).resolve().parent.parent
SIGN_PACK = ROOT / "tools" / "sign-pack.py"


def main() -> int:
    with tempfile.TemporaryDirectory(prefix="pocketkit-sign-pack-selftest-") as tmpdir:
        tmp = Path(tmpdir)
        ks = tmp / "release.p12"
        env = dict(os.environ)
        env["STORE_PASS"] = "test-store-pass"
        env["KEY_PASS"] = "test-store-pass"

        subprocess.run(
            [
                "keytool",
                "-genkeypair",
                "-keystore",
                str(ks),
                "-storetype",
                "PKCS12",
                "-storepass",
                "test-store-pass",
                "-keypass",
                "test-store-pass",
                "-alias",
                "pocketkit",
                "-keyalg",
                "RSA",
                "-keysize",
                "2048",
                "-validity",
                "30",
                "-dname",
                "CN=PocketKit Test, O=PocketKit, C=CN",
            ],
            check=True,
            stdout=subprocess.DEVNULL,
            stderr=subprocess.DEVNULL,
        )

        android_home = Path(os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT") or "/opt/android-sdk")
        aapt2 = sorted((android_home / "build-tools").iterdir(), reverse=True)[0] / "aapt2"
        android_jar = sorted((android_home / "platforms").iterdir(), reverse=True)[0] / "android.jar"

        manifest_xml = tmp / "AndroidManifest.xml"
        manifest_xml.write_text(
            '<?xml version="1.0" encoding="utf-8"?>\n'
            '<manifest xmlns:android="http://schemas.android.com/apk/res/android"\n'
            '    package="cn.xianhua.pocketkit.pack.sample"\n'
            '    android:versionCode="2"\n'
            '    android:versionName="1.0.0">\n'
            '    <uses-sdk android:minSdkVersion="26" android:targetSdkVersion="36" />\n'
            '</manifest>\n',
            encoding="utf-8",
        )

        unsigned_apk = tmp / "sample-pack-unsigned.apk"
        subprocess.run(
            [
                str(aapt2),
                "link",
                "-I",
                str(android_jar),
                "--manifest",
                str(manifest_xml),
                "-o",
                str(unsigned_apk),
            ],
            check=True,
        )
        with zipfile.ZipFile(unsigned_apk, "a") as zf:
            zf.writestr("classes.dex", b"dex\n035\x00" + b"\x00" * 64)
            zf.writestr("META-INF/CERT.SF", b"stale debug signature")

        meta_file = tmp / "sample-pack.pack-meta.json"
        meta_file.write_text(
            json.dumps(
                {
                    "packId": "sample-pack",
                    "packApiVersion": 1,
                    "minBaseVersionCode": 61,
                    "packVersionCode": 2,
                    "entryClass": "cn.xianhua.pocketkit.pack.SampleEntry",
                }
            ),
            encoding="utf-8",
        )

        signed_apk = tmp / "sample-pack-signed.apk"
        subprocess.run(
            [
                sys.executable,
                str(SIGN_PACK),
                "--input",
                str(unsigned_apk),
                "--metadata",
                str(meta_file),
                "--output",
                str(signed_apk),
                "--keystore",
                str(ks),
                "--ks-type",
                "PKCS12",
                "--key-alias",
                "pocketkit",
                "--ks-pass",
                "env:STORE_PASS",
                "--key-pass",
                "env:KEY_PASS",
            ],
            check=True,
            env=env,
        )

        sidecar = Path(f"{signed_apk}.sha256")
        assert signed_apk.is_file(), "signed pack APK not created"
        assert sidecar.is_file(), "sha256 sidecar not created"

        actual_sha = hashlib.sha256(signed_apk.read_bytes()).hexdigest()
        sidecar_sha = sidecar.read_text(encoding="utf-8").strip()
        assert actual_sha == sidecar_sha, f"sha256 mismatch: {actual_sha} != {sidecar_sha}"

        with zipfile.ZipFile(signed_apk, "r") as zf:
            names = set(zf.namelist())
            assert "assets/pocketkit-pack.json" in names, "embedded pack metadata missing"
            embedded = json.loads(zf.read("assets/pocketkit-pack.json").decode("utf-8"))
            assert embedded["packId"] == "sample-pack"
            assert embedded["packApiVersion"] == 1
            assert embedded["minBaseVersionCode"] == 61
            assert embedded["packVersionCode"] == 2

        print("PASS: tools/pack-sign-selftest.py")
    return 0


if __name__ == "__main__":
    sys.exit(main())
