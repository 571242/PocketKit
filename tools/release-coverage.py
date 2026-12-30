#!/usr/bin/env python3
"""Verify final compiled tool entry points with their runtime dependencies.

Note on host-JVM class loading:
CompiledCoverageProbe loads every catalog module via
Class.forName("cn.xianhua.pocketkit." + module) on host JDK 17 against
android.jar stubs. Therefore, UvcMonitorActivity (and any other catalog
Activity/module) MUST keep System.loadLibrary calls lazy (e.g. inside an
explicit initialization method or onCreate/runtime path) and NEVER invoke
System.loadLibrary or Android-only runtime APIs inside a static {} block.
"""
import argparse, json, os, pathlib, subprocess, tempfile, zipfile

ARCHIVE_SUFFIXES = {'.aar', '.jar'}

PROBE = r'''import java.nio.file.*;
import java.lang.reflect.*;
import java.util.regex.*;
public final class CompiledCoverageProbe {
  public static void main(String[] args) throws Exception {
    String text = Files.readString(Paths.get(args[0]));
    Matcher m = Pattern.compile("\"id\"\\s*:\\s*\"([^\"]+)\".*?\"module\"\\s*:\\s*\"([^\"]+)\"", Pattern.DOTALL).matcher(text);
    StringBuilder out = new StringBuilder();
    while (m.find()) {
      String id = m.group(1), module = m.group(2);
      try {
        // Runs on host JDK 17 against android.jar stubs: keep System.loadLibrary lazy (never in static {}).
        Class<?> c = Class.forName("cn.xianhua.pocketkit." + module);
        Method f = c.getMethod("supports", String.class);
        if (Boolean.TRUE.equals(f.invoke(null, id))) out.append("S\t").append(id).append('\n');
        else out.append("U\t").append(id).append('\n');
      } catch (Throwable e) {
        out.append("E\t").append(id).append("\t").append(e.toString()).append('\n');
      }
    }
    Files.writeString(Paths.get(args[1]), out.toString());
  }
}'''


def discover_dependencies(root, artifacts_path=None, libs_dir=None):
    """Discover runtime .aar/.jar dependencies from runtime-artifacts.tsv and app/libs/.

    Scans app/libs/ in sorted order for *.aar and *.jar files, skips missing or
    non-archive entries, and deduplicates resolved paths against
    .scratch/runtime-artifacts.tsv while preserving order.
    """
    root = pathlib.Path(root)
    artifacts = pathlib.Path(artifacts_path) if artifacts_path is not None else root / '.scratch/runtime-artifacts.tsv'
    libs = pathlib.Path(libs_dir) if libs_dir is not None else root / 'app/libs'

    candidates = []
    if artifacts.is_file():
        for row in artifacts.read_text(encoding='utf-8').splitlines():
            if '\t' not in row:
                continue
            raw_path = row.split('\t', 1)[1].strip()
            if raw_path:
                candidates.append(pathlib.Path(raw_path))
    if libs.is_dir():
        for entry in sorted(libs.iterdir(), key=lambda p: p.name):
            if entry.is_file() and entry.suffix.lower() in ARCHIVE_SUFFIXES:
                candidates.append(entry)

    dependencies = []
    seen = set()
    for path in candidates:
        if not path.is_file() or path.suffix.lower() not in ARCHIVE_SUFFIXES:
            continue
        key = os.path.normcase(str(path.resolve()))
        if key in seen:
            continue
        seen.add(key)
        dependencies.append(path)
    return dependencies


def build_dependency_classpath(dependencies, work_dir):
    """Build classpath entries from discovered .aar and .jar dependencies."""
    entries = []
    for i, path in enumerate(dependencies):
        if path.suffix.lower() == '.aar':
            with zipfile.ZipFile(path) as archive:
                if 'classes.jar' not in archive.namelist():
                    continue
                jar = work_dir / f'dependency-{i}.jar'
                jar.write_bytes(archive.read('classes.jar'))
                entries.append(str(jar))
        else:
            entries.append(str(path))
    return entries


def run_coverage(classes_dir, catalog_path, out_path, root=None, jdk=None, android_jar=None, artifacts_path=None, libs_dir=None):
    root = pathlib.Path(root) if root is not None else pathlib.Path(__file__).resolve().parents[1]
    jdk = pathlib.Path(jdk) if jdk is not None else pathlib.Path(os.environ.get('JAVA_HOME') or 'D:/Dev/SDKs/jdk-17')
    android = pathlib.Path(android_jar) if android_jar is not None else pathlib.Path(os.environ.get('ANDROID_HOME') or 'D:/Dev/SDKs/android-sdk') / 'platforms/android-36/android.jar'
    for path in (classes_dir, catalog_path):
        if not path.exists():
            raise SystemExit(f'FAIL missing: {path}')
    scratch = root / '.scratch'
    scratch.mkdir(exist_ok=True)
    work = pathlib.Path(tempfile.mkdtemp(prefix='release-coverage-', dir=scratch))
    java = work / 'CompiledCoverageProbe.java'
    java.write_text(PROBE, encoding='utf-8')
    probe_classes = work / 'classes'
    probe_classes.mkdir()
    raw = work / 'coverage.tsv'
    dependencies = discover_dependencies(root, artifacts_path=artifacts_path, libs_dir=libs_dir)
    cp = [str(probe_classes), str(classes_dir.resolve()), str(android)]
    cp.extend(build_dependency_classpath(dependencies, work))
    exe = '.exe' if os.name == 'nt' else ''
    subprocess.run([str(jdk / f'bin/javac{exe}'), '-encoding', 'UTF-8', '-d', str(probe_classes), str(java)], check=True)
    subprocess.run([str(jdk / f'bin/java{exe}'), '-Dfile.encoding=UTF-8', '-cp', os.pathsep.join(cp), 'CompiledCoverageProbe', str(catalog_path), str(raw)], check=True)
    catalog = json.loads(catalog_path.read_text(encoding='utf-8'))
    rows = [line.split('\t') for line in raw.read_text(encoding='utf-8').splitlines() if line]
    supported = [row[1] for row in rows if row[0] == 'S']
    errors = ['\t'.join(row[1:]) for row in rows if row[0] != 'S']
    out_path.parent.mkdir(parents=True, exist_ok=True)
    result = {'source': 'compiled-reflection', 'catalogCount': len(catalog), 'supportedIds': supported, 'errors': errors}
    out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + '\n', encoding='utf-8')
    if errors or set(supported) != {row['id'] for row in catalog}:
        raise SystemExit('FAIL compiled coverage: ' + str(errors))
    print(f'PASS compiled reflection: {len(supported)}/{len(catalog)}')
    return result


def main():
    ap = argparse.ArgumentParser(description='Verify final compiled tool entry points, with their runtime dependencies.')
    ap.add_argument('--classes', type=pathlib.Path, required=True)
    ap.add_argument('--catalog', type=pathlib.Path, required=True)
    ap.add_argument('--out', type=pathlib.Path, required=True)
    a = ap.parse_args()
    run_coverage(a.classes, a.catalog, a.out)

if __name__ == '__main__': main()
