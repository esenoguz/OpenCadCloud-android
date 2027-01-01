param([switch]$LabTransfers, [switch]$LabRelease)
$ErrorActionPreference = 'Stop'
$variant = if ($LabRelease) { 'release' } else { 'debug' }
$apk = Join-Path $PSScriptRoot "../android-dwg/app/build/outputs/apk/$variant/app-arm64-v8a-$variant.apk"
$aapt = Join-Path $env:ANDROID_HOME 'build-tools/35.0.0/aapt.exe'
$manifest = & $aapt dump xmltree $apk AndroidManifest.xml
if ($LASTEXITCODE -ne 0 -or !($manifest -match 'package="com\.opencadcloud\.acadrust\.lab"')) {
    throw 'Expected the isolated ACadRust lab package'
}
if (!($manifest -match 'android:name\([^)]+\)="android\.permission\.INTERNET"')) {
    throw 'Missing Internet permission for cloud features'
}
foreach ($flag in 'allowBackup', 'fullBackupContent', 'usesCleartextTraffic') {
    if (!($manifest -match "android:$flag\([^)]+\)=\(type 0x12\)0x0\b")) {
        throw "Expected disabled $flag"
    }
}
if (!($manifest -match 'android:dataExtractionRules\([^)]+\)=@0x[0-9a-f]+')) {
    throw 'Missing data extraction rules'
}
# Release builds shorten resource paths. Resolve the manifest reference.
$ruleId = [regex]::Match(($manifest -join "`n"),'android:dataExtractionRules\([^)]+\)=@(0x[0-9a-f]+)').Groups[1].Value
$table = (& $aapt dump --values resources $apk) -join "`n"
$rulePath = [regex]::Match($table,"resource $ruleId [^\n]+:xml/data_extraction_rules:[^\n]+\n\s+\(string\d+\) `"(res/[^`"]+\.xml)`"").Groups[1].Value
if (!$rulePath) { throw 'Cannot resolve manifest extraction rules' }
$rules = & $aapt dump xmltree $apk $rulePath
if ($LASTEXITCODE -ne 0 -or @($rules -match 'E: exclude ').Count -ne 27) {
    throw 'Expected the device and cloud transfer exclusions'
}
$probes = @('LoginCheckActivity', 'AttachmentReviewActivity', 'LabTransfers')
$instrumented = [bool]($manifest -match 'E: instrumentation')
if ($instrumented -ne $LabTransfers.IsPresent) { throw 'Unexpected instrumentation configuration' }
foreach ($probe in $probes) {
    $registered = [bool]($manifest -match "com\.opencadcloud\.bench\.$probe\x22")
    if ($registered -ne $LabTransfers.IsPresent) { throw "Unexpected registration for $probe" }
}
$probes += 'CadFixtures'
$zip = [System.IO.Compression.ZipFile]::OpenRead((Resolve-Path $apk).Path)
try {
    $notice = $zip.GetEntry('assets/licenses/Android-runtime.txt').Open()
    try {
        $actual = [Convert]::ToHexString([Security.Cryptography.SHA256]::HashData($notice))
        $expected = Get-FileHash "$PSScriptRoot/../android-dwg/app/src/lab/assets/licenses/Android-runtime.txt"
        if ($actual -ne $expected.Hash) { throw 'Lab dependency notices mismatch' }
    } finally { $notice.Dispose() }
    if ($LabRelease) {
        if ($manifest -match 'android:debuggable\([^)]+\)=\(type 0x12\)0xffffffff') { throw 'Debuggable lab release' }
        if (!$zip.GetEntry('assets/dexopt/baseline.prof')) { throw 'Missing lab baseline profile' }
    }
    $native = $zip.GetEntry('lib/arm64-v8a/libcad_core.so').Open()
    try {
        $reader = [IO.StreamReader]::new($native, [Text.Encoding]::ASCII, $false)
        $symbols = $reader.ReadToEnd()
        foreach ($method in 'sample', 'blank') {
            if ($symbols.Contains("Java_com_opencadcloud_bench_CadFixtures_$method") -ne $LabTransfers.IsPresent) {
                throw "Unexpected native test method packaging for $method"
            }
        }
        foreach ($method in 'sample', 'blank', 'inspect', 'appendLine') {
            if ($symbols.Contains("Java_com_opencadcloud_acadrust_CadEngine_$method")) {
                throw "Obsolete Android entry point $method"
            }
        }
    } finally { $native.Dispose() }
    $classes = @{}
    foreach ($entry in $zip.Entries) {
        if ($entry.FullName -notmatch '^classes[0-9]*\.dex$') { continue }
        $stream = $entry.Open()
        try {
            $content = [byte[]]::new($entry.Length)
            $stream.ReadExactly($content, 0, $content.Length)
            $dex = [Text.Encoding]::ASCII.GetString($content)
            foreach ($probe in $probes) {
                if ($dex.Contains("Lcom/opencadcloud/bench/$probe;")) { $classes[$probe] = $true }
            }
        } finally { $stream.Dispose() }
    }
    foreach ($probe in $probes) {
        if ($classes.ContainsKey($probe) -ne $LabTransfers.IsPresent) {
            throw "Unexpected test code packaging for $probe"
        }
    }
} finally { $zip.Dispose() }
if ($LabTransfers) {
    $blocks = ($manifest -join "`n") -split '(?m)^[ ]*E: '
    foreach ($activity in 'LoginCheckActivity','AttachmentReviewActivity') {
        $entry = @($blocks | Where-Object { $_ -match '^activity ' -and $_ -match $activity })
        if ($entry.Count -ne 1 -or $entry[0] -notmatch 'android:exported\([^)]+\)=\(type 0x12\)0x0\b') {
            throw "Expected a private $activity"
        }
    }
    if (!($manifest -match 'android:targetPackage\([^)]+\)="com\.opencadcloud\.acadrust\.lab"')) {
        throw 'Unexpected instrumentation target'
    }
}
Write-Output "ARM64 lab manifest verified. Instrumentation enabled = $instrumented"
