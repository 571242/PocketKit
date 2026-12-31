#!/usr/bin/env bash
# 扫描 device/ 下的源文件，找出"中文里夹了裸 ASCII 双引号"的**代码**。
set -u

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"

SRC="$PROJ/app/src/main/java/cn/xianhua/pocketkit/device"

"$PYTHON" - "$SRC" <<'PY'
import io, os, re, sys

sys.stdout.reconfigure(encoding='utf-8', errors='replace')
src = sys.argv[1]

# 中文字符 + 裸双引号 + 中文字符：真正合法的字符串定界符两侧不会是汉字
pattern = re.compile(r'[\u4e00-\u9fff][\u3000-\u303f]*"[\u3000-\u303f]*[\u4e00-\u9fff]')

def is_comment_line(stripped):
    # // 行注释、* 续行、/** 或 /* 开头的块注释，都算注释
    return stripped.startswith('//') or stripped.startswith('*') or stripped.startswith('/*')

code_hits, comment_hits = [], []
for name in sorted(os.listdir(src)):
    if not name.endswith('.java'):
        continue
    path = os.path.join(src, name)
    for n, line in enumerate(io.open(path, encoding='utf-8'), 1):
        stripped = line.strip()
        for m in pattern.finditer(line):
            entry = (name, n, m.group(), stripped[:90])
            (comment_hits if is_comment_line(stripped) else code_hits).append(entry)

for name, n, g, line in code_hits:
    print(f"  ✗ [代码] {name}:{n}  {g!r}")
    print(f"      {line}")
for name, n, g, line in comment_hits:
    print(f"  · [注释·不阻断] {name}:{n}  {g!r}")

if code_hits:
    print(f"  代码中有 {len(code_hits)} 处裸引号 → 会编译失败，必须改成「」")
    sys.exit(1)
print(f"  ✓ 代码中无裸引号（注释里另有 {len(comment_hits)} 处，仅风格提示）")
sys.exit(0)
PY
