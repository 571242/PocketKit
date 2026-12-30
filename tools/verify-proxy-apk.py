#!/usr/bin/env python3
"""Verify packaged proxy/UVC native libraries and all native libraries' 16 KB APK/ELF alignment."""
from pathlib import Path
import argparse, hashlib, struct, zipfile

PROXY_REQUIRED_LIBS = ('libbox.so',)
UVC_REQUIRED_LIBS = (
    'libUVCCamera.so',
    'libuvc.so',
    'libusb100.so',
    'libjpeg-turbo1500.so',
)
PROXY_DEX_MARKER = b'Lcn/xianhua/pocketkit/proxy/ProxyPlatform;'
UVC_DEX_MARKER = b'Lcn/xianhua/pocketkit/UvcMonitorActivity;'


def load_alignments(data):
    if data[:4] != b'\x7fELF': raise AssertionError('Not ELF')
    endian = '<' if data[5] == 1 else '>'
    if data[4] == 2:
        offset = struct.unpack_from(endian+'Q', data, 32)[0]
        size, count = struct.unpack_from(endian+'HH', data, 54)
        align_offset, fmt = 48, 'Q'
    else:
        offset = struct.unpack_from(endian+'I', data, 28)[0]
        size, count = struct.unpack_from(endian+'HH', data, 42)
        align_offset, fmt = 28, 'I'
    return [struct.unpack_from(endian+fmt, data, offset+i*size+align_offset)[0]
            for i in range(count) if struct.unpack_from(endian+'I', data, offset+i*size)[0] == 1]


def verify(apk, require_libs=(), require_uvc=False):
    apk = Path(apk)
    with zipfile.ZipFile(apk) as archive, apk.open('rb') as stream:
        names = archive.namelist()
        dex_bytes = [archive.read(name) for name in names if name.startswith('classes') and name.endswith('.dex')]
        assert any(PROXY_DEX_MARKER in data for data in dex_bytes), 'missing ProxyPlatform in DEX'
        has_uvc_dex = any(UVC_DEX_MARKER in data for data in dex_bytes)

        required_libs = list(PROXY_REQUIRED_LIBS)
        if require_uvc or has_uvc_dex:
            for lib in UVC_REQUIRED_LIBS:
                if lib not in required_libs:
                    required_libs.append(lib)
        for lib in require_libs:
            if lib not in required_libs:
                required_libs.append(lib)

        abis = {name.split('/')[1] for name in names if name.startswith('lib/') and name.endswith('.so')}
        assert abis == {'arm64-v8a', 'armeabi-v7a'}, abis
        for abi in sorted(abis):
            for library in required_libs:
                assert f'lib/{abi}/{library}' in names, (abi, library)
        checked = 0
        for item in archive.infolist():
            if not item.filename.startswith('lib/') or not item.filename.endswith('.so'): continue
            if '/arm64-v8a/' in item.filename:
                alignments = load_alignments(archive.read(item))
                assert alignments and min(alignments) >= 16384, item.filename
                checked += 1
            if item.compress_type == zipfile.ZIP_STORED:
                stream.seek(item.header_offset)
                header = stream.read(30)
                name_size, extra_size = struct.unpack_from('<HH', header, 26)
                assert (item.header_offset + 30 + name_size + extra_size) % 16384 == 0, item.filename
        forbidden = [name for name in names if any(part.lower() in {'.scratch','.git','private'} for part in name.split('/')) or name.lower().endswith(('.key','.keystore','.jks'))]
        assert not forbidden, forbidden
        assert 'assets/GPL-3.0.txt' in names
    digest = hashlib.sha256(apk.read_bytes()).hexdigest()
    uvc_note = ', UVC native libraries' if (require_uvc or has_uvc_dex) else ''
    print(f'PASS: ARM ABIs, real proxy core{uvc_note}, {checked} ARM64 ELF libraries, 16 KB APK alignment, license and no private archive members')
    print(f'SHA256: {digest}')
    return digest


if __name__ == '__main__':
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument('apk', type=Path)
    parser.add_argument('--require-lib', action='append', default=[], help='Additional .so library required in both arm64-v8a and armeabi-v7a (repeatable)')
    parser.add_argument('--require-uvc', action='store_true', help='Require bundled UVC native libraries (libUVCCamera.so, libuvc.so, libusb100.so, libjpeg-turbo1500.so) in both ARM ABIs')
    args = parser.parse_args()
    verify(args.apk, require_libs=args.require_lib, require_uvc=args.require_uvc)
