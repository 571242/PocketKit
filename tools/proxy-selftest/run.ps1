# Windows PowerShell 原生代理模块离线自测入口（无需 Git Bash）。
# 用法：powershell -ExecutionPolicy Bypass -File tools\proxy-selftest\run.ps1
$ErrorActionPreference = 'Stop'
$env:PYTHONDONTWRITEBYTECODE = '1'

$root = (Resolve-Path (Join-Path $PSScriptRoot '..\..')).Path
$exe = if ($env:OS -eq 'Windows_NT') { '.exe' } else { '' }
$sep = [IO.Path]::PathSeparator
$py = if (Get-Command python3 -ErrorAction SilentlyContinue) { 'python3' } else { 'python' }
$jdk = if ($env:JAVA_HOME) { $env:JAVA_HOME } else { 'F:\mlbuild\tools\jdk-17.0.20.1+1' }
$sdk = if ($env:ANDROID_HOME) { $env:ANDROID_HOME } else { 'F:\mlbuild\sdk' }
$androidJar = if ($env:ANDROID_JAR) { $env:ANDROID_JAR } else { Join-Path $sdk 'platforms/android-36/android.jar' }
$javac = Join-Path $jdk "bin/javac$exe"
$java = Join-Path $jdk "bin/java$exe"

if (!(Test-Path $javac)) { throw "未找到 javac: $javac" }
if (!(Test-Path $androidJar)) { throw "未找到 android.jar: $androidJar" }

$snakeYaml = Join-Path $root 'app/libs/snakeyaml-2.0.jar'
$repairDir = Join-Path $root '.scratch/proxy-repair'
$jsonJar = Join-Path $repairDir 'org.json.jar'
$out = Join-Path $repairDir 'selftest-classes-ps'
$tmp = Join-Path $out 'tmp'
$configs = Join-Path $repairDir 'runtime-configs-ps'
New-Item -ItemType Directory -Force -Path $repairDir, $out, $tmp | Out-Null
if (Test-Path $configs) { Remove-Item -Recurse -Force $configs }

if (!(Test-Path $jsonJar)) {
    $cacheRoots = @()
    if ($env:GRADLE_USER_HOME) { $cacheRoots += (Join-Path $env:GRADLE_USER_HOME 'caches/modules-2/files-2.1/org.json/json') }
    $cacheRoots += 'F:\.caches\gradle\caches\modules-2\files-2.1\org.json\json'
    $userHome = [Environment]::GetFolderPath('UserProfile')
    if ($userHome) { $cacheRoots += (Join-Path $userHome '.gradle/caches/modules-2/files-2.1/org.json/json') }
    $found = $cacheRoots | Where-Object { Test-Path $_ } | ForEach-Object { Get-ChildItem -Recurse -Filter 'json-*.jar' $_ } | Sort-Object FullName | Select-Object -Last 1
    if (-not $found) { throw 'Gradle 缓存中未找到 org.json jar' }
    Copy-Item $found.FullName $jsonJar
}

$proxySrc = Join-Path $root 'app/src/main/java/cn/xianhua/pocketkit/proxy'
$testSrc = Join-Path $root 'tools/proxy-selftest/src/cn/xianhua/pocketkit/proxy'
$stub = Join-Path $root 'tools/proxy-selftest/stub'

function Invoke-Java([string]$cp, [string[]]$javaArgs) {
    # PowerShell 5.1 传 -Dkey.sub=val 时必须整段加双引号，防止按点号拆参
    & $java "-Djava.io.tmpdir=$tmp" "-Dfile.encoding=UTF-8" "-Dstdout.encoding=UTF-8" "-Dstderr.encoding=UTF-8" -cp $cp @javaArgs
    if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
}

# 1. ProxyConfig 与订阅兼容、DoH/rule_set 配置结构自测
$cp1 = @($snakeYaml, $jsonJar) -join $sep
& $javac -encoding UTF-8 -nowarn -cp $cp1 -d $out `
    "$proxySrc/SrsRuleSet.java" "$proxySrc/ProxyConfig.java" "$proxySrc/ProxyRules.java" "$testSrc/ProxyConfigSelfTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Invoke-Java (@($out, $snakeYaml, $jsonJar) -join $sep) @('cn.xianhua.pocketkit.proxy.ProxyConfigSelfTest', $root)

# 2. 节点持久化与跨订阅隔离自测
$cp2 = @($snakeYaml, $jsonJar, $androidJar) -join $sep
& $javac -encoding UTF-8 -nowarn -cp $cp2 -d $out `
    "$stub/cn/xianhua/pocketkit/proxy/ProxyState.java" "$proxySrc/SrsRuleSet.java" "$proxySrc/ProxyConfig.java" `
    "$proxySrc/ProxyRules.java" "$proxySrc/ProxyProfileManager.java" "$testSrc/NodePersistenceSelfTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Invoke-Java (@($out, $snakeYaml, $jsonJar, $androidJar) -join $sep) @('cn.xianhua.pocketkit.proxy.NodePersistenceSelfTest')

# 3. 订阅兼容、本地导入与并发同步自测
& $py -B (Join-Path $PSScriptRoot 'subscription-selftest.py')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 4. SrsRuleSet 二进制解析、随包五核心包与离线分流模拟自测
& $javac -encoding UTF-8 -nowarn -cp $cp2 -d $out `
    "$proxySrc/SrsRuleSet.java" "$proxySrc/ProxyConfig.java" "$proxySrc/ProxyRules.java" `
    "$proxySrc/ProxyRulesStore.java" "$testSrc/ProxyRulesSelfTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Invoke-Java (@($out, $snakeYaml, $jsonJar, $androidJar) -join $sep) @('cn.xianhua.pocketkit.proxy.ProxyRulesSelfTest', $root)

# 5. 云端 V1/V2 (.srs) 安全传输自测
& $py -B (Join-Path $PSScriptRoot 'transport-selftest.py')
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 5b. 有界并发 .srs 拉取、单次解析验证、防篡改与基准自测
$parallelOut = Join-Path $repairDir 'parallel-srs-selftest-classes-ps'
$stubAndroid = Join-Path $root 'tools/proxy-selftest/stub-android'
New-Item -ItemType Directory -Force -Path $parallelOut | Out-Null
& $javac -encoding UTF-8 -nowarn -cp $jsonJar -d $parallelOut `
    "$stubAndroid/android/content/SharedPreferences.java" `
    "$stubAndroid/android/content/res/AssetManager.java" `
    "$stubAndroid/android/content/Context.java" `
    "$stubAndroid/android/net/Network.java" `
    "$stubAndroid/android/net/NetworkCapabilities.java" `
    "$stubAndroid/android/net/ConnectivityManager.java" `
    "$proxySrc/SrsRuleSet.java" "$proxySrc/ProxyRules.java" "$proxySrc/ProxyRulesStore.java" `
    "$testSrc/ParallelSrsSyncSelfTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Invoke-Java (@($parallelOut, $jsonJar) -join $sep) @('cn.xianhua.pocketkit.proxy.ParallelSrsSyncSelfTest', $root)

# 6. 运行时配置导出 + schema-check + 可选真 sing-box.exe check
& $javac -encoding UTF-8 -nowarn -cp $cp1 -d $out `
    "$proxySrc/SrsRuleSet.java" "$proxySrc/ProxyConfig.java" "$proxySrc/ProxyRules.java" "$testSrc/RuntimeConfigExport.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Invoke-Java (@($out, $snakeYaml, $jsonJar) -join $sep) @('cn.xianhua.pocketkit.proxy.RuntimeConfigExport', $configs, $root)

$schema = if ($env:SINGBOX_SCHEMA) { $env:SINGBOX_SCHEMA } else { Join-Path $repairDir 'schema.json' }
$jsonFiles = (Get-ChildItem "$configs/*.json").FullName
if (Test-Path $schema) {
    & $py -B (Join-Path $PSScriptRoot 'schema-check.py') --schema $schema @jsonFiles
} else {
    & $py -B (Join-Path $PSScriptRoot 'schema-check.py') @jsonFiles
}
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }

# 7. NetworkHandoffCoordinator 纯 Java 弱网切网与 TUN 重绑定自测（零 Android / libbox 依赖）
& $javac -encoding UTF-8 -nowarn -d $out `
    "$proxySrc/NetworkHandoffCoordinator.java" "$testSrc/NetworkHandoffSelfTest.java"
if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
Invoke-Java $out @('cn.xianhua.pocketkit.proxy.NetworkHandoffSelfTest')

$singboxExe = if ($env:SINGBOX_BIN) { $env:SINGBOX_BIN } else { Join-Path $repairDir "sing-box$exe" }
if (Test-Path $singboxExe) {
    foreach ($cfg in $jsonFiles) {
        & $singboxExe check -c $cfg
        if ($LASTEXITCODE -ne 0) { exit $LASTEXITCODE }
    }
    Write-Output "sing-box native check passed ($($jsonFiles.Count) configs)"
}
