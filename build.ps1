$ErrorActionPreference = 'Stop'

$ProjectRoot = $PSScriptRoot

function Resolve-JdkBin {
    if ($env:JAVA_HOME) {
        $candidate = Join-Path $env:JAVA_HOME 'bin'
        if (Test-Path (Join-Path $candidate 'javac.exe')) {
            return $candidate
        }
    }
    $javacCmd = Get-Command 'javac.exe' -ErrorAction SilentlyContinue
    if ($javacCmd) {
        return (Split-Path -Parent $javacCmd.Source)
    }
    throw 'JDK 11+ not found. Please set JAVA_HOME or add javac.exe to PATH.'
}

function Resolve-SdkRoot([string]$RootDir) {
    $localProps = Join-Path $RootDir 'local.properties'
    if (Test-Path $localProps) {
        foreach ($rawLine in (Get-Content -Path $localProps)) {
            $line = $rawLine.Trim()
            if ($line.StartsWith('#') -or -not $line.StartsWith('sdk.dir=')) {
                continue
            }
            $val = $line.Substring(8).Trim()
            $val = ($val -replace '\\\\', '\') -replace '\\:', ':'
            if ($val -and (Test-Path $val)) {
                return $val
            }
        }
    }
    foreach ($envVar in @($env:ANDROID_SDK_ROOT, $env:ANDROID_HOME)) {
        if ($envVar -and (Test-Path $envVar)) {
            return $envVar
        }
    }
    throw 'Android SDK not found. Configure local.properties (sdk.dir=...) or ANDROID_SDK_ROOT / ANDROID_HOME.'
}

function Resolve-AndroidJar([string]$Sdk) {
    $preferred = Join-Path $Sdk 'platforms\android-36\android.jar'
    if (Test-Path $preferred) {
        return $preferred
    }
    $platformsDir = Join-Path $Sdk 'platforms'
    if (-not (Test-Path $platformsDir)) {
        throw "Android platforms directory not found: $platformsDir"
    }
    $candidates = Get-ChildItem -Path $platformsDir -Directory | Sort-Object {
        if ($_.Name -match '(\d+)') { [int]$matches[1] } else { 0 }
    } -Descending
    foreach ($dir in $candidates) {
        $jarPath = Join-Path $dir.FullName 'android.jar'
        if (Test-Path $jarPath) {
            return $jarPath
        }
    }
    throw "No android.jar found under $platformsDir"
}

function Resolve-BuildTools([string]$Sdk) {
    $btRoot = Join-Path $Sdk 'build-tools'
    if (-not (Test-Path $btRoot)) {
        throw "Android build-tools directory not found: $btRoot"
    }
    $latest = Get-ChildItem -Path $btRoot -Directory | Sort-Object {
        try {
            [version]($_.Name -replace '-.*$', '')
        } catch {
            [version]'0.0'
        }
    } -Descending | Select-Object -First 1
    if (-not $latest) {
        throw "No build-tools version found under $btRoot"
    }
    return $latest.FullName
}

$JdkBin = Resolve-JdkBin
$SdkRoot = Resolve-SdkRoot $ProjectRoot
$AndroidJar = Resolve-AndroidJar $SdkRoot
$BuildTools = Resolve-BuildTools $SdkRoot

$Javac = Join-Path $JdkBin 'javac.exe'
$Jar = Join-Path $JdkBin 'jar.exe'
$Keytool = Join-Path $JdkBin 'keytool.exe'
$Aapt2 = Join-Path $BuildTools 'aapt2.exe'
$D8 = Join-Path $BuildTools 'd8.bat'
$Zipalign = Join-Path $BuildTools 'zipalign.exe'
$Apksigner = Join-Path $BuildTools 'apksigner.bat'

foreach ($tool in @($Javac, $Jar, $Keytool, $AndroidJar, $Aapt2, $D8, $Zipalign, $Apksigner)) {
    if (-not (Test-Path $tool)) {
        throw "Required build tool or SDK file not found: $tool"
    }
}

$BuildDir = Join-Path $ProjectRoot 'build'
$StubClassesDir = Join-Path $BuildDir 'classes\xposed-stub'
$AppClassesDir = Join-Path $BuildDir 'classes\app'
$DexDir = Join-Path $BuildDir 'dex'
$LibsDir = Join-Path $ProjectRoot 'app\libs'
$KeystoreDir = Join-Path $ProjectRoot 'keystore'
$DistDir = Join-Path $ProjectRoot 'dist'

if (Test-Path $BuildDir) {
    Remove-Item -Recurse -Force $BuildDir
}
New-Item -ItemType Directory -Force -Path $StubClassesDir, $AppClassesDir, $DexDir, $LibsDir, $KeystoreDir, $DistDir | Out-Null

function Assert-ExitZero([string]$StepName) {
    if ($LASTEXITCODE -ne 0) {
        throw "$StepName failed with exit code $LASTEXITCODE"
    }
}

Write-Host '[1/7] Compiling Xposed API 82 compile-only stub...'
$StubSrcRoot = Join-Path $ProjectRoot 'xposed-stub\src\main\java'
$StubSources = Get-ChildItem -Path $StubSrcRoot -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
& $Javac -encoding UTF-8 -source 11 -target 11 -Xlint:-options -classpath "$AndroidJar" -d "$StubClassesDir" $StubSources
Assert-ExitZero 'javac (xposed-stub)'

$XposedStubJar = Join-Path $LibsDir 'xposed-api-82.jar'
& $Jar cf "$XposedStubJar" -C "$StubClassesDir" .
Assert-ExitZero 'jar (xposed-api-82.jar)'

Write-Host '[2/7] Compiling KeepAlive module Java sources...'
$AppSrcRoot = Join-Path $ProjectRoot 'app\src\main\java'
$AppSources = Get-ChildItem -Path $AppSrcRoot -Recurse -Filter '*.java' | ForEach-Object { $_.FullName }
& $Javac -encoding UTF-8 -g -source 11 -target 11 -Xlint:-options -classpath "$AndroidJar;$XposedStubJar" -d "$AppClassesDir" $AppSources
Assert-ExitZero 'javac (app)'

$AppClassesJar = Join-Path $BuildDir 'app-classes.jar'
& $Jar cf "$AppClassesJar" -C "$AppClassesDir" .
Assert-ExitZero 'jar (app-classes.jar)'

Write-Host '[3/7] Converting app classes to DEX via d8 (compileOnly stub excluded)...'
& $D8 --min-api 29 --lib "$AndroidJar" --output "$DexDir" "$AppClassesJar"
Assert-ExitZero 'd8'

Write-Host '[4/7] Compiling & linking Android resources, manifest, and assets...'
$ResZip = Join-Path $BuildDir 'res.zip'
$UnalignedApk = Join-Path $BuildDir 'app-unaligned.apk'
$ResDir = Join-Path $ProjectRoot 'app\src\main\res'
$ManifestPath = Join-Path $ProjectRoot 'app\src\main\AndroidManifest.xml'
$AssetsDir = Join-Path $ProjectRoot 'app\src\main\assets'

& $Aapt2 compile --dir "$ResDir" -o "$ResZip"
Assert-ExitZero 'aapt2 compile'

& $Aapt2 link `
    -o "$UnalignedApk" `
    -I "$AndroidJar" `
    --manifest "$ManifestPath" `
    -A "$AssetsDir" `
    --min-sdk-version 29 `
    --target-sdk-version 34 `
    --version-code 2 `
    --version-name '1.0.1' `
    "$ResZip"
Assert-ExitZero 'aapt2 link'

Write-Host '[5/7] Injecting classes.dex into APK...'
& $Jar uf "$UnalignedApk" -C "$DexDir" 'classes.dex'
Assert-ExitZero 'jar (inject classes.dex)'

Write-Host '[6/7] Aligning APK...'
$AlignedApk = Join-Path $BuildDir 'app-aligned.apk'
& $Zipalign -f 4 "$UnalignedApk" "$AlignedApk"
Assert-ExitZero 'zipalign'

Write-Host '[7/7] Signing & verifying APK...'
$KeystorePath = if ($env:KEEPALIVE_KEYSTORE) { $env:KEEPALIVE_KEYSTORE } else { Join-Path $KeystoreDir 'debug.keystore' }
$KeyAlias = if ($env:KEEPALIVE_KEY_ALIAS) { $env:KEEPALIVE_KEY_ALIAS } else { 'androiddebugkey' }
$StorePass = if ($env:KEEPALIVE_STORE_PASS) { $env:KEEPALIVE_STORE_PASS } else { 'android' }
$KeyPass = if ($env:KEEPALIVE_KEY_PASS) { $env:KEEPALIVE_KEY_PASS } else { 'android' }

if (-not (Test-Path $KeystorePath)) {
    & $Keytool -genkeypair -noprompt `
        -keystore "$KeystorePath" `
        -alias "$KeyAlias" `
        -keyalg RSA -keysize 2048 -validity 10000 `
        -storepass "$StorePass" -keypass "$KeyPass" `
        -dname 'CN=Android Debug,O=Android,C=US'
    Assert-ExitZero 'keytool'
}

$OutputApk = Join-Path $DistDir 'KeepAlive-v1.0.1.apk'
& $Apksigner sign `
    --ks "$KeystorePath" `
    --ks-key-alias "$KeyAlias" `
    --ks-pass "pass:$StorePass" `
    --key-pass "pass:$KeyPass" `
    --out "$OutputApk" `
    "$AlignedApk"
Assert-ExitZero 'apksigner sign'

& $Apksigner verify --print-certs "$OutputApk"
Assert-ExitZero 'apksigner verify'

Write-Host "Build succeeded: $OutputApk"
