param(
    [Parameter(Mandatory=$true)][string]$Sdk,
    [Parameter(Mandatory=$true)][string]$Jdk,
    [Parameter(Mandatory=$true)][string]$Gradle
)
$ErrorActionPreference = 'Stop'
$root = Split-Path -Parent $PSScriptRoot
$env:ANDROID_HOME = (Resolve-Path -LiteralPath $Sdk).Path
$env:ANDROID_SDK_ROOT = $env:ANDROID_HOME
$env:JAVA_HOME = (Resolve-Path -LiteralPath $Jdk).Path
$tool = (Resolve-Path -LiteralPath $Gradle).Path
$readelf = Join-Path $env:ANDROID_HOME 'ndk\27.0.12077973\toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe'
$tools = Join-Path $env:ANDROID_HOME 'build-tools\35.0.0'
foreach ($required in @(
    $readelf,
    (Join-Path $tools 'apksigner.bat'),
    (Join-Path $tools 'zipalign.exe'),
    (Join-Path $env:JAVA_HOME 'bin\javac.exe'),
    (Join-Path $env:ANDROID_HOME 'platforms\android-35\android.jar'),
    (Join-Path $env:ANDROID_HOME 'cmake\3.22.1\bin\cmake.exe')
)) {
    if (!(Test-Path -LiteralPath $required -PathType Leaf)) { throw "Missing tool or platform: $required" }
}
$rb = Join-Path $root 'third_party\rubberband-4.0.0'
$archive = "$rb.tar.bz2"
if ((Get-FileHash -LiteralPath $archive -Algorithm SHA256).Hash.ToLowerInvariant() -ne
    'af050313ee63bc18b35b2e064e5dce05b276aaf6d1aa2b8a82ced1fe2f8028e9') {
    throw 'Rubber Band source archive failed SHA-256 verification'
}
if (!(Test-Path -LiteralPath (Join-Path $rb 'single\RubberBandSingle.cpp'))) {
    tar.exe -xjf $archive -C (Join-Path $root 'third_party')
    if ($LASTEXITCODE -ne 0) { throw 'Rubber Band extraction failed' }
}
Push-Location -LiteralPath $root
try {
    & $tool --no-daemon :app:assembleDebug
    if ($LASTEXITCODE -ne 0) { throw 'Gradle build failed' }
    $apk = Join-Path $root 'app\build\outputs\apk\debug\app-debug.apk'
    $env:PATH = "$(Join-Path $env:JAVA_HOME 'bin');$env:PATH"
    & (Join-Path $tools 'apksigner.bat') verify --verbose --print-certs $apk
    if ($LASTEXITCODE -ne 0) { throw 'APK signature failed verification' }
    & (Join-Path $tools 'zipalign.exe') -c -P 16 -v 4 $apk
    if ($LASTEXITCODE -ne 0) { throw 'APK alignment failed verification' }

    $aapt = Join-Path $tools 'aapt2.exe'
    $badging = (& $aapt dump badging $apk | Out-String)
    if ($LASTEXITCODE -ne 0) { throw 'APK badging failed' }
    Write-Output $badging
    if ($badging -notmatch "package: name='dev\.magicvoice\.local'" -or
        $badging -notmatch "launchable-activity: name='dev\.magicvoice\.local\.MainActivity'" -or
        $badging -notmatch "native-code: 'arm64-v8a'" -or $badging -notmatch 'application-debuggable') {
        throw 'Unexpected package, launcher, ABI or debugging flag'
    }
    $permissions = (& $aapt dump permissions $apk | Out-String)
    if ($LASTEXITCODE -ne 0) { throw 'APK permission inspection failed' }
    Write-Output $permissions
    $declared = [regex]::Matches($permissions, "uses-permission(?:-sdk-\d+)?: name='([^']+)'")
    $expected = @('RECORD_AUDIO', 'SYSTEM_ALERT_WINDOW', 'FOREGROUND_SERVICE',
                  'FOREGROUND_SERVICE_MICROPHONE', 'FOREGROUND_SERVICE_SPECIAL_USE', 'POST_NOTIFICATIONS') |
        ForEach-Object { "android.permission.$_" }
    $actual = @($declared | ForEach-Object { $_.Groups[1].Value })
    if ($actual.Count -ne $expected.Count -or (Compare-Object $expected $actual)) {
        throw 'Unexpected APK permission set'
    }
    Add-Type -AssemblyName System.IO.Compression.FileSystem
    $check = Join-Path $root 'app\build\apk-verify'
    New-Item -ItemType Directory -Force $check | Out-Null
    $zip = [IO.Compression.ZipFile]::OpenRead($apk)
    try {
        $entries = @($zip.Entries | Where-Object { $_.FullName -match '^lib/[^/]+/.+\.so$' })
        if ($entries.Count -ne 3 -or @($entries | Where-Object { $_.FullName -notlike 'lib/arm64-v8a/*' }).Count -ne 0) {
            throw 'Unexpected native library or ABI layout'
        }
        foreach ($entryName in @('classes.dex','assets/RubberBand-COPYING.txt','assets/THIRD-PARTY.txt')) {
            if ($null -eq $zip.GetEntry($entryName)) { throw "Missing APK entry: $entryName" }
        }
        $dexPaths = @()
        foreach ($dexEntry in @($zip.Entries | Where-Object { $_.FullName -match '^classes(?:\d+)?\.dex$' })) {
            $dexPath = Join-Path $check $dexEntry.Name
            [IO.Compression.ZipFileExtensions]::ExtractToFile($dexEntry, $dexPath, $true)
            $dexPaths += $dexPath
        }
        Write-Output ($zip.Entries | Select-Object -ExpandProperty FullName)
        foreach ($entry in $entries) {
            [IO.Compression.ZipFileExtensions]::ExtractToFile($entry, (Join-Path $check $entry.Name), $true)
        }
    } finally { $zip.Dispose() }

    $core = Join-Path $check 'libmagicvoice_rc1.so'
    $jni = Join-Path $check 'libmagicvoice_jni.so'
    foreach ($lib in @($core, $jni)) {
        $elf = (& $readelf -h -l -d --dyn-syms --wide $lib | Out-String)
        if ($LASTEXITCODE -ne 0) { throw "readelf failed: $lib" }
        Write-Output $elf
        if ($elf -notmatch 'AArch64' -or $elf -notmatch ("SONAME.*" + [regex]::Escape([IO.Path]::GetFileName($lib)))) {
            throw "Machine or SONAME check failed: $lib"
        }
        $bytes = [Text.Encoding]::ASCII.GetString([IO.File]::ReadAllBytes($lib))
        if ($elf -match 'RUNPATH|RPATH|librubberband\.so|libfftw|libsamplerate' -or $bytes.Contains('/data/data/com.termux')) {
            throw "Unexpected native dependency or runtime path: $lib"
        }
    }
    $coreSymbols = & $readelf --dyn-syms --wide $core
    if (@($coreSymbols | Select-String 'mv_\w+@@MV_1').Count -ne 14) { throw 'C API export count mismatch' }
    $jniSymbols = & $readelf --dyn-syms --wide $jni
    if (@($jniSymbols | Select-String 'Java_dev_magicvoice_local_NativeEngine_').Count -ne 12) {
        throw 'JNI export count mismatch'
    }
    $dex = foreach ($dexPath in $dexPaths) {
        & (Join-Path $tools 'dexdump.exe') $dexPath
        if ($LASTEXITCODE -ne 0) { throw "dexdump failed: $dexPath" }
    }
    $dex = $dex -join [char]10
    if ($dex -notmatch 'Ldev/magicvoice/local/NativeEngine;') {
        throw 'DEX is missing the JNI caller'
    }
    $methods = @('create','warmUp','start','setEffect','push','process','processTap','disableMonitor','finish','render','stats','destroy')
    $dexNative = $dex -split '\r?\n' | Select-String -Pattern 'NATIVE' -Context 3,0
    foreach ($method in $methods) {
        if (($jniSymbols -join [char]10) -notmatch "(?m)Java_dev_magicvoice_local_NativeEngine_$method\s*$" -or
            ($dexNative | Out-String) -notmatch "name\s+: '$method'") {
            throw "JNI/DEX method mismatch: $method"
        }
    }
    Write-Output "Verified DEX/JNI method names: $($methods -join ', ')"
    $jniDynamic = (& $readelf -d --wide $jni | Out-String)
    if ($jniDynamic -notmatch 'NEEDED.*libmagicvoice_rc1\.so') { throw 'JNI is missing its RC1 dependency' }
    Write-Output "Verified APK: $apk"
    Get-FileHash -LiteralPath $apk -Algorithm SHA256
} finally { Pop-Location }
