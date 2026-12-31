#!/usr/bin/env python3
"""Collect built .pkpack archives, sign them with the PocketKit release keystore,
emit .pkpack.sha256 digests, generate packs-manifest.json, and sign packs-manifest.json.sig.
"""
import argparse
import hashlib
import json
import os
import pathlib
import re
import secrets
import shutil
import subprocess
import tempfile
import zipfile


def sha256_file(path: pathlib.Path) -> str:
    h = hashlib.sha256()
    with path.open('rb') as f:
        for chunk in iter(lambda: f.read(65536), b''):
            h.update(chunk)
    return h.hexdigest()


def read_pack_meta(pkpack_path: pathlib.Path) -> dict:
    with zipfile.ZipFile(pkpack_path, 'r') as z:
        if 'classes.dex' not in z.namelist():
            raise SystemExit(f'FAIL: {pkpack_path} is missing classes.dex')
        if 'pack-meta.json' not in z.namelist():
            raise SystemExit(f'FAIL: {pkpack_path} is missing pack-meta.json')
        return json.loads(z.read('pack-meta.json').decode('utf-8'))


def discover_built_packs(packs_dir: pathlib.Path) -> list[pathlib.Path]:
    found = sorted(packs_dir.glob('*/build/outputs/pkpack/*.pkpack'))
    if not found:
        raise SystemExit(
            f'FAIL: no built .pkpack archives found under {packs_dir}/*/build/outputs/pkpack/. '
            'Run ./gradlew :packs:media-image-tools:assemblePack :packs:web-query-extras:assemblePack first.'
        )
    return found


def sign_pkpack(pkpack_path: pathlib.Path, keystore: pathlib.Path, alias: str,
                store_pass: str, key_pass: str) -> None:
    env = os.environ.copy()
    env['PK_STORE_PASS'] = store_pass
    env['PK_KEY_PASS'] = key_pass
    cmd = [
        'jarsigner',
        '-keystore', str(keystore),
        '-storetype', 'PKCS12',
        '-storepass:env', 'PK_STORE_PASS',
        '-keypass:env', 'PK_KEY_PASS',
        '-sigalg', 'SHA256withRSA',
        '-digestalg', 'SHA-256',
        str(pkpack_path),
        alias,
    ]
    res = subprocess.run(cmd, env=env, capture_output=True, text=True)
    if res.returncode != 0:
        # Retry without explicit -sigalg in case the keystore uses an EC key.
        cmd_ec = [
            'jarsigner',
            '-keystore', str(keystore),
            '-storetype', 'PKCS12',
            '-storepass:env', 'PK_STORE_PASS',
            '-keypass:env', 'PK_KEY_PASS',
            '-digestalg', 'SHA-256',
            str(pkpack_path),
            alias,
        ]
        res = subprocess.run(cmd_ec, env=env, capture_output=True, text=True)
        if res.returncode != 0:
            raise SystemExit(f'FAIL: jarsigner failed for {pkpack_path}:\n{res.stdout}\n{res.stderr}')


def extract_key_and_cert(keystore: pathlib.Path, alias: str, store_pass: str,
                         key_pass: str, work_dir: pathlib.Path) -> tuple[pathlib.Path, pathlib.Path, str]:
    """Export the target alias into an ephemeral single-entry PKCS12, then extract PEM key/cert and SHA-256."""
    tmp_pass = secrets.token_hex(24)
    single_p12 = work_dir / 'single.p12'
    env = os.environ.copy()
    env['PK_SRC_STORE_PASS'] = store_pass
    env['PK_SRC_KEY_PASS'] = key_pass
    env['PK_TMP_PASS'] = tmp_pass

    res = subprocess.run(
        [
            'keytool', '-importkeystore', '-noprompt',
            '-srckeystore', str(keystore),
            '-srcstoretype', 'PKCS12',
            '-srcalias', alias,
            '-srcstorepass:env', 'PK_SRC_STORE_PASS',
            '-srckeypass:env', 'PK_SRC_KEY_PASS',
            '-destkeystore', str(single_p12),
            '-deststoretype', 'PKCS12',
            '-deststorepass:env', 'PK_TMP_PASS',
            '-destkeypass:env', 'PK_TMP_PASS',
        ],
        env=env,
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        raise SystemExit(f'FAIL: keytool failed exporting alias {alias}:\n{res.stdout}\n{res.stderr}')

    key_pem = work_dir / 'signing.key.pem'
    cert_pem = work_dir / 'signing.cert.pem'

    def run_openssl_pkcs12(extra_args: list[str], out_path: pathlib.Path) -> None:
        base = ['openssl', 'pkcs12', '-in', str(single_p12), '-passin', 'env:PK_TMP_PASS', '-out', str(out_path)]
        r = subprocess.run(base + extra_args, env=env, capture_output=True, text=True)
        if r.returncode != 0:
            r_legacy = subprocess.run(base + ['-legacy'] + extra_args, env=env, capture_output=True, text=True)
            if r_legacy.returncode != 0:
                raise SystemExit(f'FAIL: openssl pkcs12 failed:\n{r.stderr}\n{r_legacy.stderr}')

    run_openssl_pkcs12(['-nocerts', '-nodes'], key_pem)
    run_openssl_pkcs12(['-clcerts', '-nokeys'], cert_pem)

    fp = subprocess.run(
        ['openssl', 'x509', '-in', str(cert_pem), '-noout', '-fingerprint', '-sha256'],
        capture_output=True,
        text=True,
        check=True,
    )
    m = re.search(r'([0-9A-Fa-f]{2}(?::[0-9A-Fa-f]{2}){31})', fp.stdout)
    if not m:
        raise SystemExit(f'FAIL: could not parse certificate SHA-256 fingerprint: {fp.stdout}')
    cert_sha256 = m.group(1).replace(':', '').lower()
    return key_pem, cert_pem, cert_sha256


def sign_manifest(manifest_path: pathlib.Path, sig_path: pathlib.Path, key_pem: pathlib.Path) -> None:
    res = subprocess.run(
        ['openssl', 'dgst', '-sha256', '-sign', str(key_pem), '-out', str(sig_path), str(manifest_path)],
        capture_output=True,
        text=True,
    )
    if res.returncode != 0:
        raise SystemExit(f'FAIL: openssl dgst sign failed for {manifest_path}:\n{res.stderr}')


def main() -> None:
    ap = argparse.ArgumentParser(description='Package and optionally sign PocketKit optional tool packs.')
    ap.add_argument('--packs-dir', type=pathlib.Path, default=pathlib.Path('packs'))
    ap.add_argument('--out-dir', type=pathlib.Path, default=pathlib.Path('dist/packs'))
    ap.add_argument('--version-name', required=True, help='Release app versionName (e.g. 0.27.0)')
    ap.add_argument('--version-code', required=True, type=int, help='Release app versionCode (e.g. 61)')
    ap.add_argument('--pack-api-version', type=int, default=None, help='Expected packApiVersion (defaults to value in pack-meta.json)')
    ap.add_argument('--sign', action='store_true', help='Sign .pkpack archives and packs-manifest.json with PKCS12 keystore')
    ap.add_argument('--keystore', type=pathlib.Path, default=None)
    ap.add_argument('--key-alias', default=None)
    ap.add_argument('--store-pass-env', default='STORE_PASS')
    ap.add_argument('--key-pass-env', default='KEY_PASS')
    args = ap.parse_args()

    built_packs = discover_built_packs(args.packs_dir)
    if args.out_dir.exists():
        shutil.rmtree(args.out_dir)
    args.out_dir.mkdir(parents=True, exist_ok=True)

    store_pass = os.environ.get(args.store_pass_env, '')
    key_pass = os.environ.get(args.key_pass_env, '') or store_pass
    if args.sign:
        if not args.keystore or not args.keystore.is_file():
            raise SystemExit(f'FAIL: --sign requires an existing --keystore file (got {args.keystore})')
        if not args.key_alias:
            raise SystemExit('FAIL: --sign requires --key-alias')
        if not store_pass:
            raise SystemExit(f'FAIL: --sign requires non-empty password in env var {args.store_pass_env}')

    pack_entries = []
    resolved_api_version = args.pack_api_version
    for src in built_packs:
        meta = read_pack_meta(src)
        pack_id = str(meta['packId'])
        api_ver = int(meta['packApiVersion'])
        if resolved_api_version is None:
            resolved_api_version = api_ver
        elif api_ver != resolved_api_version:
            raise SystemExit(
                f'FAIL: pack {pack_id} has packApiVersion={api_ver}, expected {resolved_api_version}'
            )
        if str(meta.get('appVersionName')) != str(args.version_name) or int(meta.get('appVersionCode', -1)) != args.version_code:
            raise SystemExit(
                f'FAIL: pack {pack_id} version mismatch: pack-meta has '
                f"{meta.get('appVersionName')}/code{meta.get('appVersionCode')}, "
                f'expected {args.version_name}/code{args.version_code}'
            )

        out_name = f'PocketKit-pack-{pack_id}-{args.version_name}.pkpack'
        dest = args.out_dir / out_name
        shutil.copy2(src, dest)

        if args.sign:
            sign_pkpack(dest, args.keystore, args.key_alias, store_pass, key_pass)

        digest = sha256_file(dest)
        (args.out_dir / f'{out_name}.sha256').write_text(f'{digest}  {out_name}\n', encoding='utf-8')

        pack_entries.append({
            'id': pack_id,
            'name': meta['name'],
            'description': meta['description'],
            'file': out_name,
            'sha256': digest,
            'size': dest.stat().st_size,
            'packApiVersion': api_ver,
            'tools': list(meta['tools']),
            'entryClasses': dict(meta['entryClasses']),
        })

    manifest = {
        'schemaVersion': 1,
        'packApiVersion': resolved_api_version,
        'appVersionName': args.version_name,
        'appVersionCode': args.version_code,
        'signed': bool(args.sign),
        'packs': pack_entries,
    }

    manifest_path = args.out_dir / 'packs-manifest.json'
    sig_path = args.out_dir / 'packs-manifest.json.sig'

    if args.sign:
        with tempfile.TemporaryDirectory(prefix='pk-pack-sign-') as tmp_dir:
            key_pem, _, cert_sha256 = extract_key_and_cert(
                args.keystore, args.key_alias, store_pass, key_pass, pathlib.Path(tmp_dir)
            )
            manifest['signingCertSha256'] = cert_sha256
            manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
            sign_manifest(manifest_path, sig_path, key_pem)
    else:
        manifest_path.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')

    print(
        f"PASS: built {len(pack_entries)} pack(s) into {args.out_dir} "
        f"(version={args.version_name}/code{args.version_code}, packApiVersion={resolved_api_version}, signed={args.sign})"
    )


if __name__ == '__main__':
    main()
