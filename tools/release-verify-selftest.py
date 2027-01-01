#!/usr/bin/env python3
import importlib.util
import pathlib
import stat
import tempfile
import xml.etree.ElementTree as ET

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("release_verify", ROOT / "tools" / "release-verify.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)

EXPECTED_SHA = "36c01869c597c6a4a8db26612e75a2939d29ac2b2beca788b4c0f37fcb6347a4"
WRONG_SHA = "0000000000000000000000000000000000000000000000000000000000000000"


def assert_raises(exc_type, fn, *args, **kwargs):
    try:
        fn(*args, **kwargs)
    except exc_type:
        return
    raise AssertionError(f"Expected {exc_type.__name__} from {fn.__name__}")


# 1. Existing archive member checks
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

# 2. Manifest non-debuggable checks
manifest_debuggable = ET.fromstring(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
    '<application android:debuggable="true"/></manifest>'
)
assert_raises(AssertionError, module.verify_non_debuggable_manifest, manifest_debuggable)

manifest_debuggable_upper = ET.fromstring(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
    '<application android:debuggable="TRUE"/></manifest>'
)
assert_raises(AssertionError, module.verify_non_debuggable_manifest, manifest_debuggable_upper)

manifest_no_app = ET.fromstring(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android"/>'
)
assert_raises(AssertionError, module.verify_non_debuggable_manifest, manifest_no_app)

manifest_non_debuggable = ET.fromstring(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
    '<application android:debuggable="false"/></manifest>'
)
module.verify_non_debuggable_manifest(manifest_non_debuggable)

manifest_default = ET.fromstring(
    '<manifest xmlns:android="http://schemas.android.com/apk/res/android">'
    '<application/></manifest>'
)
module.verify_non_debuggable_manifest(manifest_default)

# 3. SHA-256 normalization checks
colon_upper = ":".join(EXPECTED_SHA[i : i + 2].upper() for i in range(0, len(EXPECTED_SHA), 2))
assert module.normalize_sha256(f"  {colon_upper}  ") == EXPECTED_SHA
assert_raises(AssertionError, module.normalize_sha256, "not-a-sha256")
assert_raises(AssertionError, module.normalize_sha256, "abcd")

# 4. Valid V1+V2+V3 apksigner output (real build-tools parenthetical format & short format)
valid_apksigner_output = f"""Verifies
Verified using v1 scheme (JAR signing): true
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): true
Verified using v3.1 scheme (APK Signature Scheme v3.1): false
Number of signers: 1
Signer #1 certificate DN: CN=PocketKit
Signer #1 certificate SHA-256 digest: {EXPECTED_SHA}
"""
parsed = module.verify_apksigner_result(valid_apksigner_output, expected_cert_sha256=colon_upper)
assert parsed["v1"] is True and parsed["v2"] is True and parsed["v3"] is True
assert parsed["signer_digests"][1] == EXPECTED_SHA

short_format_output = f"""Verifies
Verified using v1 scheme: true
Verified using v2 scheme: true
Verified using v3 scheme: true
Signer #1 certificate SHA-256 digest: {EXPECTED_SHA}
"""
module.verify_apksigner_result(short_format_output, expected_cert_sha256=EXPECTED_SHA)

# 5. Wrong certificate SHA-256 rejection
assert_raises(
    AssertionError,
    module.verify_apksigner_result,
    valid_apksigner_output,
    expected_cert_sha256=WRONG_SHA,
)

# 6. Missing or false V1, V2, or V3 scheme rejection
missing_v1 = valid_apksigner_output.replace(
    "Verified using v1 scheme (JAR signing): true",
    "Verified using v1 scheme (JAR signing): false",
)
assert_raises(AssertionError, module.verify_apksigner_result, missing_v1, expected_cert_sha256=EXPECTED_SHA)

missing_v2 = valid_apksigner_output.replace(
    "Verified using v2 scheme (APK Signature Scheme v2): true",
    "Verified using v2 scheme (APK Signature Scheme v2): false",
)
assert_raises(AssertionError, module.verify_apksigner_result, missing_v2, expected_cert_sha256=EXPECTED_SHA)

missing_v3 = valid_apksigner_output.replace(
    "Verified using v3 scheme (APK Signature Scheme v3): true",
    "Verified using v3 scheme (APK Signature Scheme v3): false",
)
assert_raises(AssertionError, module.verify_apksigner_result, missing_v3, expected_cert_sha256=EXPECTED_SHA)

# 7. Fail-closed apksigner invocation checks (missing binary, non-zero exit, and dual minSdk verification)
with tempfile.TemporaryDirectory() as tmp:
    tmp_path = pathlib.Path(tmp)
    fake_apk = tmp_path / "app.apk"
    fake_apk.write_bytes(b"PK\x05\x06" + b"\x00" * 18)

    # Missing binary fails closed
    assert_raises(
        AssertionError,
        module.verify_apk_signature,
        fake_apk,
        apksigner_bin=str(tmp_path / "does-not-exist-apksigner"),
        expected_cert_sha256=EXPECTED_SHA,
    )

    # Non-zero exit fails closed
    fail_script = tmp_path / "apksigner-fail"
    fail_script.write_text("#!/bin/sh\necho 'DOES NOT VERIFY' >&2\nexit 1\n", encoding="utf-8")
    fail_script.chmod(fail_script.stat().st_mode | stat.S_IXUSR)
    assert_raises(
        AssertionError,
        module.verify_apk_signature,
        fake_apk,
        apksigner_bin=str(fail_script),
        expected_cert_sha256=EXPECTED_SHA,
    )

    # Passing fake apksigner that mimics real apksigner: v1=true for minSdk<=23, v1=false for minSdk>=24
    log_file = tmp_path / "invocations.log"
    ok_script = tmp_path / "apksigner-ok"
    ok_script.write_text(
        f"""#!/bin/sh
echo "$@" >> "{log_file}"
SDK=26
while [ "$#" -gt 0 ]; do
  if [ "$1" = "--min-sdk-version" ]; then
    SDK="$2"
    shift 2
  else
    shift 1
  fi
done
V1=false
if [ "$SDK" -le 23 ]; then
  V1=true
fi
cat <<EOF
Verifies
Verified using v1 scheme (JAR signing): $V1
Verified using v2 scheme (APK Signature Scheme v2): true
Verified using v3 scheme (APK Signature Scheme v3): true
Number of signers: 1
Signer #1 certificate SHA-256 digest: {EXPECTED_SHA}
EOF
""",
        encoding="utf-8",
    )
    ok_script.chmod(ok_script.stat().st_mode | stat.S_IXUSR)
    res = module.verify_apk_signature(
        fake_apk,
        apksigner_bin=str(ok_script),
        expected_cert_sha256=EXPECTED_SHA,
        min_sdk_version=26,
    )
    assert res["v1"] is True and res["v2"] is True and res["v3"] is True
    calls = log_file.read_text(encoding="utf-8").splitlines()
    assert len(calls) == 2, f"expected 2 apksigner verify calls (minSdk 23 and 26), got {calls}"
    assert "--min-sdk-version 23" in calls[0], calls
    assert "--min-sdk-version 26" in calls[1], calls

print(
    "PASS: release-verify selftest passed (archive classifier, non-debuggable manifest, "
    "V1/V2/V3 apksigner verification, SHA-256 pinning, and fail-closed execution)"
)
