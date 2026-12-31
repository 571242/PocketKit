#!/usr/bin/env python3
"""Cross-platform host test orchestrator for PocketKit.

Compiles and executes:
  - All standalone main() test harnesses under app/src/test/java/
  - All deterministic offline selftest suites under tools/*selftest*/

Live-network tests (e.g. NetworkQueryTest, MoeLexiconTest, ReadingLiveCheck)
and adb/Android instrumentation tests are excluded by default so CI stays
deterministic.

Prerequisites:
  ./gradlew --console=plain :app:resolveToolDependencies :app:assembleDebug
"""

from __future__ import annotations

import argparse
import os
import re
import shutil
import subprocess
import sys
import time
import zipfile
from dataclasses import dataclass, field
from pathlib import Path
from typing import Callable, List, Optional, Sequence


REPO_ROOT = Path(__file__).resolve().parents[1]
SCRATCH_ROOT = REPO_ROOT / ".scratch" / "host-tests"
APP_CLASSES_DIR = (
    REPO_ROOT
    / "app"
    / "build"
    / "intermediates"
    / "javac"
    / "debug"
    / "compileDebugJavaWithJavac"
    / "classes"
)
RUNTIME_ARTIFACTS_TSV = REPO_ROOT / ".scratch" / "runtime-artifacts.tsv"

# app/src/test main() classes whose args[0] is a writable scratch/work directory
# rather than the repository root.
APP_MAIN_WORKDIR_CLASSES = {
    "cn.xianhua.pocketkit.ManagerAlgorithmsTest",
    "cn.xianhua.pocketkit.filetools.FileToolsCoreTest",
    "cn.xianhua.pocketkit.archive.ArchiveZipTest",
    "cn.xianhua.pocketkit.archive.ArchiveInteropTest",
    "cn.xianhua.pocketkit.archive.ArchiveLibarchiveTest",
    "cn.xianhua.pocketkit.archive.ArchiveIndexStoreTest",
    "cn.xianhua.pocketkit.archive.ArchiveVfsIndexCacheTest",
    "cn.xianhua.pocketkit.lanshare.LanEndToEndTest",
    "cn.xianhua.pocketkit.lanshare.LanServerTest",
    "cn.xianhua.pocketkit.lanshare.LanLifecycleTest",
}

# Live-network tests under tools/device-selftest excluded by default.
DEVICE_SELFTEST_EXCLUDED = {
    "NetworkQueryTest.java",
    "MoeLexiconTest.java",
}

PACKAGE_RE = re.compile(r"^\s*package\s+([A-Za-z_][A-Za-z0-9_.]*)\s*;", re.MULTILINE)
MAIN_RE = re.compile(r"\bpublic\s+static\s+void\s+main\s*\(")
JUNIT_RE = re.compile(r"@Test\b|^\s*import\s+org\.junit\.", re.MULTILINE)


@dataclass
class Toolchain:
    javac: str
    java: str
    node: Optional[str]
    android_jar: Path
    app_classes: Path
    org_json_jar: Path
    runtime_jars: List[Path]
    tmp_dir: Path

    def full_classpath(self, extra: Sequence[Path] = ()) -> str:
        # Place org.json before android.jar so real org.json shadows Android stubs.
        entries: List[Path] = []
        entries.extend(extra)
        entries.append(self.app_classes)
        entries.append(self.org_json_jar)
        entries.extend(self.runtime_jars)
        entries.append(self.android_jar)
        return join_cp(entries)


@dataclass
class TestOutcome:
    suite: str
    name: str
    passed: bool
    duration_s: float
    detail: str = ""


@dataclass
class SuiteResult:
    suite: str
    outcomes: List[TestOutcome] = field(default_factory=list)

    @property
    def passed(self) -> bool:
        return bool(self.outcomes) and all(o.passed for o in self.outcomes)


def is_windows() -> bool:
    return os.name == "nt"


def exe_name(base: str) -> str:
    return f"{base}.exe" if is_windows() else base


def join_cp(entries: Sequence[Path]) -> str:
    seen = set()
    ordered: List[str] = []
    for entry in entries:
        s = str(entry)
        if s not in seen:
            seen.add(s)
            ordered.append(s)
    return os.pathsep.join(ordered)


def find_java_tool(name: str) -> str:
    java_home = os.environ.get("JAVA_HOME")
    if java_home:
        candidate = Path(java_home) / "bin" / exe_name(name)
        if candidate.is_file():
            return str(candidate)
    found = shutil.which(name)
    if found:
        return found
    raise RuntimeError(
        f"Could not locate '{name}'. Set JAVA_HOME or ensure JDK 17+ is on PATH."
    )


def read_local_properties_sdk() -> Optional[Path]:
    local_props = REPO_ROOT / "local.properties"
    if not local_props.is_file():
        return None
    for line in local_props.read_text(encoding="utf-8", errors="replace").splitlines():
        line = line.strip()
        if line.startswith("sdk.dir="):
            raw = line.split("=", 1)[1].strip()
            raw = raw.replace("\\\\", "\\").replace("\\:", ":")
            p = Path(raw)
            if p.is_dir():
                return p
    return None


def find_android_jar() -> Path:
    candidates: List[Path] = []
    for env_key in ("ANDROID_HOME", "ANDROID_SDK_ROOT"):
        val = os.environ.get(env_key)
        if val:
            candidates.append(Path(val))
    local_sdk = read_local_properties_sdk()
    if local_sdk:
        candidates.append(local_sdk)

    for sdk in candidates:
        preferred = sdk / "platforms" / "android-36" / "android.jar"
        if preferred.is_file():
            return preferred
        platforms_dir = sdk / "platforms"
        if platforms_dir.is_dir():
            jars = sorted(platforms_dir.glob("android-*/android.jar"), reverse=True)
            if jars:
                return jars[0]

    raise RuntimeError(
        "Could not locate android.jar. Set ANDROID_HOME or ANDROID_SDK_ROOT "
        "(expected platforms/android-36/android.jar)."
    )


def resolve_runtime_jars(aar_extract_dir: Path) -> List[Path]:
    jars: List[Path] = []
    aar_extract_dir.mkdir(parents=True, exist_ok=True)

    if not RUNTIME_ARTIFACTS_TSV.is_file():
        raise RuntimeError(
            f"Missing {RUNTIME_ARTIFACTS_TSV}. Run "
            "'./gradlew --console=plain :app:resolveToolDependencies :app:assembleDebug' first."
        )

    seen_paths = set()
    for line in RUNTIME_ARTIFACTS_TSV.read_text(encoding="utf-8").splitlines():
        line = line.strip()
        if not line or "\t" not in line:
            continue
        coord, raw_path = line.split("\t", 1)
        artifact = Path(raw_path.strip())
        if not artifact.is_file() or str(artifact) in seen_paths:
            continue
        seen_paths.add(str(artifact))

        suffix = artifact.suffix.lower()
        if suffix == ".jar":
            jars.append(artifact)
        elif suffix == ".aar":
            safe_name = re.sub(r"[^A-Za-z0-9._-]+", "_", coord) + ".jar"
            out_jar = aar_extract_dir / safe_name
            if not out_jar.is_file():
                try:
                    with zipfile.ZipFile(artifact, "r") as zf:
                        if "classes.jar" in zf.namelist():
                            out_jar.write_bytes(zf.read("classes.jar"))
                except zipfile.BadZipFile:
                    continue
            if out_jar.is_file():
                jars.append(out_jar)

    # Also include local jars under app/libs/ if not already listed.
    libs_dir = REPO_ROOT / "app" / "libs"
    if libs_dir.is_dir():
        for jar in sorted(libs_dir.glob("*.jar")):
            if str(jar) not in seen_paths:
                seen_paths.add(str(jar))
                jars.append(jar)

    return jars


def find_org_json_jar(runtime_jars: Sequence[Path]) -> Path:
    # 1. Check .scratch/proxy-repair/org.json.jar (pre-fetched by CI)
    scratch_json = REPO_ROOT / ".scratch" / "proxy-repair" / "org.json.jar"
    if scratch_json.is_file():
        return scratch_json

    # 2. Check runtime jars
    for jar in runtime_jars:
        if re.search(r"(?:^|[\\/])json-\d.*\.jar$", str(jar)):
            return jar

    # 3. Check Gradle cache
    gradle_home = Path(os.environ.get("GRADLE_USER_HOME", str(Path.home() / ".gradle")))
    cache_dir = gradle_home / "caches" / "modules-2" / "files-2.1" / "org.json" / "json"
    if cache_dir.is_dir():
        found = sorted(cache_dir.glob("*/*/json-*.jar"), reverse=True)
        if found:
            return found[0]

    raise RuntimeError(
        "Could not locate org.json jar. Run './gradlew :app:testDebugUnitTest' or "
        "download org.json:json:20240303 to .scratch/proxy-repair/org.json.jar."
    )


def build_toolchain() -> Toolchain:
    if not APP_CLASSES_DIR.is_dir():
        raise RuntimeError(
            f"Missing compiled app classes at {APP_CLASSES_DIR}. Run "
            "'./gradlew --console=plain :app:resolveToolDependencies :app:assembleDebug' first."
        )

    tmp_dir = SCRATCH_ROOT / "tmp"
    tmp_dir.mkdir(parents=True, exist_ok=True)
    aar_dir = SCRATCH_ROOT / "aar-jars"
    runtime_jars = resolve_runtime_jars(aar_dir)
    org_json_jar = find_org_json_jar(runtime_jars)

    return Toolchain(
        javac=find_java_tool("javac"),
        java=find_java_tool("java"),
        node=shutil.which("node"),
        android_jar=find_android_jar(),
        app_classes=APP_CLASSES_DIR,
        org_json_jar=org_json_jar,
        runtime_jars=runtime_jars,
        tmp_dir=tmp_dir,
    )


def fqcn_from_java(java_file: Path) -> str:
    text = java_file.read_text(encoding="utf-8", errors="replace")
    match = PACKAGE_RE.search(text)
    cls = java_file.stem
    return f"{match.group(1)}.{cls}" if match else cls


def compile_java(
    tc: Toolchain,
    sources: Sequence[Path],
    out_dir: Path,
    classpath: Optional[str] = None,
) -> subprocess.CompletedProcess[str]:
    if out_dir.exists():
        shutil.rmtree(out_dir)
    out_dir.mkdir(parents=True, exist_ok=True)
    cmd = [tc.javac, "-encoding", "UTF-8", "-nowarn", "-d", str(out_dir)]
    if classpath:
        cmd.extend(["-cp", classpath])
    cmd.extend(str(s) for s in sources)
    return subprocess.run(
        cmd,
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
    )


def run_java(
    tc: Toolchain,
    main_class: str,
    classpath: str,
    args: Sequence[str] = (),
    jvm_args: Sequence[str] = (),
    timeout_s: int = 180,
) -> subprocess.CompletedProcess[str]:
    cmd = [
        tc.java,
        "-Dfile.encoding=UTF-8",
        f"-Djava.io.tmpdir={tc.tmp_dir}",
        "-ea",
        *jvm_args,
        "-cp",
        classpath,
        main_class,
        *args,
    ]
    return subprocess.run(
        cmd,
        cwd=REPO_ROOT,
        capture_output=True,
        text=True,
        encoding="utf-8",
        errors="replace",
        timeout=timeout_s,
    )


def format_proc_output(proc: subprocess.CompletedProcess[str]) -> str:
    parts = []
    if proc.stdout.strip():
        parts.append(proc.stdout.strip())
    if proc.stderr.strip():
        parts.append(proc.stderr.strip())
    return "\n".join(parts)


def record_run(
    suite: str,
    name: str,
    fn: Callable[[], subprocess.CompletedProcess[str]],
    verbose: bool,
) -> TestOutcome:
    t0 = time.monotonic()
    try:
        proc = fn()
        dt = time.monotonic() - t0
        ok = proc.returncode == 0
        detail = format_proc_output(proc)
        status = "PASS" if ok else f"FAIL (exit {proc.returncode})"
        print(f"  [{status}] {suite}/{name} ({dt:.2f}s)")
        if (not ok or verbose) and detail:
            for line in detail.splitlines():
                print(f"      {line}")
        return TestOutcome(suite=suite, name=name, passed=ok, duration_s=dt, detail=detail)
    except subprocess.TimeoutExpired as exc:
        dt = time.monotonic() - t0
        print(f"  [FAIL (timeout)] {suite}/{name} ({dt:.2f}s)")
        return TestOutcome(suite=suite, name=name, passed=False, duration_s=dt, detail=str(exc))


def matches_test_filter(name: str, test_filter: Optional[str]) -> bool:
    if not test_filter:
        return True
    return test_filter.lower() in name.lower()


# ---------------------------------------------------------------------------
# Suite runners
# ---------------------------------------------------------------------------


def prepare_archive_interop_fixtures(work_dir: Path) -> None:
    fixtures = work_dir / "fixtures"
    fixtures.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(fixtures / "python-made.zip", "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("文档/报告.txt", "中文内容".encode("utf-8"))
        zf.writestr("文档/empty.txt", b"")
        zf.writestr("bin/blob.dat", bytes([0x5A]) * (1 << 20))
        zf.writestr("root.txt", "根目录文件".encode("utf-8"))
        zf.writestr("a/b/c/deep.txt", "深层".encode("utf-8"))
    with zipfile.ZipFile(fixtures / "system-zip.zip", "w", compression=zipfile.ZIP_DEFLATED) as zf:
        zf.writestr("compressible.bin", bytes([0x7E]) * 400_000)


def run_app_main_suite(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    suite = "app-main"
    res = SuiteResult(suite)
    test_root = REPO_ROOT / "app" / "src" / "test" / "java"
    all_java = sorted(test_root.rglob("*.java"))

    compile_sources: List[Path] = []
    main_classes: List[str] = []
    for jf in all_java:
        text = jf.read_text(encoding="utf-8", errors="replace")
        if JUNIT_RE.search(text):
            # JUnit tests are compiled and executed by :app:testDebugUnitTest.
            continue
        compile_sources.append(jf)
        if MAIN_RE.search(text):
            main_classes.append(fqcn_from_java(jf))

    selected = [c for c in main_classes if matches_test_filter(c, test_filter)]
    if not selected:
        return res

    out_dir = SCRATCH_ROOT / "classes" / suite
    cp_compile = tc.full_classpath()
    t0 = time.monotonic()
    comp = compile_java(tc, compile_sources, out_dir, cp_compile)
    if comp.returncode != 0:
        dt = time.monotonic() - t0
        detail = format_proc_output(comp)
        print(f"  [FAIL (compile)] {suite} ({dt:.2f}s)")
        for line in detail.splitlines():
            print(f"      {line}")
        res.outcomes.append(TestOutcome(suite, "<compile>", False, dt, detail))
        return res

    cp_run = tc.full_classpath([out_dir])
    work_root = SCRATCH_ROOT / "work" / suite
    work_root.mkdir(parents=True, exist_ok=True)

    for fqcn in selected:
        simple = fqcn.rsplit(".", 1)[-1]
        args: List[str] = []
        if fqcn in APP_MAIN_WORKDIR_CLASSES:
            wdir = work_root / simple
            if wdir.exists():
                shutil.rmtree(wdir)
            wdir.mkdir(parents=True, exist_ok=True)
            args = [str(wdir)]
            if fqcn == "cn.xianhua.pocketkit.archive.ArchiveInteropTest":
                prepare_archive_interop_fixtures(wdir)
            elif fqcn == "cn.xianhua.pocketkit.lanshare.LanEndToEndTest":
                args.append(str(REPO_ROOT / "app" / "src" / "main" / "assets" / "lanshare" / "index.html"))

        outcome = record_run(
            suite,
            simple,
            lambda c=fqcn, a=args: run_java(tc, c, cp_run, args=a),
            verbose,
        )
        res.outcomes.append(outcome)

    return res


def run_browser_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    suite = "browser-selftest"
    res = SuiteResult(suite)
    base = REPO_ROOT / "tools" / "browser-selftest"
    sources = sorted(base.glob("*.java"))
    classes = [
        "BrowserUrlsTest",
        "BrowserPrivacyTest",
        "BrowserScriptTest",
        "SessionArchiveTest",
        "ArchiveBoundaryTest",
    ]
    selected_java = [c for c in classes if matches_test_filter(c, test_filter)]

    if selected_java:
        out_dir = SCRATCH_ROOT / "classes" / suite
        comp = compile_java(tc, sources, out_dir, tc.full_classpath())
        if comp.returncode != 0:
            detail = format_proc_output(comp)
            print(f"  [FAIL (compile)] {suite}")
            for line in detail.splitlines():
                print(f"      {line}")
            res.outcomes.append(TestOutcome(suite, "<compile>", False, 0.0, detail))
            return res

        cp_run = tc.full_classpath([out_dir])
        for cls in selected_java:
            res.outcomes.append(
                record_run(
                    suite,
                    cls,
                    lambda c=cls: run_java(tc, c, cp_run, jvm_args=["-Xmx256m"]),
                    verbose,
                )
            )

    privacy_js = base / "privacy.test.cjs"
    if tc.node and privacy_js.is_file() and matches_test_filter("privacy.test.cjs", test_filter):
        res.outcomes.append(
            record_run(
                suite,
                "privacy.test.cjs",
                lambda: subprocess.run(
                    [tc.node, str(privacy_js)],
                    cwd=REPO_ROOT,
                    capture_output=True,
                    text=True,
                    encoding="utf-8",
                    errors="replace",
                    timeout=60,
                ),
                verbose,
            )
        )

    return res


def run_simple_selftest(
    tc: Toolchain,
    suite: str,
    sources: Sequence[Path],
    main_classes: Sequence[tuple[str, Sequence[str]]],
    test_filter: Optional[str],
    verbose: bool,
) -> SuiteResult:
    res = SuiteResult(suite)
    selected = [
        (cls, args)
        for cls, args in main_classes
        if matches_test_filter(cls.rsplit(".", 1)[-1], test_filter)
    ]
    if not selected:
        return res

    out_dir = SCRATCH_ROOT / "classes" / suite
    comp = compile_java(tc, sources, out_dir, tc.full_classpath())
    if comp.returncode != 0:
        detail = format_proc_output(comp)
        print(f"  [FAIL (compile)] {suite}")
        for line in detail.splitlines():
            print(f"      {line}")
        res.outcomes.append(TestOutcome(suite, "<compile>", False, 0.0, detail))
        return res

    cp_run = tc.full_classpath([out_dir])
    for cls, args in selected:
        simple = cls.rsplit(".", 1)[-1]
        res.outcomes.append(
            record_run(
                suite,
                simple,
                lambda c=cls, a=args: run_java(tc, c, cp_run, args=a),
                verbose,
            )
        )
    return res


def run_audit_fixes_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    base = REPO_ROOT / "tools" / "audit-fixes-selftest"
    return run_simple_selftest(
        tc,
        "audit-fixes-selftest",
        [base / "AuditFixesSelfTest.java"],
        [("AuditFixesSelfTest", ())],
        test_filter,
        verbose,
    )


def run_automation_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    base = REPO_ROOT / "tools" / "automation-selftest"
    sources = [
        base / "AutomationCoreSelfTest.java",
        base / "RecordingSessionSelfTest.java",
        base / "ScriptCodecSelfTest.java",
    ]
    classes = [
        ("tools.automation_selftest.AutomationCoreSelfTest", ()),
        ("tools.automation_selftest.RecordingSessionSelfTest", ()),
        ("tools.automation_selftest.ScriptCodecSelfTest", ()),
    ]
    return run_simple_selftest(tc, "automation-selftest", sources, classes, test_filter, verbose)


def run_manager_permission_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    base = REPO_ROOT / "tools" / "manager-permission-selftest"
    return run_simple_selftest(
        tc,
        "manager-permission-selftest",
        [base / "ManagerPermissionSelfTest.java"],
        [("cn.xianhua.pocketkit.ManagerPermissionSelfTest", (str(REPO_ROOT),))],
        test_filter,
        verbose,
    )


def run_overlay_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    suite = "overlay-selftest"
    res = SuiteResult(suite)
    if not matches_test_filter("OverlayGeometrySelfTest", test_filter):
        return res

    base = REPO_ROOT / "tools" / "overlay-selftest"
    sources = [
        base / "stubs" / "cn" / "xianhua" / "pocketkit" / "automation" / "AutomationRuntime.java",
        REPO_ROOT / "app" / "src" / "main" / "java" / "cn" / "xianhua" / "pocketkit" / "automation" / "AutomationWindows.java",
        base / "cn" / "xianhua" / "pocketkit" / "automation" / "OverlayGeometrySelfTest.java",
    ]
    out_dir = SCRATCH_ROOT / "classes" / suite
    # Isolated from app_classes so the stub AutomationRuntime is compiled and used.
    comp = compile_java(tc, sources, out_dir, str(tc.android_jar))
    if comp.returncode != 0:
        detail = format_proc_output(comp)
        print(f"  [FAIL (compile)] {suite}")
        for line in detail.splitlines():
            print(f"      {line}")
        res.outcomes.append(TestOutcome(suite, "<compile>", False, 0.0, detail))
        return res

    cp_run = join_cp([out_dir, tc.android_jar])
    res.outcomes.append(
        record_run(
            suite,
            "OverlayGeometrySelfTest",
            lambda: run_java(
                tc, "cn.xianhua.pocketkit.automation.OverlayGeometrySelfTest", cp_run
            ),
            verbose,
        )
    )
    return res


def run_adskip_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    suite = "adskip-selftest"
    res = SuiteResult(suite)
    base = REPO_ROOT / "tools" / "adskip-selftest"
    src_auto = REPO_ROOT / "app" / "src" / "main" / "java" / "cn" / "xianhua" / "pocketkit"

    if matches_test_filter("AdSkipRulesSelfTest", test_filter):
        out_rules = SCRATCH_ROOT / "classes" / f"{suite}-rules"
        comp = compile_java(
            tc,
            [
                src_auto / "core" / "automation" / "AdSkipRules.java",
                src_auto / "core" / "automation" / "AdSkipSession.java",
                base / "AdSkipRulesSelfTest.java",
            ],
            out_rules,
        )
        if comp.returncode != 0:
            detail = format_proc_output(comp)
            print(f"  [FAIL (compile)] {suite}/AdSkipRulesSelfTest")
            for line in detail.splitlines():
                print(f"      {line}")
            res.outcomes.append(TestOutcome(suite, "AdSkipRulesSelfTest", False, 0.0, detail))
        else:
            res.outcomes.append(
                record_run(
                    suite,
                    "AdSkipRulesSelfTest",
                    lambda: run_java(tc, "AdSkipRulesSelfTest", str(out_rules)),
                    verbose,
                )
            )

    if matches_test_filter("AdSkipControllerSelfTest", test_filter):
        out_ctrl = SCRATCH_ROOT / "classes" / f"{suite}-controller"
        stubs = sorted((base / "stubs").rglob("*.java"))
        comp = compile_java(
            tc,
            [
                *stubs,
                src_auto / "core" / "automation" / "AdSkipRules.java",
                src_auto / "core" / "automation" / "AdSkipSession.java",
                src_auto / "automation" / "AdSkipController.java",
                base / "AdSkipControllerSelfTest.java",
            ],
            out_ctrl,
        )
        if comp.returncode != 0:
            detail = format_proc_output(comp)
            print(f"  [FAIL (compile)] {suite}/AdSkipControllerSelfTest")
            for line in detail.splitlines():
                print(f"      {line}")
            res.outcomes.append(
                TestOutcome(suite, "AdSkipControllerSelfTest", False, 0.0, detail)
            )
        else:
            res.outcomes.append(
                record_run(
                    suite,
                    "AdSkipControllerSelfTest",
                    lambda: run_java(tc, "AdSkipControllerSelfTest", str(out_ctrl)),
                    verbose,
                )
            )

    return res


def run_automation_vision_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    suite = "automation-vision-selftest"
    res = SuiteResult(suite)
    base = REPO_ROOT / "tools" / "automation-vision-selftest"

    if matches_test_filter("TemplateMatcherSelfTest", test_filter):
        out_tm = SCRATCH_ROOT / "classes" / f"{suite}-matcher"
        sources = [
            base / "android" / "graphics" / "Bitmap.java",
            base / "android" / "graphics" / "Rect.java",
            base / "cn" / "xianhua" / "pocketkit" / "core" / "automation" / "Match.java",
            REPO_ROOT
            / "app"
            / "src"
            / "main"
            / "java"
            / "cn"
            / "xianhua"
            / "pocketkit"
            / "core"
            / "automation"
            / "TemplateMatcher.java",
            base / "TemplateMatcherSelfTest.java",
        ]
        comp = compile_java(tc, sources, out_tm)
        if comp.returncode != 0:
            detail = format_proc_output(comp)
            print(f"  [FAIL (compile)] {suite}/TemplateMatcherSelfTest")
            for line in detail.splitlines():
                print(f"      {line}")
            res.outcomes.append(
                TestOutcome(suite, "TemplateMatcherSelfTest", False, 0.0, detail)
            )
        else:
            res.outcomes.append(
                record_run(
                    suite,
                    "TemplateMatcherSelfTest",
                    lambda: run_java(tc, "TemplateMatcherSelfTest", str(out_tm)),
                    verbose,
                )
            )

    vision_regex = base / "VisionRegexSelfTest.java"
    if vision_regex.is_file() and matches_test_filter("VisionRegexSelfTest", test_filter):
        out_vr = SCRATCH_ROOT / "classes" / f"{suite}-regex"
        fqcn = fqcn_from_java(vision_regex)
        comp = compile_java(tc, [vision_regex], out_vr, tc.full_classpath())
        if comp.returncode != 0:
            detail = format_proc_output(comp)
            print(f"  [FAIL (compile)] {suite}/VisionRegexSelfTest")
            for line in detail.splitlines():
                print(f"      {line}")
            res.outcomes.append(TestOutcome(suite, "VisionRegexSelfTest", False, 0.0, detail))
        else:
            cp_run = tc.full_classpath([out_vr])
            res.outcomes.append(
                record_run(
                    suite,
                    "VisionRegexSelfTest",
                    lambda c=fqcn: run_java(tc, c, cp_run),
                    verbose,
                )
            )

    return res


def run_device_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    suite = "device-selftest"
    base = REPO_ROOT / "tools" / "device-selftest"
    sources = sorted(
        p for p in base.glob("*.java") if p.name not in DEVICE_SELFTEST_EXCLUDED
    )
    classes = [(fqcn_from_java(p), ()) for p in sources]
    return run_simple_selftest(tc, suite, sources, classes, test_filter, verbose)


def run_core_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    base = REPO_ROOT / "tools" / "selftest"
    return run_simple_selftest(
        tc, "selftest", [base / "SelfTest.java"], [("SelfTest", ())], test_filter, verbose
    )


def run_stamp_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    base = REPO_ROOT / "tools" / "stamp-selftest"
    return run_simple_selftest(
        tc,
        "stamp-selftest",
        [base / "StampSelfTest.java"],
        [("StampSelfTest", ())],
        test_filter,
        verbose,
    )


def run_voice_selftest(
    tc: Toolchain, test_filter: Optional[str], verbose: bool
) -> SuiteResult:
    base = REPO_ROOT / "tools" / "voice-selftest"
    return run_simple_selftest(
        tc,
        "voice-selftest",
        [base / "VoiceSelfTest.java"],
        [("VoiceSelfTest", ())],
        test_filter,
        verbose,
    )


SUITES: List[tuple[str, Callable[[Toolchain, Optional[str], bool], SuiteResult]]] = [
    ("app-main", run_app_main_suite),
    ("browser-selftest", run_browser_selftest),
    ("audit-fixes-selftest", run_audit_fixes_selftest),
    ("automation-selftest", run_automation_selftest),
    ("manager-permission-selftest", run_manager_permission_selftest),
    ("overlay-selftest", run_overlay_selftest),
    ("adskip-selftest", run_adskip_selftest),
    ("automation-vision-selftest", run_automation_vision_selftest),
    ("device-selftest", run_device_selftest),
    ("selftest", run_core_selftest),
    ("stamp-selftest", run_stamp_selftest),
    ("voice-selftest", run_voice_selftest),
]


def parse_args(argv: Sequence[str]) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="Compile and run PocketKit host main() harnesses and deterministic selftests."
    )
    parser.add_argument(
        "--suite",
        action="append",
        default=[],
        help="Suite name to run (repeatable or comma-separated). Default: all deterministic suites.",
    )
    parser.add_argument(
        "--test",
        default=None,
        help="Optional case-insensitive substring filter on test names within selected suites.",
    )
    parser.add_argument(
        "--list",
        action="store_true",
        help="List available suites and exit.",
    )
    parser.add_argument(
        "--keep-scratch",
        action="store_true",
        help="Keep .scratch/host-tests/ after completion for debugging.",
    )
    parser.add_argument(
        "--verbose",
        action="store_true",
        help="Print stdout/stderr of passing tests as well as failures.",
    )
    return parser.parse_args(argv)


def main(argv: Sequence[str]) -> int:
    args = parse_args(argv)
    suite_map = dict(SUITES)

    if args.list:
        for name, _ in SUITES:
            print(name)
        return 0

    requested: List[str] = []
    for item in args.suite:
        for part in item.split(","):
            part = part.strip()
            if part:
                requested.append(part)

    if requested:
        unknown = [s for s in requested if s not in suite_map]
        if unknown:
            print(
                f"Unknown suite(s): {', '.join(unknown)}. Available: {', '.join(suite_map)}",
                file=sys.stderr,
            )
            return 2
        selected_suites = [(name, suite_map[name]) for name in requested]
    else:
        selected_suites = list(SUITES)

    try:
        tc = build_toolchain()
    except RuntimeError as exc:
        print(f"ERROR: {exc}", file=sys.stderr)
        return 2

    print(f"Host test orchestrator (python={sys.version.split()[0]}, os={os.name})")
    print(f"  javac:       {tc.javac}")
    print(f"  android.jar: {tc.android_jar}")
    print(f"  org.json:    {tc.org_json_jar}")
    print(f"  runtime:     {len(tc.runtime_jars)} jars/aar-classes")

    results: List[SuiteResult] = []
    t_start = time.monotonic()
    try:
        for name, runner in selected_suites:
            print(f"\n=== Suite: {name} ===")
            results.append(runner(tc, args.test, args.verbose))
    finally:
        if not args.keep_scratch and SCRATCH_ROOT.exists():
            shutil.rmtree(SCRATCH_ROOT, ignore_errors=True)

    total_time = time.monotonic() - t_start
    total_tests = sum(len(r.outcomes) for r in results)
    passed_tests = sum(1 for r in results for o in r.outcomes if o.passed)
    failed_outcomes = [o for r in results for o in r.outcomes if not o.passed]

    print("\n" + "=" * 68)
    print("Host Test Summary")
    print("=" * 68)
    for r in results:
        if not r.outcomes:
            print(f"  [SKIP] {r.suite:30s} 0 tests matched")
            continue
        ok_count = sum(1 for o in r.outcomes if o.passed)
        status = "PASS" if r.passed else "FAIL"
        print(f"  [{status}] {r.suite:30s} {ok_count}/{len(r.outcomes)} passed")
    print("-" * 68)
    print(
        f"Total: {passed_tests}/{total_tests} passed, "
        f"{len(failed_outcomes)} failed in {total_time:.2f}s"
    )

    if failed_outcomes:
        print("\nFailed tests:")
        for o in failed_outcomes:
            print(f"  - {o.suite}/{o.name}")
        return 1

    if total_tests == 0:
        print("ERROR: No tests matched the requested filter.", file=sys.stderr)
        return 2

    return 0


if __name__ == "__main__":
    raise SystemExit(main(sys.argv[1:]))
