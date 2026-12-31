#!/usr/bin/env python3
"""Self-test for tools/release-coverage.py."""
import importlib.util
import json
import os
import pathlib
import shutil
import subprocess
import tempfile
import zipfile

ROOT = pathlib.Path(__file__).resolve().parents[1]
spec = importlib.util.spec_from_file_location("release_coverage", ROOT / "tools" / "release-coverage.py")
module = importlib.util.module_from_spec(spec)
spec.loader.exec_module(module)


def resolve_jdk():
    java_home = os.environ.get("JAVA_HOME")
    if java_home and (pathlib.Path(java_home) / "bin" / ("javac.exe" if os.name == "nt" else "javac")).exists():
        return pathlib.Path(java_home)
    javac = shutil.which("javac")
    if javac:
        return pathlib.Path(javac).resolve().parents[1]
    raise AssertionError("JDK (javac) not found in JAVA_HOME or PATH")


def make_jar(jar_path, class_root):
    with zipfile.ZipFile(jar_path, "w") as zf:
        for file_path in sorted(class_root.rglob("*.class")):
            zf.write(file_path, file_path.relative_to(class_root).as_posix())


def make_aar(aar_path, classes_jar_bytes=None):
    with zipfile.ZipFile(aar_path, "w") as zf:
        zf.writestr("AndroidManifest.xml", "<manifest package='com.example.uvc'/>")
        if classes_jar_bytes is not None:
            zf.writestr("classes.jar", classes_jar_bytes)


def test_dynamic_discovery_and_deduplication():
    with tempfile.TemporaryDirectory(prefix="release-coverage-selftest-disc-") as td:
        root = pathlib.Path(td)
        scratch = root / ".scratch"
        libs = root / "app" / "libs"
        ext = root / "external"
        scratch.mkdir(parents=True)
        libs.mkdir(parents=True)
        ext.mkdir(parents=True)

        shared_jar = libs / "shared-1.0.jar"
        shared_jar.write_bytes(b"PK\x05\x06" + b"\x00" * 18)
        ext_jar = ext / "from-tsv.jar"
        ext_jar.write_bytes(b"PK\x05\x06" + b"\x00" * 18)
        uvc_aar = libs / "a-uvccamera-1.0.aar"
        make_aar(uvc_aar, classes_jar_bytes=b"PK\x05\x06" + b"\x00" * 18)
        empty_aar = libs / "b-no-classes.aar"
        make_aar(empty_aar, classes_jar_bytes=None)
        z_jar = libs / "z-extra.jar"
        z_jar.write_bytes(b"PK\x05\x06" + b"\x00" * 18)

        # Non-archive entries and subdirectories must be skipped.
        (libs / "README.txt").write_text("ignore me", encoding="utf-8")
        (libs / "subdir.jar").mkdir()

        artifacts = scratch / "runtime-artifacts.tsv"
        artifacts.write_text(
            "\n".join([
                f"ext:from-tsv:1.0\t{ext_jar}",
                f"local:shared:1.0\t{shared_jar}",
                f"missing:gone:1.0\t{root / 'missing.jar'}",
                "malformed-line-without-tab",
            ]) + "\n",
            encoding="utf-8",
        )

        deps = module.discover_dependencies(root)
        names = [p.name for p in deps]
        assert names == [
            "from-tsv.jar",
            "shared-1.0.jar",
            "a-uvccamera-1.0.aar",
            "b-no-classes.aar",
            "z-extra.jar",
        ], f"unexpected discovered order/dedup: {names}"

        work = root / "work"
        work.mkdir()
        cp_entries = module.build_dependency_classpath(deps, work)
        # b-no-classes.aar has no classes.jar and must be ignored.
        assert len(cp_entries) == 4, cp_entries
        assert any(pathlib.Path(e).name.startswith("dependency-") and e.endswith(".jar") for e in cp_entries), cp_entries
        assert str(ext_jar) in cp_entries
        assert str(shared_jar) in cp_entries
        assert str(z_jar) in cp_entries


def test_probe_dynamic_aar_and_eager_native_rejection():
    jdk = resolve_jdk()
    exe = ".exe" if os.name == "nt" else ""
    javac = str(jdk / f"bin/javac{exe}")

    with tempfile.TemporaryDirectory(prefix="release-coverage-selftest-probe-") as td:
        root = pathlib.Path(td)
        libs = root / "app" / "libs"
        libs.mkdir(parents=True)

        # 1. Build a synthetic UVC dependency AAR with classes.jar.
        dep_src = root / "dep_src" / "com" / "example" / "uvc"
        dep_src.mkdir(parents=True)
        (dep_src / "UvcStub.java").write_text(
            "package com.example.uvc;\n"
            "public final class UvcStub {\n"
            "  public static boolean isReady() { return true; }\n"
            "}\n",
            encoding="utf-8",
        )
        dep_classes = root / "dep_classes"
        dep_classes.mkdir()
        subprocess.run([javac, "-encoding", "UTF-8", "-d", str(dep_classes), str(dep_src / "UvcStub.java")], check=True)
        dep_jar = root / "classes.jar"
        make_jar(dep_jar, dep_classes)
        make_aar(libs / "uvccamera-test.aar", classes_jar_bytes=dep_jar.read_bytes())

        # Create a minimal dummy android.jar so the test works even without ANDROID_HOME.
        dummy_android = root / "android.jar"
        with zipfile.ZipFile(dummy_android, "w") as zf:
            zf.writestr("META-INF/MANIFEST.MF", "Manifest-Version: 1.0\n")

        # 2. Compile a lazy-loading tool (valid) and an eager static native-loading tool (invalid).
        app_src = root / "app_src" / "cn" / "xianhua" / "pocketkit"
        app_src.mkdir(parents=True)
        (app_src / "GoodUvcTool.java").write_text(
            "package cn.xianhua.pocketkit;\n"
            "import com.example.uvc.UvcStub;\n"
            "public final class GoodUvcTool {\n"
            "  public static boolean supports(String id) {\n"
            "    return \"901\".equals(id) && UvcStub.isReady();\n"
            "  }\n"
            "}\n",
            encoding="utf-8",
        )
        (app_src / "BadEagerNativeTool.java").write_text(
            "package cn.xianhua.pocketkit;\n"
            "public final class BadEagerNativeTool {\n"
            "  static { System.loadLibrary(\"pocketkit_nonexistent_uvc_test_lib\"); }\n"
            "  public static boolean supports(String id) { return \"902\".equals(id); }\n"
            "}\n",
            encoding="utf-8",
        )
        app_classes = root / "app_classes"
        app_classes.mkdir()
        subprocess.run(
            [
                javac,
                "-encoding", "UTF-8",
                "-cp", str(dep_jar),
                "-d", str(app_classes),
                str(app_src / "GoodUvcTool.java"),
                str(app_src / "BadEagerNativeTool.java"),
            ],
            check=True,
        )

        # 3. Verify GoodUvcTool passes via dynamically discovered app/libs/uvccamera-test.aar.
        good_catalog = root / "good-catalog.json"
        good_catalog.write_text(json.dumps([{"id": "901", "module": "GoodUvcTool"}]), encoding="utf-8")
        good_out = root / "good-out.json"
        result = module.run_coverage(
            app_classes,
            good_catalog,
            good_out,
            root=root,
            jdk=jdk,
            android_jar=dummy_android,
        )
        assert result["supportedIds"] == ["901"], result
        assert result["errors"] == [], result

        # 4. Verify BadEagerNativeTool is rejected when static {} calls System.loadLibrary.
        bad_catalog = root / "bad-catalog.json"
        bad_catalog.write_text(json.dumps([{"id": "902", "module": "BadEagerNativeTool"}]), encoding="utf-8")
        bad_out = root / "bad-out.json"
        failed = False
        try:
            module.run_coverage(
                app_classes,
                bad_catalog,
                bad_out,
                root=root,
                jdk=jdk,
                android_jar=dummy_android,
            )
        except SystemExit as exc:
            failed = True
            assert "FAIL compiled coverage" in str(exc), str(exc)
        assert failed, "eager static System.loadLibrary should have failed release-coverage probe"
        bad_report = json.loads(bad_out.read_text(encoding="utf-8"))
        assert bad_report["supportedIds"] == [], bad_report
        assert any("UnsatisfiedLinkError" in err or "ExceptionInInitializerError" in err for err in bad_report["errors"]), bad_report


if __name__ == "__main__":
    test_dynamic_discovery_and_deduplication()
    test_probe_dynamic_aar_and_eager_native_rejection()
    print("PASS: release-coverage dynamically discovers/deduplicates app/libs archives and rejects eager static native loads")
