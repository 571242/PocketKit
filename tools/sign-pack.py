#!/usr/bin/env python3
"""Embed signed pack metadata and sign a PocketKit tool pack APK using apksigner.

Matches the release.yml signing flow (zipalign -f -P 16 4 + apksigner sign + verify + sha256)
so tool packs reuse the existing POCKETKIT_KEYSTORE_B64 release keystore (or a local debug
keystore during development).
"""

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import tempfile
import zipfile
from pathlib import Path

PACK_META_ENTRY = "assets/pocketkit-pack.json"
PACK_ID_RE = re.compile(r"^[a-z0-9][a-z0-9._-]{0,63}$")
ENTRY_CLASS_RE = re.compile(r"^[A-Za-z_][A-Za-z0-9_]*(\.[A-Za-z_][A-Za-z0-9_]*)+$")
SIG_META_INF_RE = re.compile(r"^META-INF/([^/]+\.(SF|RSA|DSA|EC)|MANIFEST\.MF)$", re.IGNORECASE)


def find_build_tools_bin(name: str, explicit_dir: str | None) -> str:
    if explicit_dir:
        candidate = Path(explicit_dir) / name
        if candidate.is_file():
            return str(candidate)
        raise FileNotFoundError(f"{name} not found in {explicit_dir}")

    android_home = os.environ.get("ANDROID_HOME") or os.environ.get("ANDROID_SDK_ROOT")
    if android_home:
        bt_root = Path(android_home) / "build-tools"
        if bt_root.is_dir():
            versions = sorted((p for p in bt_root.iterdir() if p.is_dir()), reverse=True)
            for ver_dir in versions:
                candidate = ver_dir / name
                if candidate.is_file():
                    return str(candidate)

    found = shutil.which(name)
    if found:
        return found
    raise FileNotFoundError(f"Could not locate Android build-tools binary: {name}")


def validate_metadata(meta: dict) -> dict:
    pack_id = meta.get("packId")
    if not isinstance(pack_id, str) or not PACK_ID_RE.match(pack_id):
        raise ValueError(f"Invalid packId: {pack_id!r}")

    cleaned = {"packId": pack_id}
    for key in ("packApiVersion", "minBaseVersionCode", "packVersionCode"):
        val = meta.get(key)
        if not isinstance(val, int) or isinstance(val, bool) or val <= 0:
            raise ValueError(f"{key} must be a positive integer, got {val!r}")
        cleaned[key] = val

    entry_class = meta.get("entryClass")
    if entry_class is not None and entry_class != "":
        if not isinstance(entry_class, str) or not ENTRY_CLASS_RE.match(entry_class):
            raise ValueError(f"Invalid entryClass: {entry_class!r}")
        cleaned["entryClass"] = entry_class

    return cleaned


def rebuild_unsigned_with_metadata(src_apk: Path, dst_apk: Path, metadata: dict) -> None:
    meta_bytes = (json.dumps(metadata, sort_keys=True, separators=(",", ":")) + "\n").encode("utf-8")
    with zipfile.ZipFile(src_apk, "r") as zin, zipfile.ZipFile(dst_apk, "w") as zout:
        seen = set()
        for info in zin.infolist():
            name = info.filename
            if SIG_META_INF_RE.match(name) or name == PACK_META_ENTRY:
                continue
            if name in seen:
                raise ValueError(f"Input archive contains duplicate entry: {name}")
            seen.add(name)
            data = zin.read(info.filename)
            new_info = zipfile.ZipInfo(filename=info.filename, date_time=info.date_time)
            new_info.compress_type = info.compress_type
            new_info.external_attr = info.external_attr
            zout.writestr(new_info, data)
        meta_info = zipfile.ZipInfo(filename=PACK_META_ENTRY, date_time=(2026, 1, 1, 0, 0, 0))
        meta_info.compress_type = zipfile.ZIP_DEFLATED
        zout.writestr(meta_info, meta_bytes)


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as f:
        while True:
            chunk = f.read(65536)
            if not chunk:
                break
            h.update(chunk)
    return h.hexdigest()


def main() -> int:
    parser = argparse.ArgumentParser(description="Embed pack metadata and sign a PocketKit tool pack APK.")
    parser.add_argument("--input", required=True, help="Unsigned or debug-signed input pack .apk")
    parser.add_argument("--output", required=True, help="Signed output pack .apk path")
    parser.add_argument("--metadata", help="Path to JSON metadata file (packId, packApiVersion, minBaseVersionCode, packVersionCode)")
    parser.add_argument("--pack-id", help="Override or supply packId")
    parser.add_argument("--pack-api-version", type=int, help="Override or supply packApiVersion")
    parser.add_argument("--min-base-version-code", type=int, help="Override or supply minBaseVersionCode")
    parser.add_argument("--pack-version-code", type=int, help="Override or supply packVersionCode")
    parser.add_argument("--entry-class", help="Optional pack entry class FQCN")
    parser.add_argument("--keystore", required=True, help="Path to PKCS12 or JKS keystore")
    parser.add_argument("--ks-type", default="PKCS12", help="Keystore type (default: PKCS12)")
    parser.add_argument("--key-alias", required=True, help="Signing key alias")
    parser.add_argument("--ks-pass", default="env:STORE_PASS", help="apksigner --ks-pass value (default: env:STORE_PASS)")
    parser.add_argument("--key-pass", default="env:KEY_PASS", help="apksigner --key-pass value (default: env:KEY_PASS)")
    parser.add_argument("--build-tools", help="Explicit Android build-tools directory")
    args = parser.parse_args()

    meta: dict = {}
    if args.metadata:
        meta = json.loads(Path(args.metadata).read_text(encoding="utf-8"))
    if args.pack_id is not None:
        meta["packId"] = args.pack_id
    if args.pack_api_version is not None:
        meta["packApiVersion"] = args.pack_api_version
    if args.min_base_version_code is not None:
        meta["minBaseVersionCode"] = args.min_base_version_code
    if args.pack_version_code is not None:
        meta["packVersionCode"] = args.pack_version_code
    if args.entry_class is not None:
        meta["entryClass"] = args.entry_class

    cleaned_meta = validate_metadata(meta)
    src_apk = Path(args.input).resolve()
    out_apk = Path(args.output).resolve()
    out_apk.parent.mkdir(parents=True, exist_ok=True)

    zipalign = find_build_tools_bin("zipalign", args.build_tools)
    apksigner = find_build_tools_bin("apksigner", args.build_tools)

    with tempfile.TemporaryDirectory(prefix="pocketkit-pack-sign-") as tmpdir:
        tmp = Path(tmpdir)
        unsigned_apk = tmp / "unsigned.apk"
        aligned_apk = tmp / "aligned.apk"

        rebuild_unsigned_with_metadata(src_apk, unsigned_apk, cleaned_meta)
        subprocess.run([zipalign, "-f", "-P", "16", "4", str(unsigned_apk), str(aligned_apk)], check=True)
        subprocess.run(
            [
                apksigner,
                "sign",
                "--min-sdk-version",
                "26",
                "--ks",
                args.keystore,
                "--ks-type",
                args.ks_type,
                "--ks-key-alias",
                args.key_alias,
                "--ks-pass",
                args.ks_pass,
                "--key-pass",
                args.key_pass,
                "--out",
                str(out_apk),
                str(aligned_apk),
            ],
            check=True,
        )
        subprocess.run([apksigner, "verify", "--min-sdk-version", "26", "--print-certs", str(out_apk)], check=True)

    digest = sha256_file(out_apk)
    sidecar = Path(f"{out_apk}.sha256")
    sidecar.write_text(f"{digest}\n", encoding="utf-8")
    print(f"PASS: signed pack {out_apk.name} (packId={cleaned_meta['packId']}, v={cleaned_meta['packVersionCode']}, sha256={digest})")
    return 0


if __name__ == "__main__":
    sys.exit(main())
