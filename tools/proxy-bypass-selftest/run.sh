#!/usr/bin/env bash
# Portable runner for ProxyBypass self-test.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=../selftest-env.sh
source "$SCRIPT_DIR/../selftest-env.sh"
resolve_android_jar || exit 1

WORK="$PROJ/.scratch/proxy-bypass-test"
PM="$WORK/stub/android/content/pm/PackageManager.java"
VPN="$WORK/stub/android/net/VpnService.java"
CLASSES="$WORK/classes"
rm -rf "$WORK"
mkdir -p "$(dirname "$PM")" "$(dirname "$VPN")" "$CLASSES"

cat > "$PM" <<'EOF'
package android.content.pm;
public class PackageManager {
    public static class NameNotFoundException extends Exception {
        public NameNotFoundException(String message) { super(message); }
    }
}
EOF

cat > "$VPN" <<'EOF'
package android.net;
import android.content.pm.PackageManager;
import java.util.HashSet;
import java.util.Set;
public class VpnService {
    public static class Builder {
        public final Set<String> applied = new HashSet<>();
        public Builder addDisallowedApplication(String name) throws PackageManager.NameNotFoundException {
            if (name.equals("missing.app")) throw new PackageManager.NameNotFoundException(name);
            if (name.equals("broken.app")) throw new IllegalStateException("unexpected failure");
            applied.add(name);
            return this;
        }
    }
}
EOF

"$JAVAC" -encoding UTF-8 -cp "$(win_path "$ANDROID_JAR")" -d "$(win_path "$CLASSES")" \
  "$PM" "$VPN" \
  "$PROJ/app/src/main/java/cn/xianhua/pocketkit/proxy/ProxyBypass.java" \
  "$SCRIPT_DIR/ProxyBypassSelfTest.java"

"$JAVA" -Dfile.encoding=UTF-8 -cp "$(join_cp "$CLASSES" "$ANDROID_JAR")" \
  cn.xianhua.pocketkit.proxy.ProxyBypassSelfTest
