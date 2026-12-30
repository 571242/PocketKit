#!/usr/bin/env python3
"""Fetch and verify app/libs/uvccamera-1.0.0.aar from a GitHub Release asset."""
from pathlib import Path
import argparse
import hashlib
import os
import shutil
import struct
import sys
import urllib.error
import urllib.request
import zipfile

DEFAULT_REPO = '571242/PocketKit'
DEFAULT_TAG = 'deps-uvccamera-1.0.0'
DEFAULT_ASSET = 'uvccamera-1.0.0.aar'
REQUIRED_ABIS = ('arm64-v8a', 'armeabi-v7a')
REQUIRED_LIBS = (
    'libUVCCamera.so',
    'libuvc.so',
    'libusb100.so',
    'libjpeg-turbo1500.so',
)


def elf_load_alignments(data: bytes) -> list[int]:
    if data[:4] != b'\x7fELF':
        raise AssertionError('Not a valid ELF binary')
    endian = '<' if data[5] == 1 else '>'
    if data[4] == 2:
        phoff = struct.unpack_from(endian + 'Q', data, 32)[0]
        phentsize, phnum = struct.unpack_from(endian + 'HH', data, 54)
        align_off, fmt = 48, 'Q'
    else:
        phoff = struct.unpack_from(endian + 'I', data, 28)[0]
        phentsize, phnum = struct.unpack_from(endian + 'HH', data, 42)
        align_off, fmt = 28, 'I'
    return [
        struct.unpack_from(endian + fmt, data, phoff + i * phentsize + align_off)[0]
        for i in range(phnum)
        if struct.unpack_from(endian + 'I', data, phoff + i * phentsize)[0] == 1
    ]


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(1024 * 1024), b''):
            h.update(chunk)
    return h.hexdigest()


def verify_aar(path: Path, expected_sha256: str | None = None) -> str:
    if not path.is_file():
        raise SystemExit(f'FAIL: missing AAR: {path}')
    actual_sha = sha256_file(path)
    if expected_sha256:
        expected = expected_sha256.strip().split()[0].lower()
        if actual_sha.lower() != expected:
            raise SystemExit(f'FAIL: SHA-256 mismatch for {path}: expected {expected}, got {actual_sha}')
    with zipfile.ZipFile(path) as archive:
        names = set(archive.namelist())
        if 'classes.jar' not in names:
            raise SystemExit(f'FAIL: {path} is missing classes.jar')
        for abi in REQUIRED_ABIS:
            for lib in REQUIRED_LIBS:
                so_name = f'jni/{abi}/{lib}'
                if so_name not in names:
                    raise SystemExit(f'FAIL: {path} is missing {so_name}')
        for lib in REQUIRED_LIBS:
            so_name = f'jni/arm64-v8a/{lib}'
            arm64_so = archive.read(so_name)
            alignments = elf_load_alignments(arm64_so)
            if not alignments or min(alignments) < 16384:
                raise SystemExit(f'FAIL: {so_name} ELF LOAD alignment < 16384: {alignments}')
    return actual_sha


def make_request(url: str) -> urllib.request.Request:
    headers = {'User-Agent': 'PocketKit-fetch-uvccamera/1.0'}
    token = os.environ.get('GITHUB_TOKEN') or os.environ.get('GH_TOKEN')
    if token and url.startswith('https://github.com/'):
        headers['Authorization'] = f'Bearer {token}'
    return urllib.request.Request(url, headers=headers)


def download_optional_text(url: str) -> str | None:
    try:
        with urllib.request.urlopen(make_request(url), timeout=60) as resp:
            return resp.read().decode('utf-8', errors='replace').strip()
    except urllib.error.HTTPError as err:
        if err.code == 404:
            return None
        raise


def download_file(url: str, dest: Path) -> None:
    dest.parent.mkdir(parents=True, exist_ok=True)
    tmp = dest.with_suffix(dest.suffix + '.tmp')
    try:
        with urllib.request.urlopen(make_request(url), timeout=300) as resp, tmp.open('wb') as out:
            shutil.copyfileobj(resp, out, length=1024 * 1024)
        tmp.replace(dest)
    except Exception:
        if tmp.exists():
            tmp.unlink()
        raise


def main() -> int:
    root = Path(__file__).resolve().parents[1]
    ap = argparse.ArgumentParser(description='Fetch and verify PocketKit uvccamera AAR.')
    ap.add_argument('--repo', default=os.environ.get('POCKETKIT_UVCCAMERA_REPO', DEFAULT_REPO))
    ap.add_argument('--tag', default=os.environ.get('POCKETKIT_UVCCAMERA_TAG', DEFAULT_TAG))
    ap.add_argument('--asset', default=os.environ.get('POCKETKIT_UVCCAMERA_ASSET', DEFAULT_ASSET))
    ap.add_argument('--url', default=os.environ.get('POCKETKIT_UVCCAMERA_URL', ''))
    ap.add_argument('--out', type=Path, default=root / 'app' / 'libs' / DEFAULT_ASSET)
    ap.add_argument('--sha256', default=os.environ.get('POCKETKIT_UVCCAMERA_SHA256', ''))
    ap.add_argument('--verify-only', action='store_true')
    ap.add_argument('--force', action='store_true')
    args = ap.parse_args()

    if args.verify_only:
        digest = verify_aar(args.out, args.sha256 or None)
        print(f'PASS: verified {args.out} ({len(REQUIRED_LIBS)} arm64-v8a libs 16 KiB aligned, sha256={digest})')
        return 0

    if args.out.is_file() and not args.force:
        digest = verify_aar(args.out, args.sha256 or None)
        print(f'OK: using existing {args.out} (sha256={digest})')
        return 0

    asset_url = args.url or f'https://github.com/{args.repo}/releases/download/{args.tag}/{args.asset}'
    expected_sha = args.sha256.strip() or None
    if not expected_sha and not args.url:
        sha_url = f'{asset_url}.sha256'
        try:
            expected_sha = download_optional_text(sha_url)
        except urllib.error.URLError as err:
            print(f'WARN: could not fetch checksum from {sha_url}: {err}', file=sys.stderr)

    print(f'Downloading {asset_url} -> {args.out}')
    try:
        download_file(asset_url, args.out)
    except urllib.error.HTTPError as err:
        if err.code == 404:
            print(f'NOT_FOUND: release asset not published yet at {asset_url}', file=sys.stderr)
            return 2
        raise

    digest = verify_aar(args.out, expected_sha)
    print(f'PASS: downloaded and verified {args.out} (sha256={digest})')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
