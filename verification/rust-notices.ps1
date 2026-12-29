#requires -Version 7.3
# Run after fetching the locked Android dependencies. No builds or downloads.
param([switch]$Check)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = Split-Path $PSScriptRoot
$assets = "$root/android-dwg/app/src/main/assets/licenses/rust"
$target = 'aarch64-linux-android'

function Save-Notice([string]$Name, [string]$Content) {
    $file = Join-Path $assets $Name
    $normalized = $Content.Replace("`r`n", "`n") -replace '(?m)[ \t]+$', ''
    if ($Check) {
        if ([IO.File]::ReadAllText($file).Replace("`r`n", "`n") -cne $normalized) {
            throw "Stale Rust notices in $Name"
        }
    } else {
        [IO.Directory]::CreateDirectory($assets) | Out-Null
        [IO.File]::WriteAllText($file, $normalized)
    }
}

# Share identical license texts, retaining each original attribution and file name.
$notices = [Collections.Specialized.OrderedDictionary]::new([StringComparer]::Ordinal)
function Add-Notice([string]$Label, [string]$Body) {
    $body = $Body.Replace("`r`n", "`n").TrimEnd()
    if (!$body) { throw "Empty notice for $Label" }
    if (!$notices.Contains($body)) { $notices[$body] = [Collections.Generic.List[string]]::new() }
    $notices[$body].Add($Label)
}

$oldPath = $env:PATH
$oldCargo = $env:CARGO_HOME
try {
    if (Test-Path "$root/.local/rust/bin") {
        $env:PATH = "$root/.local/rust/bin$([IO.Path]::PathSeparator)$oldPath"
    }
    if (Test-Path "$root/.local/cargo") { $env:CARGO_HOME = "$root/.local/cargo" }
    $sysroot = rustc --print sysroot
    $version = rustc --version
    $metadata = cargo metadata --locked --offline --manifest-path "$root/cad-core/Cargo.toml" `
        --format-version 1 --filter-platform $target | ConvertFrom-Json -AsHashtable
} finally {
    $env:PATH = $oldPath
    $env:CARGO_HOME = $oldCargo
}

$packages = $metadata.packages | Where-Object id -ne $metadata.resolve.root | Sort-Object name, version -Culture en-US
$index = [Collections.Generic.List[string]]::new()
$docs = "$sysroot/share/doc/rust"
$library = [IO.File]::ReadAllText("$docs/COPYRIGHT-library.html")
Add-Notice 'Rust standard library and cesu8 (Apache-2.0)' ([IO.File]::ReadAllText("$docs/licenses/Apache-2.0.txt"))
foreach ($package in $packages) {
    $name = $package.name
    $id = "$name $($package.version)"
    $dir = Split-Path $package.manifest_path
    if ($name -eq 'acadrust') {
        $revision = $package.source.Split('#')[-1]
        if ($revision -notmatch '^[0-9a-f]{40}$' -or (git -C $dir rev-parse HEAD) -ne $revision) {
            throw "Unexpected ACadRust checkout"
        }
        git -C $dir diff --quiet HEAD --
        $source = "https://github.com/hakanaktt/acadrust/tree/$revision"
        $acadrust = "ACadRust $($package.version) by $($package.authors -join ', ') is available under MPL-2.0.`nDownload its source from $source"
    } elseif ($package.source -eq 'registry+https://github.com/rust-lang/crates.io-index') {
        $source = "https://crates.io/crates/$name/$($package.version)"
    } else {
        throw "Review new source for $id"
    }
    $index.Add("$id | $($package.license) | $source")
    # The macro crates omit the workspace license files from their archives.
    $label = $id
    if ($name -in 'jni-sys-macros', 'whichever-macros') {
        $parent = $packages | Where-Object {
            $_.name -eq $name.Replace('-macros', '') -and $_.version -eq $package.version -and
            $_.repository -eq $package.repository -and $_.license -eq $package.license
        }
        if (!$parent) { throw "Missing workspace license for $id" }
        $dir = Split-Path $parent.manifest_path
        $label += " (from $($parent.name) $($parent.version))"
    }
    $files = Get-ChildItem -LiteralPath $dir -File | Where-Object {
        $_.Name -match '^(LICENSE|COPYRIGHT|NOTICE|THIRD_PARTY_NOTICES|COPYING|UNLICENSE)'
    } | Sort-Object Name -Culture en-US
    if (!$files) { throw "Missing notices for $id" }
    foreach ($file in $files) {
        Add-Notice "$label / $($file.Name)" ([IO.File]::ReadAllText($file.FullName))
    }
    if ($name -eq 'cesu8') {
        $header = Get-Content "$dir/src/lib.rs" -TotalCount 8
        Add-Notice "$id / src/lib.rs" ($header -join "`n")
    }
}
if (!$acadrust) { throw 'Missing ACadRust source' }
$lines = @(
    'OpenCadCloud Android | Rust third-party notices'
    ''
    $acadrust
    ''
    "Rust standard library ($version) | See COPYRIGHT-library.html"
    ''
    "Cargo dependencies for $target, including build tools"
    'Package and version | Declared license | Source'
    $index
    foreach ($notice in $notices.GetEnumerator()) {
        ''
        '========================================================================'
        $notice.Value
        ''
        $notice.Key
    }
)
Save-Notice 'NOTICE.txt' (($lines -join "`n") + "`n")
Save-Notice 'COPYRIGHT-library.html' $library
Write-Output "Rust notices OK ($($packages.Count) packages and $version)"
