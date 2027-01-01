#!/usr/bin/env python3
import argparse, json, pathlib, re, shutil, struct, subprocess, zipfile, xml.etree.ElementTree as ET

ANDROID_NS = 'http://schemas.android.com/apk/res/android'
_SCHEME_LINE_RE = re.compile(
    r'^Verified using v([123]) scheme(?:\s*\([^)]*\))?:\s*(true|false)\s*$',
    re.IGNORECASE,
)
_SIGNER_SHA256_RE = re.compile(
    r'^Signer #(\d+) certificate SHA-256 digest:\s*([0-9a-fA-F:\s]+?)\s*$'
)
_NUM_SIGNERS_RE = re.compile(r'^Number of signers:\s*(\d+)\s*$')


def normalize_sha256(value):
    """Normalize a SHA-256 hex digest (lowercase, no colons/whitespace) and validate length."""
    if not isinstance(value, str):
        raise AssertionError('certificate SHA-256 digest must be a string')
    normalized = re.sub(r'[:\s]+', '', value).lower()
    if not re.fullmatch(r'[0-9a-f]{64}', normalized):
        raise AssertionError(f'invalid SHA-256 digest format: {value!r}')
    return normalized


def verify_non_debuggable_manifest(doc):
    """Fail closed if the merged manifest is missing <application> or sets android:debuggable=true."""
    app = doc.find('application')
    if app is None:
        raise AssertionError('merged manifest is missing <application> element')
    raw = app.get(f'{{{ANDROID_NS}}}debuggable')
    if raw is not None and raw.strip().lower() == 'true':
        raise AssertionError('release manifest must not set android:debuggable="true"')


def parse_apksigner_output(output):
    """Parse apksigner verify --verbose --print-certs stdout into schemes and signer digests."""
    schemes = {'v1': None, 'v2': None, 'v3': None}
    signer_digests = {}
    num_signers = None
    for line in output.splitlines():
        stripped = line.strip()
        m = _SCHEME_LINE_RE.match(stripped)
        if m:
            schemes[f'v{m.group(1)}'] = m.group(2).lower() == 'true'
            continue
        m = _SIGNER_SHA256_RE.match(stripped)
        if m:
            signer_digests[int(m.group(1))] = normalize_sha256(m.group(2))
            continue
        m = _NUM_SIGNERS_RE.match(stripped)
        if m:
            num_signers = int(m.group(1))
    return {
        'v1': schemes['v1'],
        'v2': schemes['v2'],
        'v3': schemes['v3'],
        'signer_digests': signer_digests,
        'num_signers': num_signers,
    }


def verify_apksigner_result(
    output,
    expected_cert_sha256=None,
    require_v1=True,
    require_v2=True,
    require_v3=True,
):
    """Assert required signature schemes and signer certificate SHA-256 digest."""
    parsed = parse_apksigner_output(output)
    if require_v1 and parsed['v1'] is not True:
        raise AssertionError(f"APK missing required v1 signature scheme (parsed v1={parsed['v1']})")
    if require_v2 and parsed['v2'] is not True:
        raise AssertionError(f"APK missing required v2 signature scheme (parsed v2={parsed['v2']})")
    if require_v3 and parsed['v3'] is not True:
        raise AssertionError(f"APK missing required v3 signature scheme (parsed v3={parsed['v3']})")
    if parsed['num_signers'] is not None and parsed['num_signers'] != 1:
        raise AssertionError(f"expected exactly 1 APK signer, got {parsed['num_signers']}")
    digests = parsed['signer_digests']
    if 1 not in digests or len(digests) != 1:
        raise AssertionError(f'expected exactly 1 signer certificate SHA-256 digest, got {digests}')
    if expected_cert_sha256 is not None:
        expected = normalize_sha256(expected_cert_sha256)
        actual = digests[1]
        if actual != expected:
            raise AssertionError(
                f'APK signer certificate SHA-256 mismatch: actual={actual}, expected={expected}'
            )
    return parsed


def verify_apk_signature(
    apk_path,
    apksigner_bin=None,
    expected_cert_sha256=None,
    min_sdk_version=26,
    require_v1=True,
):
    """Run apksigner verify fail-closed and assert V1/V2/V3 schemes and expected SHA-256."""
    binary = apksigner_bin or shutil.which('apksigner')
    if not binary:
        raise AssertionError('apksigner executable not found; failing closed')

    def _run_once(sdk_version, check_v1):
        cmd = [
            str(binary),
            'verify',
            '--verbose',
            '--print-certs',
            '--min-sdk-version',
            str(sdk_version),
            str(apk_path),
        ]
        try:
            proc = subprocess.run(cmd, capture_output=True, text=True)
        except OSError as exc:
            raise AssertionError(f'failed to execute apksigner ({binary}): {exc}') from exc
        if proc.returncode != 0:
            detail = (proc.stderr or proc.stdout or '').strip()
            raise AssertionError(
                f'apksigner verify failed (exit {proc.returncode}, minSdk={sdk_version}): {detail}'
            )
        return verify_apksigner_result(
            proc.stdout,
            expected_cert_sha256=expected_cert_sha256,
            require_v1=check_v1,
            require_v2=True,
            require_v3=True,
        )

    if require_v1 and min_sdk_version > 23:
        # apksigner skips v1 verification when --min-sdk-version >= 24; run <=23 to verify V1+V2+V3
        # and also run --min-sdk-version <min_sdk_version> to confirm target minSdk compatibility.
        result = _run_once(23, True)
        _run_once(min_sdk_version, False)
        return result
    return _run_once(min_sdk_version, require_v1)


def forbidden_archive_members(names):
    """Return (member, reason) pairs for archive paths that can leak build secrets."""
    bad = []
    for raw in names:
        normalized = raw.replace('\\', '/')
        parts = [part for part in normalized.split('/') if part not in ('', '.') ]
        lower = [part.lower() for part in parts]
        if any(part == '..' for part in lower):
            bad.append((raw, 'parent traversal'))
            continue
        if lower and (lower[0] in {'build', '.scratch'} or lower[0].startswith('private')):
            bad.append((raw, 'root-level build/.scratch/private member'))
            continue
        if any('.jks' in part or '.keystore' in part for part in lower):
            bad.append((raw, 'keystore material'))
    return bad

def main():
    ap = argparse.ArgumentParser(description='Verify a completed PocketKit release; never builds or copies artifacts.')
    ap.add_argument('--apk', type=pathlib.Path, required=True)
    ap.add_argument('--manifest', type=pathlib.Path, required=True)
    ap.add_argument('--catalog', type=pathlib.Path, required=True)
    ap.add_argument('--coverage', type=pathlib.Path, required=True, help='JSON produced after final compiled-class reflection coverage')
    ap.add_argument('--version-name', default='0.2.0', help='Expected versionName (default keeps the legacy release gate)')
    ap.add_argument('--version-code', default='8', help='Expected versionCode (default keeps the legacy release gate)')
    ap.add_argument('--abis', nargs='+', default=['arm64-v8a', 'armeabi-v7a'], help='Expected packaged device ABIs')
    ap.add_argument('--require-non-debuggable', action='store_true', help='Fail if merged manifest sets android:debuggable="true"')
    ap.add_argument('--apksigner', default=None, help='Path to apksigner executable for APK signature verification')
    ap.add_argument('--expected-cert-sha256', default=None, help='Expected release signer certificate SHA-256 digest')
    ap.add_argument('--min-sdk-version', type=int, default=26, help='Minimum SDK version for apksigner verify (default: 26)')
    args = ap.parse_args()
    for path in (args.apk, args.manifest, args.catalog, args.coverage):
        if not path.is_file(): raise SystemExit(f'FAIL: missing required final-build evidence: {path}')
    doc = ET.parse(args.manifest).getroot()
    assert doc.get('{%s}versionCode' % ANDROID_NS) == str(args.version_code), f'versionCode is not {args.version_code}'
    assert doc.get('{%s}versionName' % ANDROID_NS) == args.version_name, f'versionName is not {args.version_name}'
    if args.require_non_debuggable:
        verify_non_debuggable_manifest(doc)
    catalog = json.loads(args.catalog.read_text(encoding='utf-8'))
    ids = {str(row['id']) for row in catalog}
    coverage = json.loads(args.coverage.read_text(encoding='utf-8'))
    supported = {str(x) for x in coverage.get('supportedIds', [])}
    if not supported: raise AssertionError('coverage has no supportedIds; compiled reflection evidence is required')
    assert supported == ids, f'compiled support mismatch missing={sorted(ids-supported)} extra={sorted(supported-ids)}'
    assert coverage.get('source') == 'compiled-reflection', 'coverage is not compiled reflection evidence'
    removed = {'009','093','098','099','110','112','049'}
    restored = {'010','022','072','095','097','106','111','113'}
    assert not (ids & removed), f'removed IDs still in source catalog: {sorted(ids & removed)}'
    assert restored.issubset(ids), f'restored tool IDs missing from source catalog: {sorted(restored - ids)}'
    assert '034' in ids, '034 (OCR) must be present in final catalog'
    with zipfile.ZipFile(args.apk) as z, args.apk.open('rb') as stream:
        names = z.namelist()
        apk_catalog = json.loads(z.read('assets/selected-tools.json').decode('utf-8'))
        assert apk_catalog == catalog, 'APK selected-tools.json differs from source catalog'
        apk_ids = {str(row['id']) for row in apk_catalog}
        assert not (apk_ids & removed), f'removed IDs in APK catalog: {sorted(apk_ids & removed)}'
        assert restored.issubset(apk_ids), f'restored tool IDs missing from APK catalog: {sorted(restored - apk_ids)}'
        assert '034' in apk_ids, '034 (OCR) missing from APK catalog'
        dex = [n for n in names if n.startswith('classes') and n.endswith('.dex') and '/' not in n]
        assert dex and 'classes.dex' in dex, 'missing DEX'
        assert any(b'Lcn/xianhua/pocketkit/MainActivity;' in z.read(n) for n in dex), 'missing launcher class'
        assert any(b'Lcn/xianhua/pocketkit/MlKitBootstrap;' in z.read(n) for n in dex), 'missing MLKit bootstrap class'
        abis = {n.split('/')[1] for n in names if n.startswith('lib/') and n.endswith('.so')}
        assert abis == set(args.abis), f'ABI set mismatch: {abis}, expected {args.abis}'
        for info in z.infolist():
            if info.filename.startswith('lib/') and info.filename.endswith('.so') and info.compress_type == zipfile.ZIP_STORED:
                stream.seek(info.header_offset); header = stream.read(30); name_len, extra_len = struct.unpack_from('<HH', header, 26)
                assert (info.header_offset + 30 + name_len + extra_len) % 16384 == 0, f'16KiB alignment: {info.filename}'
        forbidden = forbidden_archive_members(names)
        if forbidden:
            details = ', '.join(f'{name} ({reason})' for name, reason in forbidden)
            raise AssertionError(f'forbidden release archive member(s): {details}')
    if args.apksigner is not None or args.expected_cert_sha256 is not None:
        verify_apk_signature(
            args.apk,
            apksigner_bin=args.apksigner,
            expected_cert_sha256=args.expected_cert_sha256,
            min_sdk_version=args.min_sdk_version,
            require_v1=True,
        )
    print(f'PASS: PocketKit {args.version_name}/code{args.version_code}; catalog={len(ids)} supported={len(supported)}; archive and alignment checks passed')

if __name__ == '__main__': main()
