#requires -Version 7.3
# Windows-only upload signing. The Play app signing key is managed separately.
param([switch]$Initialize)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = $PSScriptRoot
$vault = Join-Path $env:LOCALAPPDATA 'OpenCadCloud/Signing/com.opencadcloud.dwgviewer'
$store = "$vault/upload.p12"
$secret = "$vault/upload.dpapi"
$jdk = "$root/android-dwg/tools/jdk17/bin"
if (!(Test-Path "$jdk/keytool.exe")) { $jdk = "$env:JAVA_HOME/bin" }
if ($Initialize) {
    if (Test-Path $vault) { throw 'Refusing to replace existing upload key directory' }
    New-Item -ItemType Directory -Path $vault | Out-Null
    $userSid = [Security.Principal.WindowsIdentity]::GetCurrent().User.Value
    icacls.exe $vault /inheritance:r /grant:r "*${userSid}:(OI)(CI)F" | Out-Null
    $random = [Convert]::ToBase64String([Security.Cryptography.RandomNumberGenerator]::GetBytes(36))
    ConvertTo-SecureString $random -AsPlainText -Force | ConvertFrom-SecureString |
        Set-Content -LiteralPath $secret -Encoding ascii -NoNewline
    $random = $null
}
$credential = [pscredential]::new('upload', (Get-Content $secret -Raw | ConvertTo-SecureString))
try {
    $env:OCC_UPLOAD_SECRET = $credential.GetNetworkCredential().Password
    if ($Initialize) {
        & "$jdk/keytool.exe" -genkeypair -alias upload -keystore $store -storetype PKCS12 -storepass:env OCC_UPLOAD_SECRET -keyalg RSA -keysize 4096 -sigalg SHA256withRSA -validity 10950 -dname 'CN=OpenCadCloud Android Upload'
        & "$jdk/keytool.exe" -exportcert -alias upload -rfc -keystore $store -storepass:env OCC_UPLOAD_SECRET -file "$vault/upload.pem"
        return
    }
    $bundle = "$root/android-dwg/app/build/play/outputs/bundle/release/app-release.aab"
    $dir = "$root/output/play-mpl"
    New-Item -ItemType Directory -Force -Path $dir | Out-Null
    $signed = "$dir/OpenCadCloud-1.1.7-10107.aab"
    $tool = "$root/.local/bundletool-all-1.18.3.jar"
    if ((Get-FileHash $tool).Hash -ne 'a099cfa1543f55593bc2ed16a70a7c67fe54b1747bb7301f37fdfd6d91028e29') { throw 'Unexpected bundletool' }
    $manifest = (& "$jdk/java.exe" -jar $tool dump manifest "--bundle=$bundle" --module=base) -join "`n"
    if ($manifest -notmatch 'package="com\.opencadcloud\.dwgviewer"' -or $manifest -notmatch 'android:label="OpenCadCloud DWG Viewer"' -or
        $manifest -notmatch 'android:versionCode="10107"' -or $manifest -notmatch 'android:versionName="1\.1\.7"' -or
        $manifest -match 'android:debuggable="true"|<instrumentation|<profileable|\.acadrust\.lab') { throw 'Unexpected production manifest' }
    $archive = [IO.Compression.ZipFile]::OpenRead($bundle)
    try {
        $paths = $archive.Entries.FullName
        if (!$archive.GetEntry("BUNDLE-METADATA/com.android.tools.build.obfuscation/proguard.map")) { throw "Missing R8 mapping" }
        $foreign = $paths | Where-Object { $_ -like 'base/lib/*' -and $_ -notlike 'base/lib/arm64-v8a/*' }
        if ($foreign) { throw 'Unsupported ABI in Play bundle' }
        foreach ($lib in 'cad_core','cgretained','opencadcloud') {
            if (!$archive.GetEntry("base/lib/arm64-v8a/lib$lib.so")) { throw "Missing native library $lib" }
        }
        foreach ($entry in $archive.Entries) {
            if ($entry.FullName -notmatch '^base/(dex/.+\.dex|lib/arm64-v8a/lib(cad_core|cgretained|opencadcloud)\.so)$') { continue }
            $reader = [IO.StreamReader]::new($entry.Open(), [Text.Encoding]::ASCII, $false)
            try { $data = $reader.ReadToEnd() } finally { $reader.Dispose() }
            if ($data -cmatch 'OpenCadCloudBench|OpenCadCloudDecode|benchmarkFrame|OccFrame|OccTiming|OccGeometry|LabFrameCapture|bench/(SceneCapture|DrawingDeviceChecks|CadFixtures|ViewportCheck);|VulkanNative_(capture|stats)') {
                throw "Lab code in $($entry.FullName): $($Matches[0])"
            }
        }
    } finally { $archive.Dispose() }
    $staged = "$dir/staged-$([guid]::NewGuid()).aab"
    & "$jdk/jarsigner.exe" -keystore $store -storepass:env OCC_UPLOAD_SECRET -sigalg SHA256withRSA -digestalg SHA-256 -signedjar $staged $bundle upload
    & "$jdk/jarsigner.exe" -verify -strict -keystore $store -storepass:env OCC_UPLOAD_SECRET $staged upload
    & "$jdk/java.exe" -jar $tool validate "--bundle=$staged" | Out-Null
    Copy-Item "$vault/upload.pem" "$dir/upload-certificate.pem"
    Move-Item -LiteralPath $staged -Destination $signed -Force
    Get-FileHash $signed | Select-Object -ExpandProperty Hash
} finally {
    Remove-Item Env:OCC_UPLOAD_SECRET -ErrorAction SilentlyContinue
}
