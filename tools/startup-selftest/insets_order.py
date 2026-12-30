"""Check compiled startup ordering; this is not Android device execution."""
import os, pathlib, subprocess
root = pathlib.Path(__file__).resolve().parents[2]
classes = root / 'app/build/intermediates/javac/debug/compileDebugJavaWithJavac/classes'
exe = '.exe' if os.name == 'nt' else ''
javap = pathlib.Path(os.environ.get('JAVA_HOME') or 'D:/Dev/SDKs/jdk-17') / f'bin/javap{exe}'
for cls in ('cn.xianhua.pocketkit.BaseToolActivity', 'cn.xianhua.pocketkit.UvcMonitorActivity'):
    result = subprocess.run([str(javap), '-c', '-p', '-classpath', str(classes), cls], check=True, capture_output=True, text=True, encoding='utf-8', errors='replace')
    code = result.stdout
    assert code.count('Window.getInsetsController:') == 1, f'{cls}: expected 1 Window.getInsetsController call'
    assert code.index('setContentView:') < code.index('Window.getInsetsController:') < code.index('requestApplyInsets:'), f'{cls}: wrong insets order'
print('PASS: compiled BaseToolActivity and UvcMonitorActivity create content before accessing WindowInsetsController; not device startup proof')
