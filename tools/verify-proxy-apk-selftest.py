#!/usr/bin/env python3
"""Self-test for tools/verify-proxy-apk.py."""
import importlib.util
import pathlib
import struct
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("verify_proxy_apk", ROOT / "tools" / "verify-proxy-apk.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def make_elf64(p_align=16384):
    """Build a minimal valid little-endian ELF64 binary with one PT_LOAD segment."""
    e_ident = b"\x7fELF" + bytes([2, 1, 1]) + b"\x00" * 9
    # ELF64 header (64 bytes): e_phoff=64, e_phentsize=56, e_phnum=1
    ehdr = e_ident + struct.pack(
        "<HHIQQQIHHHHHH",
        3,    # e_type = ET_DYN
        183,  # e_machine = EM_AARCH64
        1,    # e_version
        0,    # e_entry
        64,   # e_phoff
        0,    # e_shoff
        0,    # e_flags
        64,   # e_ehsize
        56,   # e_phentsize
        1,    # e_phnum
        0,    # e_shentsize
        0,    # e_shnum
        0,    # e_shstrndx
    )
    # ELF64 program header (56 bytes): p_type=PT_LOAD (1), p_align at offset 48
    phdr = struct.pack("<IIQQQQQQ", 1, 5, 0, 0, 0, 0, 0, p_align)
    return ehdr + phdr


def make_elf32(p_align=4096):
    """Build a minimal valid little-endian ELF32 binary with one PT_LOAD segment."""
    e_ident = b"\x7fELF" + bytes([1, 1, 1]) + b"\x00" * 9
    # ELF32 header (52 bytes): e_phoff=52, e_phentsize=32, e_phnum=1
    ehdr = e_ident + struct.pack(
        "<HHIIIIIHHHHHH",
        3,   # e_type = ET_DYN
        40,  # e_machine = EM_ARM
        1,   # e_version
        0,   # e_entry
        52,  # e_phoff
        0,   # e_shoff
        0,   # e_flags
        52,  # e_ehsize
        32,  # e_phentsize
        1,   # e_phnum
        0,   # e_shentsize
        0,   # e_shnum
        0,   # e_shstrndx
    )
    # ELF32 program header (32 bytes): p_type=PT_LOAD (1), p_align at offset 28
    phdr = struct.pack("<IIIIIIII", 1, 0, 0, 0, 0, 0, 5, p_align)
    return ehdr + phdr


def write_aligned_stored(zf, name, data, aligned=True):
    info = zipfile.ZipInfo(name)
    info.compress_type = zipfile.ZIP_STORED
    base = zf.fp.tell() + 30 + len(name.encode("utf-8"))
    if aligned:
        pad = (16384 - (base % 16384)) % 16384
    else:
        pad = 1 if (base % 16384) == 0 else 0
    info.extra = b"\x00" * pad
    zf.writestr(info, data, compress_type=zipfile.ZIP_STORED)


def build_apk(
    apk_path,
    arm64_libs,
    armv7_libs,
    include_uvc_dex=False,
    arm64_align_overrides=None,
    unaligned_zip_entry=None,
):
    arm64_align_overrides = arm64_align_overrides or {}
    dex_payload = b"dex\n035\x00" + module.PROXY_DEX_MARKER
    if include_uvc_dex:
        dex_payload += module.UVC_DEX_MARKER

    with zipfile.ZipFile(apk_path, "w") as zf:
        zf.writestr("assets/GPL-3.0.txt", "GNU GENERAL PUBLIC LICENSE Version 3\n")
        zf.writestr("classes.dex", dex_payload)
        for lib in arm64_libs:
            name = f"lib/arm64-v8a/{lib}"
            align = arm64_align_overrides.get(lib, 16384)
            write_aligned_stored(zf, name, make_elf64(align), aligned=(name != unaligned_zip_entry))
        for lib in armv7_libs:
            name = f"lib/armeabi-v7a/{lib}"
            write_aligned_stored(zf, name, make_elf32(4096), aligned=(name != unaligned_zip_entry))


def assert_fails(fn, description):
    try:
        fn()
    except AssertionError:
        return
    raise AssertionError(f"Expected failure: {description}")


def run_tests():
    all_libs = list(module.PROXY_REQUIRED_LIBS) + list(module.UVC_REQUIRED_LIBS)

    with tempfile.TemporaryDirectory(prefix="verify-proxy-apk-selftest-") as td:
        tmp = pathlib.Path(td)

        # 1. Baseline proxy-only APK passes without UVC flag or UvcMonitorActivity in DEX.
        proxy_only = tmp / "proxy-only.apk"
        build_apk(proxy_only, ["libbox.so"], ["libbox.so"], include_uvc_dex=False)
        module.verify(proxy_only)

        # 2. Full UVC APK passes with --require-uvc and via DEX auto-detection.
        uvc_full = tmp / "uvc-full.apk"
        build_apk(uvc_full, all_libs, all_libs, include_uvc_dex=True)
        module.verify(uvc_full)
        module.verify(uvc_full, require_uvc=True)

        # 3. Missing UVC .so in arm64-v8a fails both with require_uvc=True and DEX auto-detection.
        missing_arm64 = tmp / "missing-uvc-arm64.apk"
        build_apk(
            missing_arm64,
            [lib for lib in all_libs if lib != "libuvc.so"],
            all_libs,
            include_uvc_dex=True,
        )
        assert_fails(lambda: module.verify(missing_arm64), "missing libuvc.so in arm64-v8a (DEX auto-detect)")
        assert_fails(lambda: module.verify(missing_arm64, require_uvc=True), "missing libuvc.so in arm64-v8a (require_uvc)")

        # 4. Missing UVC .so in armeabi-v7a fails both with require_uvc=True and DEX auto-detection.
        missing_armv7 = tmp / "missing-uvc-armv7.apk"
        build_apk(
            missing_armv7,
            all_libs,
            [lib for lib in all_libs if lib != "libusb100.so"],
            include_uvc_dex=True,
        )
        assert_fails(lambda: module.verify(missing_armv7), "missing libusb100.so in armeabi-v7a (DEX auto-detect)")
        assert_fails(lambda: module.verify(missing_armv7, require_uvc=True), "missing libusb100.so in armeabi-v7a (require_uvc)")

        # 5. Custom --require-lib rejects missing library and accepts present library.
        assert_fails(
            lambda: module.verify(proxy_only, require_libs=["libUVCCamera.so"]),
            "missing custom --require-lib",
        )
        module.verify(uvc_full, require_libs=["libjpeg-turbo1500.so"])

        # 6. 16 KiB ELF alignment failure on a UVC arm64-v8a library is rejected.
        bad_elf = tmp / "bad-elf-align.apk"
        build_apk(
            bad_elf,
            all_libs,
            all_libs,
            include_uvc_dex=True,
            arm64_align_overrides={"libUVCCamera.so": 4096},
        )
        assert_fails(lambda: module.verify(bad_elf, require_uvc=True), "4 KiB ELF alignment on arm64-v8a libUVCCamera.so")

        # 7. 16 KiB ZIP stored offset misalignment is rejected.
        bad_zip = tmp / "bad-zip-align.apk"
        build_apk(
            bad_zip,
            all_libs,
            all_libs,
            include_uvc_dex=True,
            unaligned_zip_entry="lib/arm64-v8a/libjpeg-turbo1500.so",
        )
        assert_fails(lambda: module.verify(bad_zip, require_uvc=True), "unaligned ZIP_STORED offset on libjpeg-turbo1500.so")


if __name__ == "__main__":
    run_tests()
    print("PASS: verify-proxy-apk enforces UVC native libraries across both ARM ABIs and 16 KiB ELF/APK alignment")
