"""Standalone browser checks. Run from any directory after resolving app dependencies."""
import os
from pathlib import Path
import shutil
import subprocess
import zipfile

root = Path(__file__).resolve().parents[2]
exe = '.exe' if os.name == 'nt' else ''

java_home = os.environ.get('JAVA_HOME')
if java_home:
    javac = str(Path(java_home) / 'bin' / f'javac{exe}')
    java = str(Path(java_home) / 'bin' / f'java{exe}')
else:
    javac = shutil.which('javac')
    java = shutil.which('java')
    if not javac or not java:
        raise SystemExit('javac/java not found; set JAVA_HOME or put JDK 17+ on PATH')

sdk_env = os.environ.get('ANDROID_HOME') or os.environ.get('ANDROID_SDK_ROOT')
if not sdk_env:
    raise SystemExit('Set ANDROID_HOME or ANDROID_SDK_ROOT before running browser-selftest')
android_jar = Path(sdk_env) / 'platforms/android-36/android.jar'
if not android_jar.is_file():
    raise SystemExit(f'android.jar not found at {android_jar}')

work = root / '.scratch/browser-selftest-run'
work.mkdir(parents=True, exist_ok=True)
classes = work / 'classes'
classes.mkdir(exist_ok=True)
cache = Path(os.environ.get('GRADLE_USER_HOME', str(Path.home() / '.gradle')))
aars = sorted((cache / 'caches/modules-2/files-2.1/androidx.webkit/webkit/1.12.1').glob('*/*.aar'))
if not aars:
    raise SystemExit('Resolve androidx.webkit:webkit:1.12.1 with Gradle first')
json_jars = sorted((cache / 'caches/modules-2/files-2.1/org.json/json/20240303').glob('*/*.jar'))
if not json_jars:
    fallback_json = root / '.scratch/proxy-repair/org.json.jar'
    if fallback_json.is_file():
        json_jars = [fallback_json]
    else:
        raise SystemExit('Resolve org.json:json:20240303 with Gradle first')
with zipfile.ZipFile(aars[-1]) as archive:
    (work / 'webkit.jar').write_bytes(archive.read('classes.jar'))
cp = os.pathsep.join(map(str, [classes, json_jars[-1], android_jar, work / 'webkit.jar']))
source = root / 'app/src/main/java/cn/xianhua/pocketkit/browser'
tests = Path(__file__).resolve().parent
sources = [source / name for name in ['SessionArchive.java', 'BrowserUrls.java', 'BrowserPrivacy.java', 'BrowserScript.java', 'BrowserTask.java']]
sources += [tests / name for name in ['SessionArchiveTest.java', 'ArchiveBoundaryTest.java', 'BrowserUrlsTest.java', 'BrowserPrivacyTest.java', 'BrowserScriptTest.java']]
subprocess.run([javac, '-encoding', 'UTF-8', '-cp', cp, '-d', str(classes), *map(str, sources)], cwd=root, check=True)
for test in ['BrowserUrlsTest', 'BrowserPrivacyTest', 'BrowserScriptTest', 'SessionArchiveTest', 'ArchiveBoundaryTest']:
    subprocess.run([java, '-Xmx256m', '-Dfile.encoding=UTF-8', '-cp', cp, test], cwd=root, check=True)
print('PASS browser JVM suite')
# Exact task-owned build output only; runtime test fixtures are cleaned at release handoff.
assert work.resolve() == (root / '.scratch/browser-selftest-run').resolve()
shutil.rmtree(work)
