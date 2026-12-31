#!/usr/bin/env python3
import argparse, hashlib, json, os, pathlib, re, struct, subprocess, tempfile, zipfile, xml.etree.ElementTree as ET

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


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(65536), b''):
            h.update(chunk)
    return h.hexdigest()


def extract_manifest_pack_api_version(manifest_doc: ET.Element, android_ns: str):
    app = manifest_doc.find('application')
    if app is None:
        return None
    for meta in app.findall('meta-data'):
        if meta.get(f'{{{android_ns}}}name') == 'cn.xianhua.pocketkit.PACK_API_VERSION':
            raw = meta.get(f'{{{android_ns}}}value')
            if raw is not None:
                return int(raw)
    return None


def find_apksigner() -> str | None:
    android_home = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
    if android_home:
        bt = pathlib.Path(android_home) / 'build-tools'
        exe = 'apksigner.bat' if os.name == 'nt' else 'apksigner'
        preferred = bt / '36.0.0' / exe
        if preferred.is_file():
            return str(preferred)
        if bt.is_dir():
            for child in sorted(bt.iterdir(), key=lambda p: p.name, reverse=True):
                cand = child / exe
                if cand.is_file():
                    return str(cand)
    return None


def get_apk_signer_sha256(apk_path: pathlib.Path) -> str | None:
    apksigner = find_apksigner()
    if apksigner:
        res = subprocess.run([apksigner, 'verify', '--print-certs', str(apk_path)], capture_output=True, text=True)
        if res.returncode == 0:
            m = re.search(r'SHA-256 digest:\s*([0-9a-fA-F]{64})', res.stdout)
            if m:
                return m.group(1).lower()
    res = subprocess.run(['keytool', '-printcert', '-jarfile', str(apk_path)], capture_output=True, text=True)
    if res.returncode == 0:
        m = re.search(r'SHA256:\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){31})', res.stdout)
        if m:
            return m.group(1).replace(':', '').lower()
    return None


def get_jar_signer_cert_pem_and_sha256(jar_path: pathlib.Path) -> tuple[str, str]:
    verify = subprocess.run(['jarsigner', '-verify', '-verbose', str(jar_path)], capture_output=True, text=True)
    if verify.returncode != 0 or 'jar verified' not in verify.stdout:
        raise AssertionError(f'jarsigner verification failed for {jar_path.name}: {verify.stdout} {verify.stderr}')
    if 'This jar contains unsigned entries' in verify.stdout:
        raise AssertionError(f'{jar_path.name} contains unsigned entries')
    for required_entry in ('classes.dex', 'pack-meta.json'):
        if not re.search(rf'^\s*sm\s+\d+.*\b{re.escape(required_entry)}\s*$', verify.stdout, re.MULTILINE):
            raise AssertionError(f'{jar_path.name} entry {required_entry} is not cryptographically signed')
    info = subprocess.run(['keytool', '-printcert', '-jarfile', str(jar_path)], capture_output=True, text=True)
    if info.returncode != 0:
        raise AssertionError(f'keytool -printcert failed for {jar_path.name}: {info.stderr}')
    m = re.search(r'SHA256:\s*([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){31})', info.stdout)
    if not m:
        raise AssertionError(f'could not extract SHA256 cert fingerprint from {jar_path.name}')
    sha256 = m.group(1).replace(':', '').lower()

    rfc = subprocess.run(['keytool', '-printcert', '-jarfile', str(jar_path), '-rfc'], capture_output=True, text=True)
    if rfc.returncode != 0:
        raise AssertionError(f'keytool -printcert -rfc failed for {jar_path.name}: {rfc.stderr}')
    cert_match = re.search(r'-----BEGIN CERTIFICATE-----.*?-----END CERTIFICATE-----', rfc.stdout, re.DOTALL)
    if not cert_match:
        raise AssertionError(f'could not extract PEM certificate from {jar_path.name}')
    return cert_match.group(0) + '\n', sha256


def verify_manifest_signature(manifest_path: pathlib.Path, sig_path: pathlib.Path, cert_pem: str) -> None:
    if not sig_path.is_file() or sig_path.stat().st_size == 0:
        raise AssertionError(f'missing or empty pack manifest signature: {sig_path}')
    with tempfile.TemporaryDirectory(prefix='pk-verify-sig-') as tmp_dir:
        tmp = pathlib.Path(tmp_dir)
        cert_file = tmp / 'cert.pem'
        pub_file = tmp / 'pub.pem'
        cert_file.write_text(cert_pem, encoding='utf-8')
        pub = subprocess.run(['openssl', 'x509', '-in', str(cert_file), '-pubkey', '-noout'], capture_output=True, text=True)
        if pub.returncode != 0:
            raise AssertionError(f'openssl x509 pubkey extraction failed: {pub.stderr}')
        pub_file.write_text(pub.stdout, encoding='utf-8')
        ver = subprocess.run(
            ['openssl', 'dgst', '-sha256', '-verify', str(pub_file), '-signature', str(sig_path), str(manifest_path)],
            capture_output=True,
            text=True,
        )
        if ver.returncode != 0:
            raise AssertionError(f'packs-manifest.json.sig verification failed: {ver.stdout} {ver.stderr}')


def verify_packs(packs_dir: pathlib.Path, expected_version_name: str, expected_version_code: str,
                 expected_pack_api_version: int | None, require_signed: bool,
                 apk_path: pathlib.Path | None = None, pack_cert_path: pathlib.Path | None = None) -> int:
    manifest_path = packs_dir / 'packs-manifest.json'
    if not manifest_path.is_file():
        raise AssertionError(f'missing packs-manifest.json in {packs_dir}')
    manifest = json.loads(manifest_path.read_text(encoding='utf-8'))
    assert manifest.get('schemaVersion') == 1, f"unexpected packs-manifest schemaVersion: {manifest.get('schemaVersion')}"
    assert manifest.get('appVersionName') == expected_version_name, (
        f"packs-manifest appVersionName mismatch: {manifest.get('appVersionName')} != {expected_version_name}"
    )
    assert str(manifest.get('appVersionCode')) == str(expected_version_code), (
        f"packs-manifest appVersionCode mismatch: {manifest.get('appVersionCode')} != {expected_version_code}"
    )
    manifest_api_ver = manifest.get('packApiVersion')
    assert isinstance(manifest_api_ver, int) and manifest_api_ver >= 1, f'invalid packApiVersion: {manifest_api_ver}'
    if expected_pack_api_version is not None:
        assert manifest_api_ver == expected_pack_api_version, (
            f'packApiVersion mismatch: packs-manifest={manifest_api_ver}, APK manifest={expected_pack_api_version}'
        )

    packs = manifest.get('packs')
    assert isinstance(packs, list) and len(packs) > 0, 'packs-manifest.json must list at least one pack'

    expected_cert_pem = None
    expected_cert_sha256 = manifest.get('signingCertSha256')
    if pack_cert_path is not None:
        if not pack_cert_path.is_file():
            raise AssertionError(f'missing --pack-cert file: {pack_cert_path}')
        expected_cert_pem = pack_cert_path.read_text(encoding='utf-8')
        fp = subprocess.run(
            ['openssl', 'x509', '-in', str(pack_cert_path), '-noout', '-fingerprint', '-sha256'],
            capture_output=True,
            text=True,
            check=True,
        )
        m = re.search(r'([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){31})', fp.stdout)
        assert m, f'could not parse fingerprint from {pack_cert_path}'
        cert_fp = m.group(1).replace(':', '').lower()
        if expected_cert_sha256:
            assert expected_cert_sha256.lower() == cert_fp, 'signingCertSha256 does not match --pack-cert'
        expected_cert_sha256 = cert_fp

    apk_cert_sha256 = None
    if require_signed and apk_path is not None:
        apk_cert_sha256 = get_apk_signer_sha256(apk_path)
        assert apk_cert_sha256, f'could not extract signing certificate SHA-256 from APK {apk_path}'
        if expected_cert_sha256:
            assert expected_cert_sha256.lower() == apk_cert_sha256, (
                f'pack signingCertSha256 ({expected_cert_sha256}) != APK signer ({apk_cert_sha256})'
            )
        expected_cert_sha256 = apk_cert_sha256

    seen_ids = set()
    for entry in packs:
        pack_id = entry['id']
        assert pack_id not in seen_ids, f'duplicate pack id in manifest: {pack_id}'
        seen_ids.add(pack_id)
        assert entry.get('packApiVersion') == manifest_api_ver, f'pack {pack_id} packApiVersion mismatch'
        pack_file = packs_dir / entry['file']
        sha_file = packs_dir / f"{entry['file']}.sha256"
        assert pack_file.is_file(), f'missing pack file: {pack_file}'
        assert sha_file.is_file(), f'missing pack sha256 file: {sha_file}'

        actual_sha = sha256_file(pack_file)
        assert actual_sha == entry['sha256'], f'SHA-256 mismatch for {pack_file.name}: {actual_sha} != {entry["sha256"]}'
        recorded_sha = sha_file.read_text(encoding='utf-8').strip().split()[0]
        assert recorded_sha == actual_sha, f'.sha256 file mismatch for {pack_file.name}: {recorded_sha} != {actual_sha}'
        assert pack_file.stat().st_size == entry['size'], f'size mismatch for {pack_file.name}'

        with zipfile.ZipFile(pack_file, 'r') as pz:
            pnames = pz.namelist()
            bad = forbidden_archive_members(pnames)
            if bad:
                details = ', '.join(f'{name} ({reason})' for name, reason in bad)
                raise AssertionError(f'forbidden pack archive member(s) in {pack_file.name}: {details}')
            assert 'classes.dex' in pnames, f'{pack_file.name} missing classes.dex'
            assert 'pack-meta.json' in pnames, f'{pack_file.name} missing pack-meta.json'
            meta = json.loads(pz.read('pack-meta.json').decode('utf-8'))
            assert meta.get('packId') == pack_id, f'{pack_file.name} pack-meta packId mismatch'
            assert meta.get('packApiVersion') == manifest_api_ver, f'{pack_file.name} pack-meta packApiVersion mismatch'
            assert meta.get('appVersionName') == expected_version_name, f'{pack_file.name} pack-meta versionName mismatch'
            assert str(meta.get('appVersionCode')) == str(expected_version_code), f'{pack_file.name} pack-meta versionCode mismatch'
            assert meta.get('tools') == entry['tools'], f'{pack_file.name} tools list mismatch'
            assert meta.get('entryClasses') == entry['entryClasses'], f'{pack_file.name} entryClasses mismatch'
            dex_bytes = pz.read('classes.dex')
            for tool_id, fqcn in entry['entryClasses'].items():
                descriptor = ('L' + fqcn.replace('.', '/') + ';').encode('utf-8')
                assert descriptor in dex_bytes, f'{pack_file.name} classes.dex missing entry class {fqcn} for tool {tool_id}'

        if require_signed:
            cert_pem, cert_sha = get_jar_signer_cert_pem_and_sha256(pack_file)
            if expected_cert_sha256:
                assert cert_sha == expected_cert_sha256.lower(), (
                    f'{pack_file.name} signer cert ({cert_sha}) != expected ({expected_cert_sha256})'
                )
            else:
                expected_cert_sha256 = cert_sha
            if expected_cert_pem is None:
                expected_cert_pem = cert_pem

    if require_signed:
        assert manifest.get('signed') is True, 'packs-manifest.json is not marked signed=true'
        assert expected_cert_pem is not None, 'could not obtain signing certificate to verify packs-manifest.json.sig'
        verify_manifest_signature(manifest_path, packs_dir / 'packs-manifest.json.sig', expected_cert_pem)

    return len(packs)


def parse_approved_removed_classes(raw_values: list[str] | None) -> list[str]:
    if not raw_values:
        return []
    descriptors = []
    for item in raw_values:
        if item.startswith('@'):
            p = pathlib.Path(item[1:])
            if not p.is_file():
                raise AssertionError(f'missing --approved-removed-classes file: {p}')
            for line in p.read_text(encoding='utf-8').splitlines():
                line = line.strip()
                if line and not line.startswith('#'):
                    descriptors.append(line)
        else:
            for part in item.split(','):
                part = part.strip()
                if part:
                    descriptors.append(part)
    normalized = []
    for d in descriptors:
        if not (d.startswith('L') and d.endswith(';')):
            d = 'L' + d.replace('.', '/') + ';'
        normalized.append(d)
    return normalized


def main():
    ap = argparse.ArgumentParser(description='Verify a completed PocketKit release; never builds or copies artifacts.')
    ap.add_argument('--apk', type=pathlib.Path, required=True)
    ap.add_argument('--manifest', type=pathlib.Path, required=True)
    ap.add_argument('--catalog', type=pathlib.Path, required=True)
    ap.add_argument('--coverage', type=pathlib.Path, required=True, help='JSON produced after final compiled-class reflection coverage')
    ap.add_argument('--version-name', default='0.2.0', help='Expected versionName (default keeps the legacy release gate)')
    ap.add_argument('--version-code', default='8', help='Expected versionCode (default keeps the legacy release gate)')
    ap.add_argument('--abis', nargs='+', default=['arm64-v8a', 'armeabi-v7a'], help='Expected packaged device ABIs')
    ap.add_argument('--packs-dir', type=pathlib.Path, default=None, help='Optional directory containing packs-manifest.json and .pkpack artifacts')
    ap.add_argument('--require-signed-packs', action='store_true', help='Require valid signatures on all .pkpack files and packs-manifest.json.sig')
    ap.add_argument('--pack-cert', type=pathlib.Path, default=None, help='Optional PEM certificate to pin pack signature verification')
    ap.add_argument('--approved-removed-classes', action='append', default=None, help='Owner-approved base-APK class descriptors (or @file) that must be absent from base-APK DEX')
    args = ap.parse_args()
    for path in (args.apk, args.manifest, args.catalog, args.coverage):
        if not path.is_file(): raise SystemExit(f'FAIL: missing required final-build evidence: {path}')
    android = 'http://schemas.android.com/apk/res/android'
    doc = ET.parse(args.manifest).getroot()
    assert doc.get('{%s}versionCode' % android) == str(args.version_code), f'versionCode is not {args.version_code}'
    assert doc.get('{%s}versionName' % android) == args.version_name, f'versionName is not {args.version_name}'
    apk_pack_api_version = extract_manifest_pack_api_version(doc, android)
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
    approved_removed = parse_approved_removed_classes(args.approved_removed_classes)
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
        dex_blobs = [z.read(n) for n in dex]
        assert any(b'Lcn/xianhua/pocketkit/MainActivity;' in blob for blob in dex_blobs), 'missing launcher class'
        assert any(b'Lcn/xianhua/pocketkit/MlKitBootstrap;' in blob for blob in dex_blobs), 'missing MLKit bootstrap class'
        for descriptor in approved_removed:
            raw_desc = descriptor.encode('utf-8')
            assert not any(raw_desc in blob for blob in dex_blobs), (
                f'owner-approved removed class still present in base APK DEX: {descriptor}'
            )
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

    packs_summary = ''
    if args.packs_dir is not None:
        pack_count = verify_packs(
            args.packs_dir,
            args.version_name,
            args.version_code,
            apk_pack_api_version,
            args.require_signed_packs,
            apk_path=args.apk,
            pack_cert_path=args.pack_cert,
        )
        packs_summary = f'; packs={pack_count} (packApiVersion={apk_pack_api_version}, signed={args.require_signed_packs})'
    elif args.require_signed_packs:
        raise AssertionError('--require-signed-packs requires --packs-dir')

    print(f'PASS: PocketKit {args.version_name}/code{args.version_code}; catalog={len(ids)} supported={len(supported)}{packs_summary}; archive and alignment checks passed')

if __name__ == '__main__': main()
