param([switch]$LabRelease, [switch]$Offline, [switch]$WriterOnly, [switch]$Candidate, [switch]$DeviceSamples, [switch]$SnapReplay, [switch]$RepeatSample, [switch]$ChangeSample, [switch]$ReopenSample, [switch]$PenSample, [switch]$LegacyPenSample, [switch]$BoxSample, [switch]$LegacyBoxSample, [switch]$CloudSample, [switch]$LegacyCloudSample, [switch]$WideModelSample, [switch]$LayeredModelSample, [switch]$PolylineModelSample, [switch]$LabelBoxSample, [switch]$HatchModelSample, [switch]$BlockStrokeSample, [switch]$BlockBoxSample, [switch]$MixedCloudSample, [switch]$MixedEditSample, [switch]$SourceLineSample, [switch]$SourcePathSample, [switch]$PathDeletionSample, [switch]$SolidSample, [switch]$BlockPathSample, [switch]$PlainPathSample, [switch]$TrustedPathSample, [switch]$BlankPlanSample, [switch]$LegacyPictureSample, [switch]$DimensionSample, [switch]$TableSample, [switch]$R2013Sample, [switch]$R2010Sample, [switch]$ReaderBench, [switch]$LabTransfers, [string]$CompatibilityPathSample)
$ErrorActionPreference = 'Stop'
Set-StrictMode -Version Latest
function Assert-ExitCode([string]$stage) {
    if ($LASTEXITCODE -ne 0) { throw "$stage failed ($LASTEXITCODE)" }
}
Push-Location $PSScriptRoot
try {
    $tools = Join-Path $PSScriptRoot 'android-dwg/tools'
    if (Test-Path "$tools/jdk17/bin/java.exe") { $env:JAVA_HOME = (Resolve-Path "$tools/jdk17").Path }
    if (Test-Path "$tools/sdk") { $env:ANDROID_HOME = (Resolve-Path "$tools/sdk").Path }
    if (!$env:ANDROID_HOME) { $env:ANDROID_HOME = $env:ANDROID_SDK_ROOT }
    if (!$env:ANDROID_HOME) { throw 'Set ANDROID_HOME to the Android SDK directory.' }
    $env:Path = "$PSScriptRoot\.local\rust\bin;$env:JAVA_HOME\bin;$env:Path"
    if (Test-Path .local/cargo) { $env:CARGO_HOME = "$PSScriptRoot\.local\cargo" }
    $gradle = "$tools/gradle/bin/gradle.bat"
    if (!(Test-Path $gradle) -and $env:GRADLE_HOME) { $gradle = "$env:GRADLE_HOME/bin/gradle.bat" }
    if (!(Test-Path $gradle)) { $gradle = 'gradle.bat' }
    $flags = @()
    if ($LabRelease) {
        if (!$WriterOnly -or $Candidate) { throw 'Use -LabRelease with -WriterOnly and optional -Offline.' }
        $flags += '-PlabRelease=true'
    }
    if ($Candidate) {
        if (!$WriterOnly) { throw 'Use -Candidate with -WriterOnly.' }
        # Force only Kotlin to compile from source, independent of the previous lab variant.
        $flags += @('-Pkotlin.incremental=false', '--no-build-cache', ':app:compileDebugKotlin', '--rerun')
    }
    if ($SnapReplay) { $flags += '-PsnapReplay' }
    if ($ReaderBench) { $flags += '-PreaderBench=true' }
    if ($LabTransfers) { $flags += '-PlabTransfers=true' }
    if ($Offline) { $flags += '--offline'; $env:CARGO_NET_OFFLINE = 'true' }
    Push-Location android-dwg
    try {
        if ($WriterOnly) {
            if ($PSBoundParameters.Keys | Where-Object { $_ -notin 'Offline','WriterOnly','Candidate','LabRelease' }) {
                throw 'Use -WriterOnly with optional -Offline and -Candidate. Run sample suites separately.'
            }
            $verify = if ($LabRelease) { ':app:verifyReleaseWriterApks' } else { ':app:verifyDebugWriterApks' }
            & $gradle @flags $verify --max-workers=3
        } else {
            & $gradle @flags :app:verifyDebugWriterApks :app:compileDebugAndroidTestKotlin :app:testDebugUnitTest --max-workers=3
        }
        Assert-ExitCode 'Android'
    } finally { Pop-Location }
    & ./verification/check-package.ps1 -LabTransfers:$LabTransfers -LabRelease:$LabRelease
    if ($WriterOnly) {
        'Writer APK and package verified. Device and full regression checks were not run.'
        return
    }
    $dotnet = "$tools/dotnet/dotnet.exe"
    if (!(Test-Path $dotnet)) { $dotnet = 'dotnet.exe' }
    $restore = @()
    if ($Offline) { $restore += '--no-restore' }
    & $dotnet build verification -c Release @restore
    Assert-ExitCode 'Independent reader'
    function Read-SyntheticDrawing([string]$name, [int]$count) {
        $json = & $dotnet verification/bin/Release/net10.0/DwgCheck.dll "output/$name.dwg"
        Assert-ExitCode $name
        $doc = $json | ConvertFrom-Json
        if ($doc.total -ne $count -or @($doc.notifications.psobject.Properties | Where-Object MemberType -eq NoteProperty).Count) {
            throw "Unexpected objects or reader warnings in $name"
        }
        return $doc
    }
    function Assert-TrustedPath {
        $base = Read-SyntheticDrawing BoxBase 12
        foreach ($name in 'TrustedAdded115','TrustedEdit115') {
            $plan = Read-SyntheticDrawing $name 13
            foreach ($key in 'lines','circles','texts','views','currentLayerHandle') {
                if (($plan.$key | ConvertTo-Json -Depth 10 -Compress) -cne
                    ($base.$key | ConvertTo-Json -Depth 10 -Compress)) { throw "$name changed $key" }
            }
            $path = $plan.polylines[0]
            $middle = if ($name -eq 'TrustedAdded115') { 350 } else { 220 }
            if ($plan.polylineCount -ne 1 -or $plan.pens.Count -ne 1 -or $plan.pens[0].marker -or
                $path.handle -cne '41' -or
                $path.layer -cne 'OpenCadCloud-Drawing' -or $path.weight -ne 25 -or $path.color -ne 1 -or
                $path.closed -or $path.flags -ne 0 -or $path.constantWidth -ne 0 -or $path.elevation -ne 0 -or
                ($path.normal -join ',') -ne '0,0,1' -or ($path.vertices.x -join ',') -ne "0,$middle,800" -or
                ($path.vertices.y -join ',') -ne '500,200,500') { throw "Unexpected path in $name" }
            foreach ($vertex in $path.vertices) {
                if ($vertex.bulge -ne 0 -or $vertex.startWidth -ne 0 -or $vertex.endWidth -ne 0) {
                    throw "Unexpected path width or curvature in $name"
                }
            }
        }
    }
    if ($TrustedPathSample) { Assert-TrustedPath }
    function Assert-DimensionPoint($actual, [double]$x, [double]$y) {
        if ($actual.Count -ne 3 -or $actual[2] -ne 0 -or
            [Math]::Abs($actual[0] - $x) -gt 1e-9 -or [Math]::Abs($actual[1] - $y) -gt 1e-9) {
            throw "Unexpected dimension point ($actual), expected ($x, $y, 0)"
        }
    }
    function Assert-BlankPlan {
        $null = Read-SyntheticDrawing Blank117 0
        $null = Read-SyntheticDrawing BlankSecond117 0
        $first = Read-SyntheticDrawing FirstLine117 1
        if ($first.lineCount -ne 1) { throw 'Expected a single LINE after the first save' }
        $line = $first.lines[0]
        if ($line.layer -cne 'OpenCadCloud' -or $line.weight -ne 25 -or $line.color -ne 7) {
            throw 'Unexpected first line style'
        }
        Assert-DimensionPoint $line.start -298.7967830628262 -40.10695074668805
        Assert-DimensionPoint $line.end 332.2192420183996 245.32084873390875
    }
    if ($BlankPlanSample) { Assert-BlankPlan }
    function Assert-DimensionPicture($dim, [int]$ink, [int]$value) {
        $type = if ($value -eq 50) { 'DimensionAligned' } else { 'DimensionLinear' }
        if ($dim.type -cne $type -or $dim.measurement -ne $value -or $dim.color -ne $ink -or
            $dim.layer -cne 'OpenCadCloud-Dimension' -or $dim.weight -ne 25 -or $dim.style -ne 'Standard' -or
            !$dim.anonymous -or $dim.attachment -ne 'MiddleCenter' -or ($dim.normal -join ',') -ne '0,0,1' -or
            $dim.lines.Count -ne 3 -or $dim.mtexts.Count -ne 1 -or $dim.texts.Count -ne 0) {
            throw "Invalid dimension $value or display block"
        }
        if (($dim.acad.code -join ',') -ne '1000,1002,1070,1070,1070,1070,1070,1040,1070,1040,1070,1040,1002' -or
            ($dim.acad.value -join ',') -cne 'DSTYLE,{,75,1,76,1,142,2.5,140,5,40,1,}') {
            throw "Incorrect local ACAD DSTYLE for dimension $value"
        }
        $label = $dim.mtexts[0]
        $header = [Convert]::ToUInt64($dim.blockHandle,16)
        $parts = @($dim.blockStart) + $dim.members + @($dim.blockEnd)
        if (!$header -or $parts.Count -ne 6 -or ($dim.members -join ',') -cne
            (($dim.lines.handle + @($label.handle)) -join ',')) { throw 'Invalid dimension block ownership' }
        for ($i=0; $i -lt 6; $i++) {
            if ([Convert]::ToUInt64($parts[$i],16) -ne ($header + $i + 1)) { throw 'Broken dimension handle sequence' }
        }
        foreach ($child in ($dim.lines + $dim.mtexts)) {
            if ($child.layer -cne $dim.layer -or $child.weight -ne 25 -or $child.color -ne $ink) {
                throw 'Dimension member style changed'
            }
        }
        Assert-DimensionPoint $dim.first 0 0
        if ($value -eq 60) { Assert-DimensionPoint $dim.second 60 50 }
        else { Assert-DimensionPoint $dim.second 30 40 }
        # Expected model coordinates for the vertical, aligned and edited horizontal pictures.
        switch ($value) {
            40 { $axis = 0,1; $mid = 45,20; $path = 50,0,50,40,52.5,-2.5,47.5,2.5,52.5,37.5,47.5,42.5 }
            50 { $axis = 0.6,0.8; $mid = 33.4,6.2; $path = 22.4,-16.8,52.4,23.2,22.9,-20.3,21.9,-13.3,52.9,19.7,51.9,26.7 }
            60 { $axis = 1,0; $mid = 30,70; $path = 0,65,60,65,-2.5,62.5,2.5,67.5,57.5,62.5,62.5,67.5 }
            30 { $axis = 1,0; $mid = 15,75; $path = 0,70,30,70,-2.5,67.5,2.5,72.5,27.5,67.5,32.5,72.5 }
        }
        if ($value -eq 30) { Assert-DimensionPoint $dim.definition 15 70 }
        elseif ($value -eq 60) { Assert-DimensionPoint $dim.definition 30 65 }
        else { Assert-DimensionPoint $dim.definition 50 20 }
        for ($i=0; $i -lt 3; $i++) {
            Assert-DimensionPoint $dim.lines[$i].start $path[4*$i] $path[4*$i+1]
            Assert-DimensionPoint $dim.lines[$i].end $path[4*$i+2] $path[4*$i+3]
        }
        Assert-DimensionPoint $dim.textMiddle $mid[0] $mid[1]
        Assert-DimensionPoint $label.position $mid[0] $mid[1]
        Assert-DimensionPoint $label.axis $axis[0] $axis[1]
        $angle = [Math]::Atan2($axis[1], $axis[0])
        if ($label.value -cne "$value.00" -or $label.height -ne 5 -or $label.width -ne 60 -or
            $label.attachment -ne 'MiddleCenter' -or [Math]::Abs($label.rotation - $angle) -gt 1e-9 -or
            ($type -eq 'DimensionLinear' -and [Math]::Abs($dim.rotation - $angle) -gt 1e-9)) {
            throw "Incorrect dimension label or rotation for $value"
        }
    }
    function Assert-DimensionCycle($base, [string]$prefix, [switch]$Tablet) {
        if ($Tablet) {
            $added = Read-SyntheticDrawing DimAdded 13
            $aligned = Read-SyntheticDrawing DimBoth 14
            $edited = Read-SyntheticDrawing DimEdit 14
            $removed = Read-SyntheticDrawing DimRemoved 13
        } else {
        $added = Read-SyntheticDrawing "$prefix-added" 13
        $aligned = Read-SyntheticDrawing "$prefix-aligned" 14
        $edited = Read-SyntheticDrawing "$prefix-edited" 14
        $removed = Read-SyntheticDrawing "$prefix-removed" 13
        }
        foreach ($plan in $added,$aligned,$edited,$removed) {
            if ($plan.dimensionCount -ne ($plan.total - 12)) { throw 'Unexpected dimension count' }
            foreach ($key in 'lines','texts','circles') {
                if (($plan.$key | ConvertTo-Json -Depth 8 -Compress) -cne ($base.$key | ConvertTo-Json -Depth 8 -Compress)) {
                    throw "Dimension operation changed existing $key"
                }
            }
            # DWG stores *D without the ordinal. ACadSharp numbers anonymous blocks on each read.
            $names = ($plan.dimensions.block | Sort-Object) -join ','
            if ($names -cne (@('*D0','*D1')[0..($plan.dimensionCount-1)] -join ',')) { throw 'Invalid dimension block names' }
        }
        $initial = $added.dimensions[0]
        $other = $aligned.dimensions[1]
        $changed = $edited.dimensions[0]
        if ($Tablet) {
            if (($other.first -join ',') -ne '350,200,0' -or ($other.second -join ',') -ne '800,500,0' -or
                ($changed.second -join ',') -ne '800,500,0' -or $initial.measurement -ne 350 -or $changed.measurement -ne 800 -or
                $initial.color -ne 7 -or $changed.color -ne 1 -or $other.color -ne 3 -or
                [Math]::Abs($other.measurement - [Math]::Sqrt(450*450+300*300)) -gt 1e-9 -or
                $initial.mtexts[0].value -cne '350.00' -or $changed.mtexts[0].value -cne '800.00' -or
                $other.mtexts[0].value -cne '540.83') { throw 'Tablet dimension mismatch' }
        } else {
        Assert-DimensionPicture $initial 1 40
        Assert-DimensionPicture $other 3 50
        Assert-DimensionPicture $changed 5 30
        }
        if ($initial.handle -eq $other.handle -or $initial.handle -ne $changed.handle -or
            $initial.blockHandle -eq $changed.blockHandle -or $initial.styleHandle -ne $changed.styleHandle -or
            ($initial | ConvertTo-Json -Depth 8 -Compress) -cne ($aligned.dimensions[0] | ConvertTo-Json -Depth 8 -Compress)) {
            throw 'Lost dimension identity or reused a retired display block'
        }
        $preserved = $other | Select-Object * -ExcludeProperty block | ConvertTo-Json -Depth 8 -Compress
        foreach ($remaining in $edited.dimensions[1],$removed.dimensions[0]) {
            if (($remaining | Select-Object * -ExcludeProperty block | ConvertTo-Json -Depth 8 -Compress) -cne $preserved) {
                throw 'Editing or deleting the linear dimension changed the aligned dimension'
            }
        }
    }
    function Assert-CatalogChanges {
        $base = Read-SyntheticDrawing DimBoth 14
        $added = Read-SyntheticDrawing CatLine 15
        $edited = Read-SyntheticDrawing CatEdited 15
        $deleted = Read-SyntheticDrawing CatRemoved 14
        $pen = Read-SyntheticDrawing CatPen 15
        $cut = Read-SyntheticDrawing CatCut 16
        $a = $added.lines[-1]
        $b = $edited.lines[-1]
        if ($a.handle -ne $b.handle -or $a.color -ne 7 -or $b.color -ne 1 -or
            ($a.end -join ',') -ne '350,200,0' -or ($b.end -join ',') -ne '800,0,0') {
            throw 'Unexpected LINE identity, color or endpoint'
        }
        foreach ($line in $a,$b) {
            if ($line.layer -cne 'OpenCadCloud' -or $line.weight -ne 25 -or
                ($line.start -join ',') -ne '0,500,0') { throw 'Unexpected LINE attributes' }
        }
        foreach ($plan in $added,$edited,$deleted,$pen,$cut) {
            if ($plan -in @($deleted,$pen,$cut) -and $a.handle -in $plan.lines.handle) {
                throw 'Deleted LINE reappeared'
            }
            foreach ($key in 'lines','circles','texts','dimensions') {
                $rest = $plan.$key | Where-Object handle -ne $a.handle
                if (($rest | ConvertTo-Json -Depth 12 -Compress) -cne
                    ($base.$key | ConvertTo-Json -Depth 12 -Compress)) { throw "Catalog edit changed $key" }
            }
        }
        $original = $pen.polylines[0]
        $left,$right = $cut.polylines | Sort-Object { $_.vertices[0].x }
        if ($pen.polylineCount -ne 1 -or $cut.polylineCount -ne 2 -or
            $original.handle -in $cut.polylines.handle -or
            $left.vertices[0].x -ne $original.vertices[0].x -or
            $right.vertices[-1].x -ne $original.vertices[-1].x -or
            $left.vertices[-1].x -ge $right.vertices[0].x) { throw 'Unexpected pen cut' }
        foreach ($stroke in $original,$left,$right) {
            if ($stroke.layer -cne 'OpenCadCloud-Drawing' -or $stroke.color -ne 1 -or
                $stroke.weight -ne 30 -or $stroke.vertices.Count -ne 2 -or
                $stroke.vertices[0].y -ne $original.vertices[0].y -or
                $stroke.vertices[1].y -ne $original.vertices[0].y) { throw 'Unexpected pen geometry' }
        }
    }
    function Assert-Schedule($plan, [string]$values) {
        if ($plan.schedules.Count -ne 1) { throw 'Expected one coordinate schedule' }
        $s = $plan.schedules[0]
        $cols = if ($s.name.StartsWith('OCC_XYZ_')) { 4 } else { 3 }
        $rows = $s.cells.Count / $cols
        if (!$s.name.StartsWith('OCC_XY') -or $s.layer -cne 'OpenCadCloud-Coordinate' -or
            $s.color -ne 7 -or $s.weight -ne 25 -or $s.position[2] -ne 0 -or
            $s.lines.Count -ne ($rows + $cols + 2) -or ($s.cells.value -join ',') -cne $values -or
            ($s.members -join ',') -ne (($s.lines.handle + $s.cells.handle) -join ',')) {
            throw 'Schedule identity, structure or coordinates changed'
        }
        $h = $s.cells[0].height
        $offsets = @(0,6,26,46,66)
        for ($k=0; $k -lt $s.cells.Count; $k++) {
            $cell = $s.cells[$k]
            $row = [int][Math]::Floor($k / $cols)
            $col = $k % $cols
            $index = $row - 1
            $ink = if ($col -ne 0 -or $row -eq 0) { 7 }
                elseif ($index -lt 240) { 10 + (($index*11 + 14) % 24)*10 + [Math]::Floor($index/24) }
                elseif ($index -lt 249) { $index - 239 }
                else { $row }
            if ($cell.attachment -ne 'TopLeft' -or $cell.layer -cne $s.layer -or $cell.color -ne $ink -or
                $cell.weight -ne 25 -or $cell.height -ne $h -or $h -le 0 -or
                $cell.width -ne (($offsets[$col+1]-$offsets[$col]-1)*$h) -or
                $cell.position[0] -ne (($offsets[$col]+0.6)*$h) -or $cell.position[1] -ne (-(2.5*$row+0.6)*$h)) {
                throw "Invalid coordinate cell $k"
            }
        }
        for ($i=0; $i -lt $s.lines.Count; $i++) {
            $line = $s.lines[$i]
            if ($line.color -ne 7 -or $line.layer -cne $s.layer -or $line.weight -ne 25) { throw 'Invalid grid style' }
            if ($i -le $cols) {
                $x = $offsets[$i]*$h
                Assert-DimensionPoint $line.start $x 0
                Assert-DimensionPoint $line.end $x (-2.5*$rows*$h)
            } else {
                $y = -($i-$cols-1)*2.5*$h
                Assert-DimensionPoint $line.start 0 $y
                Assert-DimensionPoint $line.end ($offsets[$cols]*$h) $y
            }
        }
    }
    function Assert-CloudCycle($base, $added, $edited, $removed) {
        if ($removed.clouds.Count -ne 0 -or $removed.inserts.Count -ne 0) { throw 'Orphaned cloud insert' }
        foreach ($plan in $added,$edited,$removed) {
            foreach ($key in 'lines','texts','circles') {
                if (($plan.$key | ConvertTo-Json -Depth 8 -Compress) -cne ($base.$key | ConvertTo-Json -Depth 8 -Compress)) {
                    throw "Markup changed existing $key"
                }
            }
        }
        foreach ($plan in $added,$edited) {
            $group = $plan.clouds[0]
            $label = $group.mt
            $path = $group.polyline
            $old = $added.clouds[0]
            $note = if ($plan -eq $added) { 'SALON 01\PÖlçü \{A\}' } else { 'Bölüm 2\PÖlçü \{B\}' }
            $ink = if ($plan -eq $added) { 1 } else { 3 }
            if ($group.name -cne $old.name -or $group.name -cnotmatch ('^CGMARKUP_' + $group.block + '_T[0-9]+$') -or
                $group.insert -ne $old.insert -or $group.count -ne 2 -or $path.handle -ne $old.polyline.handle -or
                ($group.members -join ',') -ne ($path.handle + ',' + $label.handle) -or
                [Convert]::ToUInt64($label.handle,16) -ne (1 + [Convert]::ToUInt64($path.handle,16)) -or
                $group.layer -cne 'OpenCadCloud-Markup' -or $path.layer -cne $group.layer -or $label.layer -cne $group.layer -or
                $label.weight -ne 100 -or $path.weight -ne 100 -or $group.weight -ne 100 -or
                $path.color -ne $ink -or $label.color -ne $ink -or !$path.closed -or $path.vertices.Count -ne 32 -or
                $label.attachment -ne 'MiddleCenter' -or $label.value -cne ('{\fArial|b0|i0;\W1;\Q0;\pxqc;' + $note + '}')) {
                throw 'Invalid cloud identity, style or text'
            }
            $a = $path.vertices[0]
            $b = $path.vertices[16]
            if ([Math]::Abs($label.width - 0.8*($b.x-$a.x)) -gt 1e-9 -or
                [Math]::Abs($label.position[0] - ($a.x+$b.x)/2) -gt 1e-9 -or
                [Math]::Abs($label.position[1] - ($a.y+$b.y)/2) -gt 1e-9) { throw 'Cloud label misplaced' }
            foreach ($p in $path.vertices) {
                if ([Math]::Abs($p.bulge - 0.414213562373095) -gt 1e-12) { throw 'Incorrect cloud arc' }
            }
        }
    }
    # Generate independent inputs in both directions.
    $null = New-Item -ItemType Directory -Force -Path output
    # Reuse the independently reopened AC1032 files for the original semantic checks.
    $env:VERSION_FIXTURES = Join-Path $PSScriptRoot "output/versions-$([guid]::NewGuid())"
    & $dotnet verification/bin/Release/net10.0/DwgCheck.dll --versions $env:VERSION_FIXTURES
    Assert-ExitCode 'Independent DWG versions'
    & $dotnet verification/bin/Release/net10.0/DwgCheck.dll --legacy-last-lines $env:VERSION_FIXTURES
    Assert-ExitCode 'Independent DWG 2010 and 2013 last-line fixtures'
    foreach ($mode in 'long-owner','shallow-paths','curve-array','curve-array-excess','block-mirrored','block-fitted','block-aligned','block-labels','block-curves','block-points','block-hatches','block-continuous','continuous-curves','block-path','solids','faces','splines','loop-splines','legacy-paths','polyface','linked-hatch','curved-hatch','door-tags','door-array','draft-path','plinegen','mixed-edit','mixed-palette','last-line','paper-frame','paper-layout','paper-title','paper-fields','dense','dense-layers','dense-mixed','dense-overflow','dense-curves','dense-budget','dense-excess','dense-poly','dense-poly-excess','large-edit','large-paths','large-records','survey-view','owner-boundary','grid') {
        & $dotnet verification/bin/Release/net10.0/DwgCheck.dll "--$mode" "$env:VERSION_FIXTURES/$mode.dwg"
        Assert-ExitCode "Independent $mode fixture"
    }
    function Copy-VersionFixture([string]$mode, [string]$destination) {
        [IO.File]::Copy((Join-Path $env:VERSION_FIXTURES "AC1032-$mode.dwg"), $destination, $false)
    }
    $env:STYLE_FIXTURE = Join-Path $PSScriptRoot "output/styles-$([guid]::NewGuid())"
    foreach ($mode in 'colors','rgb','weights','layers') {
        $path = "$env:STYLE_FIXTURE-$mode.dwg"
        Copy-VersionFixture $mode $path
        $example = Read-SyntheticDrawing ([IO.Path]::GetFileNameWithoutExtension($path)) 7
        if ($mode -eq 'layers') {
            $active = $example.layers | Where-Object name -CEQ 'Yeşil'
            if ($example.currentLayer -cne 'Yeşil' -or $example.currentLayerHandle -ne $active.handle -or
                !$active.locked -or ($example.layers | Where-Object name -CEQ 'Kırmızı').on -or
                !($example.layers | Where-Object name -CEQ 'MAVİ ÖLÇÜ').frozen) {
                throw 'Unexpected layer state or Unicode name'
            }
            continue
        }
        $red = $example.layers | Where-Object name -eq Red
        $override = $example.lines[4]
        if ($mode -eq 'rgb') {
            if (($red.rgb -join ',') -ne '213,69,39' -or ($override.rgb -join ',') -ne '21,193,224') {
                throw 'Invalid RGB overrides'
            }
        } elseif ($red.color -ne 1 -or $override.color -ne 2) { throw 'Invalid ACI overrides' }
        if ($mode -eq 'weights' -and ($red.weight -ne 50 -or $override.weight -ne 100)) {
            throw 'Invalid DWG line weights'
        }
    }
    $foreign = "acsharptest-$([guid]::NewGuid())"
    $env:SHARP_FIXTURE = Join-Path $PSScriptRoot "output/$foreign.dwg"
    Copy-VersionFixture fixture $env:SHARP_FIXTURE
    $blocks = "blocks-$([guid]::NewGuid())"
    foreach ($case in 'snaps', 'crossings', 'ellipses') {
        $snapFixture = Join-Path $PSScriptRoot "output/$blocks-$case.dwg"
        Copy-VersionFixture $case $snapFixture
        $count = if ($case -eq 'ellipses') { 5 } else { 8 }
        $null = Read-SyntheticDrawing "$blocks-$case" $count
        if ($case -eq 'ellipses') { $env:ELLIPSE_SOURCE = $snapFixture }
        else { Remove-Item -LiteralPath $snapFixture }
    }
    $env:BYBLOCK_FIXTURE = Join-Path $PSScriptRoot "output/$blocks-styled.dwg"
    Copy-VersionFixture byblock $env:BYBLOCK_FIXTURE
    $byBlock = Read-SyntheticDrawing "$blocks-styled" 3
    $inner = $byBlock.nestedInserts[0]
    if ($byBlock.inserts.Count -ne 2 -or $byBlock.inserts[0].members[0] -ne $inner.handle -or
        $byBlock.inserts[1].members[0] -ne $inner.handle -or $inner.color -ne 0 -or $inner.weight -ne -2 -or
        ($inner.lines.color -join ',') -ne '0,256,0,6' -or ($inner.lines.weight -join ',') -ne '-2,-1,-2,25' -or
        $byBlock.inserts[0].color -ne 2 -or $byBlock.inserts[0].weight -ne 100 -or
        $byBlock.inserts[1].color -ne 256 -or $byBlock.inserts[1].weight -ne -1) {
        throw 'Unexpected nested style fixture'
    }
    $env:BLOCK_FIXTURE = Join-Path $PSScriptRoot "output/$blocks.dwg"
    Copy-VersionFixture blocks $env:BLOCK_FIXTURE
    foreach ($mode in 'labels','rich') {
        $path = Join-Path $PSScriptRoot "output/$mode-$([guid]::NewGuid()).dwg"
        Copy-VersionFixture $mode $path
        $labels = Read-SyntheticDrawing ([IO.Path]::GetFileNameWithoutExtension($path)) 6
        $expected = if ($mode -eq 'rich') { '{\C1;Bölüm 1}' } else { 'Bölüm 1' }
        if ($labels.texts.Count -ne 3 -or $labels.mtextCount -ne 1 -or
            $labels.texts[0].value -cne 'ÖLÇÜ İÇİN ŞĞÜ 42' -or
            [Math]::Abs($labels.texts[1].rotation - [Math]::PI / 18) -gt 1e-10 -or
            $labels.texts[2].font -ne 'simplex.shx' -or $labels.mtexts[0].value -cne $expected) {
            throw "Invalid $mode fixture"
        }
        Set-Item ("Env:" + $mode.ToUpperInvariant() + "_FIXTURE") $path
    }
    foreach ($mode in 'nodes','aligned') {
        $name = "$mode-$([guid]::NewGuid())"
        $path = Join-Path $PSScriptRoot "output/$name.dwg"
        Copy-VersionFixture $mode $path
        if ($mode -eq 'nodes') {
            $nodes = Read-SyntheticDrawing $name 5
            if ($nodes.pointCount -ne 3 -or $nodes.pointMode -ne 34 -or $nodes.pointSize -ne 4) { throw 'Unexpected nodes' }
        } elseif ((Read-SyntheticDrawing $name 3).dimensions[0].measurement -ne 50) { throw 'Unexpected aligned dimension' }
        Set-Item ("Env:" + $mode.ToUpperInvariant() + "_FIXTURE") $path
    }
    $dimName = "dimension-$([guid]::NewGuid())"
    $env:SHARP_DIMENSION_FIXTURE = Join-Path $PSScriptRoot "output/$dimName.dwg"
    Copy-VersionFixture dimension $env:SHARP_DIMENSION_FIXTURE
    $dimension = (Read-SyntheticDrawing $dimName 3).dimensions[0]
    if ($dimension.measurement -ne 70 -or $dimension.lines.Count -ne 5 -or
        $dimension.texts.Count -ne 1 -or $dimension.block -ne '*D1') {
        throw 'Unexpected dimension display geometry'
    }
    foreach ($mode in 'poly','unsupported') {
        $polyName = "$mode-$([guid]::NewGuid())"
        $path = Join-Path $PSScriptRoot "output/$polyName.dwg"
        Copy-VersionFixture $mode $path
        $expected = if ($mode -eq 'poly') { 6 } else { 7 }
        $drawing = Read-SyntheticDrawing $polyName $expected
        $paths = $drawing.polylines
        if ($drawing.polylineCount -ne 4 -or !$paths[0].closed -or $paths[0].elevation -ne 3 -or
            $paths[1].vertices[0].bulge -ne 1 -or $paths[1].vertices[1].bulge -ne -1 -or
            $paths[2].vertices[1].endWidth -ne 4 -or $paths[3].constantWidth -ne 2 -or
            ($mode -eq 'unsupported' -and ($drawing.points[0].location -join ',') -ne '108,4,0')) {
            throw "Invalid $mode geometry"
        }
        Set-Item ("Env:" + $mode.ToUpperInvariant() + "_FIXTURE") $path
    }
    foreach ($mode in 'curves','dashed') {
        $curveName = "$mode-$([guid]::NewGuid())"
        $path = Join-Path $PSScriptRoot "output/$curveName.dwg"
        Copy-VersionFixture $mode $path
        $drawing = Read-SyntheticDrawing $curveName 6
        if ($drawing.arcCount -ne 1 -or $drawing.ellipseCount -ne 2 -or $drawing.lineCount -ne 3 -or
            $drawing.ellipses[1].ratio -ne 0.25 -or
            [Math]::Abs($drawing.arcs[0].startAngle - 1.5 * [Math]::PI) -gt 1e-10) {
            throw "Invalid $mode geometry"
        }
        foreach ($entity in $drawing.arcs[0], $drawing.ellipses[1], $drawing.lines[2]) {
            if ($mode -eq 'dashed') {
                if ($entity.lineType -ne 'DASHED' -or ($entity.dashes -join ',') -ne '4,-2') {
                    throw 'Invalid dash sequence'
                }
            } elseif ($entity.lineType -ne 'ByLayer') { throw 'Unexpected explicit linetype' }
        }
        Set-Item ("Env:" + $mode.ToUpperInvariant() + "_FIXTURE") $path
    }
    $hatchName = "hatches-$([guid]::NewGuid())"
    $env:HATCH_FIXTURE = Join-Path $PSScriptRoot "output/$hatchName.dwg"
    Copy-VersionFixture hatches $env:HATCH_FIXTURE
    $env:ORDERED_HATCH = Join-Path $PSScriptRoot "output/$hatchName-ordered.dwg"
    & $dotnet verification/bin/Release/net10.0/DwgCheck.dll --ordered-hatch $env:ORDERED_HATCH
    Assert-ExitCode 'Ordered hatch fixture'
    $panels = Read-SyntheticDrawing $hatchName 5
    $gradient = $panels.hatches[2].gradient
    if ($panels.hatchCount -ne 3 -or $panels.hatches[0].paths.Count -ne 3 -or
        $panels.hatches[1].paths.Count -ne 2 -or $panels.hatches[2].paths.Count -ne 2 -or
        [Math]::Abs($panels.hatches[1].patternLines[0].angle - [Math]::PI / 4) -gt 1e-10 -or
        !$gradient.enabled -or $gradient.name -ne 'LINEAR' -or
        ($gradient.colors[0].rgb -join ',') -ne '255,0,0' -or ($gradient.colors[1].rgb -join ',') -ne '0,0,255') {
        throw 'Unexpected hatch panels'
    }
    $assembly = Read-SyntheticDrawing $blocks 9
    if ($assembly.inserts.Count -ne 8 -or $assembly.inserts[6].columns -ne 2 -or
        $assembly.inserts[6].rows -ne 2 -or $assembly.inserts[7].scaleX -ne -2) {
        throw 'Unexpected block references'
    }
    $triangle = Read-SyntheticDrawing $foreign 4
    if ($triangle.lineCount -ne 3 -or $triangle.circleCount -ne 1) { throw 'Invalid independent fixture' }
    Push-Location cad-core
    try {
        $env:FILTER_FIXTURE = Join-Path $PSScriptRoot "output/clip-$([guid]::NewGuid())"
        foreach ($carrier in 'proxy','ray') {
            cargo run --locked --example proxy -- "$env:VERSION_FIXTURES/$carrier-valid.dwg" $carrier
            Assert-ExitCode "Generate $carrier preview"
        }
        cargo run --locked --example clip -- paths "$env:VERSION_FIXTURES/clip-paths.dwg"
        Assert-ExitCode 'Generate clipped paths for LINE cycle'
        $clipModes = 'depth','normal','inverse','styled'
        foreach ($mode in $clipModes) {
            cargo run --locked --example clip -- $mode "$env:FILTER_FIXTURE-$mode.dwg"
            Assert-ExitCode "Generate $mode clip"
            if ($mode -eq 'inverse') {
                [IO.File]::Copy("$env:FILTER_FIXTURE-$mode.dwg", "$env:VERSION_FIXTURES/clip-inverse.dwg", $false)
            }
        }
        $boxName = "box-$([guid]::NewGuid())"
        $env:BOX_FIXTURE = Join-Path $PSScriptRoot "output/$boxName"
        $cloudName = "cloud-$([guid]::NewGuid())"
        $env:CLOUD_FIXTURE = Join-Path $PSScriptRoot "output/$cloudName"
        $schedule = "schedule-$([guid]::NewGuid())"
        $env:SCHEDULE_FIXTURE = Join-Path $PSScriptRoot "output/$schedule"
        $dimensionPrefix = "dimension-$([guid]::NewGuid())"
        $env:DIMENSION_FIXTURE = Join-Path $PSScriptRoot "output/$dimensionPrefix"
        if ($ReopenSample) { $env:REOPEN_SAMPLES = Join-Path $PSScriptRoot 'output' }
        $env:FOREIGN_TABLE_PREFIX = Join-Path $PSScriptRoot "output/$blocks-schedule"
        $env:FOREIGN_DIM_PREFIX = Join-Path $PSScriptRoot "output/$blocks-dim"
        $env:FOREIGN_CLOUD_PREFIX = Join-Path $PSScriptRoot "output/$blocks-cloud"
        $env:FOREIGN_BOX_PREFIX = Join-Path $PSScriptRoot "output/$blocks-text"
        $env:PEN_CHECK_PREFIX = Join-Path $PSScriptRoot "output/$blocks-strokes"
        cargo test --locked -- --include-ignored
        Assert-ExitCode 'ACadRust'
        $candidate = Join-Path $PSScriptRoot "output/$blocks-preserved.dwg"
        $secondCandidate = Join-Path $PSScriptRoot "output/$blocks-repeated.dwg"
        $editCandidate = Join-Path $PSScriptRoot "output/$blocks-edited.dwg"
        $deleteCandidate = Join-Path $PSScriptRoot "output/$blocks-deleted.dwg"
        cargo run --locked --example preservation -- $env:ELLIPSE_SOURCE $candidate $secondCandidate $editCandidate $deleteCandidate
        Assert-ExitCode 'External LINE append, repeat, edit and delete'
        $lineCycles = foreach ($version in 'AC1024','AC1027') {
            $source = Join-Path $env:VERSION_FIXTURES "$version-ellipses.dwg"
            $stages = foreach ($stage in 'first','second','edit','delete') {
                Join-Path $env:VERSION_FIXTURES "$version-line-$stage.dwg"
            }
            cargo run --locked --example preservation -- $source @stages | Out-Host
            Assert-ExitCode "$version preservation cycle"
            [pscustomobject]@{ Source = $source; Stages = $stages }
        }
    } finally { Pop-Location }
    foreach ($mode in $clipModes) {
        $file = "$env:FILTER_FIXTURE-$mode.dwg"
        $fixture = Read-SyntheticDrawing ([IO.Path]::GetFileNameWithoutExtension($file)) 3
        if ($mode -eq 'styled' -and ($fixture.inserts[0].color -ne 2 -or $fixture.inserts[0].weight -ne 100)) {
            throw 'Unexpected clipping frame style'
        }
        $members = if ($mode -eq 'depth') { 3 } else { 1 }
        if ($fixture.inserts[0].members.Count -ne $members) { throw "Missing $mode block members" }
        Remove-Item -LiteralPath $file
    }
    foreach ($mode in 'colors','rgb','weights','layers') {
        Remove-Item -LiteralPath "$env:STYLE_FIXTURE-$mode.dwg"
    }
    Remove-Item -LiteralPath $env:NODES_FIXTURE, $env:ALIGNED_FIXTURE, $env:SHARP_DIMENSION_FIXTURE, $env:POLY_FIXTURE, $env:UNSUPPORTED_FIXTURE
    Remove-Item -LiteralPath $env:CURVES_FIXTURE, $env:DASHED_FIXTURE
    Remove-Item -LiteralPath $env:SHARP_FIXTURE, $env:BYBLOCK_FIXTURE, $env:BLOCK_FIXTURE, $env:LABELS_FIXTURE, $env:RICH_FIXTURE, $env:HATCH_FIXTURE, $env:ORDERED_HATCH
    $xy = Read-SyntheticDrawing "$schedule-xy" 13
    $xyz = Read-SyntheticDrawing "$schedule-xyz" 13
    $empty = Read-SyntheticDrawing "$schedule-removed" 12
    $xyzValues = 'No,X,Y,Z,1,100.1256,345.7891,0.0000,2,400.5000,213.8750,-,3,617.2500,406.5000,12.3750'
    Assert-Schedule $xy 'No,X,Y,1,12.3457,-6.0000'
    Assert-Schedule $xyz $xyzValues
    if ($xy.schedules[0].insert -ne $xyz.schedules[0].insert -or $empty.schedules.Count -ne 0 -or
        ($xyz.schedules[0].position -join ',') -ne '100,200,0') { throw 'Invalid schedule edit or deletion' }
    foreach ($stage in 'xy','xyz','removed') { Remove-Item -LiteralPath "output/$schedule-$stage.dwg" }
    $basePlan = Read-SyntheticDrawing "$boxName-base" 12
    Assert-DimensionCycle $basePlan $dimensionPrefix
    foreach ($stage in 'added','aligned','edited','removed') {
        Remove-Item -LiteralPath "output/$dimensionPrefix-$stage.dwg"
    }
    Assert-CloudCycle $basePlan (Read-SyntheticDrawing "$cloudName-added" 13) (Read-SyntheticDrawing "$cloudName-edited" 13) (Read-SyntheticDrawing "$cloudName-removed" 12)
    foreach ($stage in 'added','edited','removed') {
        Remove-Item -LiteralPath "output/$cloudName-$stage.dwg"
    }
    $boxHandle = $null
    foreach ($stage in 'added','edited','removed') {
        $expected = if ($stage -eq 'removed') { 12 } else { 14 }
        $plan = Read-SyntheticDrawing "$boxName-$stage" $expected
        foreach ($key in 'lines','texts','circles') {
            if (($plan.$key | ConvertTo-Json -Depth 8 -Compress) -cne ($basePlan.$key | ConvertTo-Json -Depth 8 -Compress)) {
                throw "Existing entities changed after box $stage"
            }
        }
        if ($stage -eq 'removed') {
            if ($plan.mtextCount -or $plan.polylineCount) { throw 'Incomplete text deletion' }
            continue
        }
        $label = $plan.mtexts[0]
        $frame = $plan.polylines[0]
        if ($stage -eq 'added') { $boxHandle = $label.handle }
        $ink = if ($stage -eq 'added') { 1 } else { 3 }
        $note = if ($stage -eq 'added') { 'SALON 01\PÖlçü \{A\}' } else { 'Bölüm 2' }
        if ($label.handle -ne $boxHandle -or [Convert]::ToUInt64($frame.handle,16) -ne (1 + [Convert]::ToUInt64($boxHandle,16)) -or
            $label.layer -cne 'OpenCadCloud-Text' -or $frame.layer -cne $label.layer -or !$frame.closed -or
            $label.color -ne $ink -or $frame.color -ne $ink -or $frame.weight -ne 25 -or $label.weight -ne 25 -or
            ($label.position -join ',') -ne '300,60,0' -or $label.width -ne 160 -or $label.attachment -ne 'MiddleCenter' -or
            ($frame.vertices.x -join ',') -ne '200,400,400,200' -or ($frame.vertices.y -join ',') -ne '10,10,110,110' -or
            $label.value -cne ('{\fArial|b0|i0;\W1;\Q0;\pxqc;' + $note + '}')) {
            throw "Unexpected text or frame after box $stage"
        }
    }
    foreach ($stage in 'base','added','edited','removed') {
        Remove-Item -LiteralPath "output/$boxName-$stage.dwg"
    }
    $sample = "roundtrip-$([guid]::NewGuid())"
    Push-Location cad-core
    try {
        cargo run --locked --example write -- "../output/$sample.dwg" --pens
        Assert-ExitCode 'Generate fresh pen drawing'
    } finally { Pop-Location }
    $generated = Read-SyntheticDrawing $sample 15
    $view = $generated.views[0]
    if ($view.x -ne 400 -or $view.y -ne 250 -or $view.height -lt 800 -or
        $generated.pens.Count -ne 2 -or $generated.pens[0].weight -ne 30 -or
        $generated.pens[1].weight -ne 0 -or !$generated.pens[0].marker -or !$generated.pens[1].marker -or
        ($generated.pens[1].vertices[1] -join ',') -ne '45,90,3,2') {
        throw "Invalid active viewport or pen geometry in $sample"
    }
    Remove-Item -LiteralPath "output/$sample.dwg"
    function Read-Inventory([string]$path) {
        $json = & $dotnet verification/bin/Release/net10.0/DwgCheck.dll --inventory $path
        Assert-ExitCode 'DWG inventory'
        $json | ConvertFrom-Json -Depth 40
    }
    function Assert-SameInventory($expected, $actual, [string]$path) {
        foreach ($key in $expected.psobject.Properties.Name) {
            if ((ConvertTo-Json -InputObject $expected.$key -Compress -Depth 40) -cne
                (ConvertTo-Json -InputObject $actual.$key -Compress -Depth 40)) {
                throw "Changed external DWG inventory field $key in $path"
            }
        }
    }
    function Assert-WideModel($source, $path, $count, $color, $coordinates, [switch]$Stroke, [switch]$ClosedPath) {
        $before = Read-Inventory $source
        $after = Read-Inventory $path
        $seed = [Convert]::ToInt32($before.header.handleSeed,16)
        $lineId = $seed.ToString('X')
        $layerId = ($seed + 1).ToString('X')
        $layer = $after.records | Where-Object handle -eq $layerId
        $line = $after.records | Where-Object handle -eq $lineId
        if ($before.blocks[0].members.Count -ne $count -or $layer.type -cne 'Layer' -or
            $layer.owner -ne '2' -or $layer.name -cne 'OpenCadCloud-Drawing' -or
            $after.header.handleSeed -cne ($seed + 2).ToString('X')) { throw "Unexpected model control in $path" }
        if ($null -ne $coordinates) {
            if ($line.owner -ne $before.blocks[0].handle -or $line.entity.layerHandle -ne $layerId -or
                $line.entity.color -ne $color) { throw "Unexpected member in $path" }
            if ($ClosedPath) {
                $geometry = $line.entity.geometry
                if ($line.type -cne 'LwPolyline' -or $line.entity.weight -ne 25 -or
                    $line.xdata.Count -ne 0 -or $geometry.flags -ne 1 -or $geometry.width -ne 0 -or
                    $geometry.elevation -ne 0 -or ($geometry.normal -join ',') -cne '0,0,1' -or
                    $geometry.vertices.Count * 2 -ne $coordinates.Count) { throw "Unexpected path in $path" }
                for ($i = 0; $i -lt $geometry.vertices.Count; $i++) {
                    $v = $geometry.vertices[$i]
                    if ($v.bulge -ne 0 -or $v.startWidth -ne 0 -or $v.endWidth -ne 0 -or
                        $v.point.Count -ne 2 -or $v.point[0] -ne $coordinates[2*$i] -or
                        $v.point[1] -ne $coordinates[2*$i+1]) { throw "Unexpected vertex $i in $path" }
                }
            } elseif ($Stroke) {
                $v = $line.entity.geometry.vertices
                $marker = $line.xdata[0]
                if ($line.type -cne 'LwPolyline' -or $line.entity.weight -ne 30 -or $v.Count -ne 2 -or
                    $line.xdata.Count -ne 1 -or $marker.app -cne 'ACAD' -or $marker.records.Count -ne 1 -or
                    $marker.records[0].code -ne 1004 -or $marker.records[0].value -cne '4F43435F50454E5F3031') {
                    throw "Unexpected marked pen in $path"
                }
                for ($i = 0; $i -lt 4; $i++) {
                    $point = $v[$i -shr 1].point
                    if ($point.Count -ne 2 -or [Math]::Abs($point[$i % 2] - $coordinates[$i]) -gt 1e-7) {
                        throw "Unexpected stroke coordinates in $path"
                    }
                }
            } else {
                if ($line.type -cne 'Line' -or $line.entity.weight -ne 25) { throw "Unexpected LINE in $path" }
                Assert-DimensionPoint $line.entity.geometry.start $coordinates[0] $coordinates[1]
                Assert-DimensionPoint $line.entity.geometry.end $coordinates[2] $coordinates[3]
            }
            $before.blocks[0].members += $lineId
            $after.entityCount -= 1
            $after.recordCount -= 1
        } elseif ($line) { throw "Deleted LINE still present in $path" }
        $before.header.handleSeed = $after.header.handleSeed
        $after.records = @($after.records | Where-Object handle -notin @($lineId,$layerId))
        $after.layers = @($after.layers | Where-Object handle -ne $layerId)
        $after.recordCount -= 1
        Assert-SameInventory $before $after $path
    }
    function Assert-WideModels($root) {
        foreach ($name in 'owner-boundary','grid') {
            $count = if ($name -eq 'grid') { 3600 } else { 255 }
            Assert-WideModel "$root/$name.dwg" "$root/$name-added.dwg" $count 1 @(1,3,7,9)
            Assert-WideModel "$root/$name.dwg" "$root/$name-edited.dwg" $count 3 @(1,3,8,12)
            Assert-WideModel "$root/$name.dwg" "$root/$name-removed.dwg" $count 0 $null
        }
    }
    Assert-WideModels $env:VERSION_FIXTURES
    function Assert-LayeredModels($root) {
        foreach ($name in 'AC1032-layers','AC1027-layers','AC1024-layers','AC1032-rgb','AC1032-colors','AC1032-weights') {
            Assert-WideModel "$root/$name.dwg" "$root/$name-line-added.dwg" 7 7 @(0,120,200,120)
            Assert-WideModel "$root/$name.dwg" "$root/$name-line-edited.dwg" 7 3 @(0,0,200,120)
            Assert-WideModel "$root/$name.dwg" "$root/$name-line-removed.dwg" 7 0 $null
        }
    }
    Assert-LayeredModels $env:VERSION_FIXTURES
    function Assert-SourcePaths($root, $tablet, [switch]$Plinegen) {
        $source = if ($Plinegen) { 'plinegen' } else { 'draft-path' }
        $prefix = if ($Plinegen) { 'plinegen' } else { 'path' }
        $flag = if ($Plinegen) { 128 } else { 0 }
        $expected = Read-Inventory "$root/$source.dwg"
        $closed = ($expected.records | Where-Object handle -eq '4A').entity
        $open = ($expected.records | Where-Object handle -eq '4B').entity
        if ($closed.geometry.flags -ne ($flag + 1) -or $open.geometry.flags -ne $flag -or
            $closed.weight -ne 100 -or $closed.color -ne 2 -or $open.color -ne 3) {
            throw "Invalid source path fixture"
        }
        if ($Plinegen -and ($expected.records | Where-Object handle -eq '4F').entity.geometry.flags -ne 128) {
            throw "Invalid block path flag"
        }
        $closed.color = 4
        if ($tablet) {
            $closed.geometry.vertices[2].point = @(80,50)
            Assert-SameInventory $expected (Read-Inventory $tablet) $tablet
        }
        $closed.geometry.vertices[2].point = @(50,55)
        $open.color = 4
        $open.geometry.vertices[1].point = @(85,45)
        Assert-SameInventory $expected (Read-Inventory "$root/$prefix-edited.dwg") "$root/$prefix-edited.dwg"
        $expected.blocks[0].members = @($expected.blocks[0].members | Where-Object { $_ -ne '4B' })
        $expected.records = @($expected.records | Where-Object handle -ne '4B')
        $expected.recordCount -= 1
        $expected.entityCount -= 1
        Assert-SameInventory $expected (Read-Inventory "$root/$prefix-deleted.dwg") "$root/$prefix-deleted.dwg"
    }
    Assert-SourcePaths $env:VERSION_FIXTURES $(if ($SourcePathSample) { 'output/SourcePath108.dwg' })
    Assert-SourcePaths $env:VERSION_FIXTURES $null -Plinegen
    function Assert-CompatibilityPath($root, $candidate) {
        $expected = Read-Inventory "$root/plinegen.dwg"
        $open = ($expected.records | Where-Object handle -eq '4B').entity
        $open.color = 4
        $open.geometry.vertices[1].point = @(85,45)
        # The legacy donor reserves one temporary handle for the replacement.
        $expected.header.handleSeed = ([Convert]::ToUInt64($expected.header.handleSeed,16) + 1).ToString('X')
        Assert-SameInventory $expected (Read-Inventory $candidate) $candidate
    }
    if ($CompatibilityPathSample) {
        Assert-CompatibilityPath $env:VERSION_FIXTURES $CompatibilityPathSample
    }
    if ($PathDeletionSample) {
        $expected = Read-Inventory "$env:VERSION_FIXTURES/draft-path.dwg"
        $openPath = ($expected.records | Where-Object handle -eq '4B').entity.geometry
        $openPath.vertices += [pscustomobject]@{point = @(10,0); bulge = 0; startWidth = 0; endWidth = 0}
        Assert-SameInventory $expected (Read-Inventory output/SourcePath109.dwg) 'SourcePath109'
        $expected.blocks[0].members = @('49','4A')
        $expected.records = @($expected.records | Where-Object handle -ne '4B')
        $expected.recordCount -= 1
        $expected.entityCount -= 1
        Assert-SameInventory $expected (Read-Inventory output/SourcePathDeleted109.dwg) 'SourcePathDeleted109'
    }
    function Assert-SourceLine($source, $edited, $deleted, $color, $end) {
        $expected = Read-Inventory $source
        $model = $expected.blocks[0]
        $target = $model.members[4]
        $line = $expected.records | Where-Object handle -eq $target
        if ($target -cne '4F' -or $line.type -cne 'Line' -or $line.entity.layer -cne 'Red' -or
            $line.entity.color -ne 2 -or $line.owner -ne $model.handle) { throw "Invalid source in $source" }
        Assert-DimensionPoint $line.entity.geometry.start 0 0
        Assert-DimensionPoint $line.entity.geometry.end 200 120
        $line.entity.color = $color
        $line.entity.geometry.end = $end
        Assert-SameInventory $expected (Read-Inventory $edited) $edited
        if ($deleted) {
            $model.members = @($model.members | Where-Object { $_ -ne $target })
            $expected.records = @($expected.records | Where-Object handle -ne $target)
            $expected.recordCount -= 1
            $expected.entityCount -= 1
            Assert-SameInventory $expected (Read-Inventory $deleted) $deleted
        }
    }
    foreach ($name in 'AC1032-colors','AC1032-weights','AC1027-colors','AC1024-weights') {
        $base = Join-Path $env:VERSION_FIXTURES $name
        Assert-SourceLine "$base.dwg" "$base-source-edited.dwg" "$base-source-deleted.dwg" 4 @(200,0,0)
    }
    if ($SourceLineSample) {
        Assert-SourceLine "$env:VERSION_FIXTURES/AC1032-weights.dwg" output/Weights107.dwg $null 4 @(200,120,0)
    }
    function Assert-GuideLineModels($root, $names, [int]$count = 6, $left = 10, $right = 110, $height = 60) {
        foreach ($name in $names) {
            Assert-WideModel "$root/$name.dwg" "$root/$name-line-added.dwg" $count 7 @($left,$height,$right,$height)
            Assert-WideModel "$root/$name.dwg" "$root/$name-line-edited.dwg" $count 3 @($left,0,$right,$height)
            Assert-WideModel "$root/$name.dwg" "$root/$name-line-removed.dwg" $count 0 $null
        }
    }
    Assert-GuideLineModels $env:VERSION_FIXTURES @(
        'AC1032-aligned','AC1027-aligned','AC1024-aligned',
        'AC1032-dimension','AC1027-dimension','AC1024-dimension'
    ) -count 3
    Assert-GuideLineModels $env:VERSION_FIXTURES @('AC1032-poly','AC1027-poly','AC1024-poly')
    Assert-GuideLineModels $env:VERSION_FIXTURES @('dense') 8100 0 269 268
    Assert-GuideLineModels $env:VERSION_FIXTURES @('long-owner') 8190 0 272 268
    Assert-WideModel "$env:VERSION_FIXTURES/survey-view.dwg" "$env:VERSION_FIXTURES/survey-view-pen.dwg" 1600 1 @(10,20,30,40) -Stroke
    Assert-WideModel "$env:VERSION_FIXTURES/survey-view.dwg" "$env:VERSION_FIXTURES/survey-view-pen-erased.dwg" 1600 0 $null
    Assert-GuideLineModels $env:VERSION_FIXTURES @('survey-view') 1600 0 160 160
    Assert-GuideLineModels $env:VERSION_FIXTURES @('large-paths') 4225 0 260 260
    Assert-WideModel "$env:VERSION_FIXTURES/large-paths.dwg" "$env:VERSION_FIXTURES/large-paths-pen.dwg" 4225 1 @(10,20,30,40) -Stroke
    Assert-WideModel "$env:VERSION_FIXTURES/large-edit.dwg" "$env:VERSION_FIXTURES/large-edit-pen.dwg" 576 1 @(10,20,30,40) -Stroke
    Assert-GuideLineModels $env:VERSION_FIXTURES @('large-edit') 576 0 96 96
    Assert-GuideLineModels $env:VERSION_FIXTURES @('continuous-curves') 9 10 30 7
    Assert-GuideLineModels $env:VERSION_FIXTURES @('block-aligned','block-fitted','block-mirrored') 10 10 30 20
    Assert-GuideLineModels $env:VERSION_FIXTURES @('block-labels','block-curves','block-points','block-hatches','block-continuous','block-path','sparse') 9 10 30 20
    Assert-GuideLineModels $env:VERSION_FIXTURES @('door-tags','door-array') 2 10 110 70
    Assert-GuideLineModels $env:VERSION_FIXTURES @('curved-hatch') 7 10 110 70
    function Assert-SheetEdits($root, $stem, $memberCount) {
        $before = Read-Inventory "$root/$stem.dwg"
        function Get-SheetInventory($doc) {
            $sheet = $doc.blocks | Where-Object name -eq '*Paper_Space'
            if ($sheet.members.Count -ne $memberCount) { throw 'Unexpected paper space member count' }
            $ids = @($sheet.handle, $sheet.begin, $sheet.end) + $sheet.members
            $title = $doc.blocks | Where-Object name -eq 'SheetTitle'
            if ($stem -in 'paper-title','paper-fields') {
                $expectedMembers = if ($stem -eq 'paper-fields') { 6 } else { 4 }
                if ($title.members.Count -ne $expectedMembers) { throw 'Unexpected title definition' }
                if ($stem -eq 'paper-fields') {
                    $placements = @($doc.records | Where-Object { $_.dxf -eq 'INSERT' -and $_.owner -eq $sheet.handle } |
                        Sort-Object { $_.entity.geometry.point[0] })
                    if ($placements.Count -ne 2) { throw 'Missing sheet placements' }
                    for ($i = 0; $i -lt 2; $i++) {
                        $placement = $placements[$i]
                        $children = @($doc.records | Where-Object owner -eq $placement.handle)
                        $fields = @($children | Where-Object dxf -eq 'ATTRIB')
                        $sheetNumber = $fields | Where-Object { $_.entity.geometry.tag -eq 'SHEET' }
                        $revision = $fields | Where-Object { $_.entity.geometry.tag -eq 'REV' }
                        if ($children.Count -ne 3 -or $fields.Count -ne 2 -or 'SEQEND' -notin $children.dxf -or
                            $sheetNumber.entity.geometry.text -ne @('A-01','A-02')[$i] -or
                            $revision.entity.geometry.text -ne @('R3','R7')[$i]) { throw 'Changed sheet fields' }
                        $ids += $children.handle
                    }
                }
                $ids += @($title.handle, $title.begin, $title.end) + $title.members
            }
            [pscustomobject]@{
                title = $title
                layouts = $doc.layouts
                sheet = $sheet
                records = @($doc.records | Where-Object { $_.handle -in $ids })
            }
        }
        $original = Get-SheetInventory $before
        $old = ($before.blocks | Where-Object name -eq '*Model_Space').members[0]
        foreach ($step in 'edited','empty','redrawn') {
            $path = "$root/$stem-$step.dwg"
            $doc = Read-Inventory $path
            Assert-SameInventory $original (Get-SheetInventory $doc) $path
            $model = $doc.blocks | Where-Object name -eq '*Model_Space'
            if ($step -eq 'empty') {
                if ($model.members.Count -ne 0) { throw 'Model was not cleared' }
                continue
            }
            $id = if ($step -eq 'edited') { $old } else { $before.header.handleSeed }
            $color = if ($step -eq 'edited') { 4 } else { 7 }
            $line = $doc.records | Where-Object handle -eq $id
            if ($model.members.Count -ne 1 -or $model.members[0] -ne $id -or
                $line.dxf -ne 'LINE' -or $line.owner -ne $model.handle -or $line.entity.color -ne $color -or
                ($line.entity.geometry.start -join ',') -ne '20,30,0' -or
                ($line.entity.geometry.end -join ',') -ne '150,80,0') { throw "Unexpected model in $path" }
        }
    }
    Assert-SheetEdits $env:VERSION_FIXTURES 'paper-frame' 3
    Assert-SheetEdits $env:VERSION_FIXTURES 'paper-layout' 6
    Assert-SheetEdits $env:VERSION_FIXTURES 'AC1024-paper-layout' 6
    Assert-SheetEdits $env:VERSION_FIXTURES 'AC1027-paper-layout' 6
    Assert-SheetEdits $env:VERSION_FIXTURES 'paper-title' 5
    Assert-SheetEdits $env:VERSION_FIXTURES 'paper-fields' 5
    function Assert-EmptyExternalModel($root, $stem) {
        $before = Read-Inventory "$root/$stem.dwg"
        $empty = Read-Inventory "$root/$stem-empty.dwg"
        $again = Read-Inventory "$root/$stem-redrawn.dwg"
        $model = $before.blocks | Where-Object name -eq '*Model_Space'
        $next = $again.blocks | Where-Object name -eq '*Model_Space'
        if ($model.members.Count -ne 1 -or $next.members.Count -ne 1 -or
            $next.members[0] -ne $before.header.handleSeed) { throw "Unexpected external model ownership" }
        $removed = $model.members[0]
        $model.members = @()
        $before.records = @($before.records | Where-Object handle -ne $removed)
        $before.recordCount -= 1
        $before.entityCount -= 1
        Assert-SameInventory $before $empty "$stem-empty.dwg"
        $line = $again.records | Where-Object handle -eq $next.members[0]
        if ($line.dxf -ne 'LINE' -or $line.owner -ne $next.handle -or $line.entity.color -ne 7 -or
            ($line.entity.geometry.start -join ',') -ne '10,20,0' -or
            ($line.entity.geometry.end -join ',') -ne '100,20,0') { throw 'Unexpected replacement LINE' }
        $ink = Read-Inventory "$root/$stem-ink.dwg"
        $erased = Read-Inventory "$root/$stem-erased.dwg"
        $owner = $ink.blocks | Where-Object name -eq '*Model_Space'
        if ($owner.members.Count -ne 1) { throw "Expected one stroke" }
        $stroke = $owner.members[0]
        $owner.members = @()
        $ink.records = @($ink.records | Where-Object handle -ne $stroke)
        $ink.recordCount -= 1
        $ink.entityCount -= 1
        Assert-SameInventory $ink $erased "$stem-erased.dwg"
    }
    foreach ($stem in 'last-line','AC1024-last-line','AC1027-last-line') {
        Assert-EmptyExternalModel $env:VERSION_FIXTURES $stem
    }
    Assert-GuideLineModels $env:VERSION_FIXTURES @('linked-hatch') 12 10 110 70
    Assert-GuideLineModels $env:VERSION_FIXTURES @('solids') -count 4
    Assert-WideModel "$env:VERSION_FIXTURES/solids.dwg" "$env:VERSION_FIXTURES/path-added.dwg" 4 7 @(15,10,30,50,60,10) -ClosedPath
    if ($PlainPathSample) {
        Assert-WideModel "$env:VERSION_FIXTURES/solids.dwg" output/PlainAdded114.dwg 4 7 @(15,10,30,50,60,10) -ClosedPath
    }
    if ($BlockPathSample) {
        Assert-WideModel "$env:VERSION_FIXTURES/block-path.dwg" output/MeshAdded120.dwg 9 7 @(15,20,21,18)
    }
    if ($SolidSample) {
        Assert-WideModel "$env:VERSION_FIXTURES/solids.dwg" output/SolidAdded112.dwg 4 7 @(45,10,60,10)
    }
    Assert-GuideLineModels $env:VERSION_FIXTURES @('AC1032-hatches','AC1027-hatches','AC1024-hatches') -count 5
    Assert-GuideLineModels $env:VERSION_FIXTURES @('AC1032-blocks','AC1027-blocks','AC1024-blocks') 9 10 30 20
    Assert-GuideLineModels $env:VERSION_FIXTURES @('AC1032-byblock') 3 0 200 80
    Assert-GuideLineModels $env:VERSION_FIXTURES @(
        'AC1032-rich','AC1027-rich','AC1024-rich','AC1032-labels','AC1032-western','AC1032-dense'
    )
    Assert-WideModel "$env:VERSION_FIXTURES/AC1032-poly.dwg" "$env:VERSION_FIXTURES/expanded.dwg" 6 7 @(0,0,200,120)
    if ($BlockStrokeSample) {
        Assert-WideModel output/AC1032-blocks-insert100.dwg output/BlockStroke100.dwg 9 1 @(10.70588264,13.20588243,30.57379994,16.70913230) -Stroke
    }
    if ($HatchModelSample) {
        Assert-WideModel output/AC1032-hatches-fill97.dwg output/HatchAdded97.dwg 5 1 @(10,0,110,60)
    }
    if ($PolylineModelSample) {
        Assert-WideModel output/AC1032-poly-paths94.dwg output/PathsAdded94.dwg 6 7 @(10,0,110,60)
    }
    if ($LayeredModelSample) {
        Assert-WideModel output/AC1032-layers-multi93.dwg output/LayersAdded93.dwg 7 7 @(0,120,200,120)
    }
    if ($WideModelSample) {
        Assert-WideModel output/grid-owner92.dwg output/grid-Added92.dwg 3600 7 @(0,177,179,31)
    }
    function Assert-OverlayInventory([string]$source, [string]$output, [switch]$Repeat) {
        $before = Read-Inventory $source
        $after = Read-Inventory $output
        $added = if ($Repeat) { 1 } else { 2 }
        $lineHandle = if ($Repeat) { '4F' } else { '4D' }
        $new = @($after.records | Where-Object { $_.handle -notin $before.records.handle })
        if ($before.header.handleSeed -cne $lineHandle -or $new.Count -ne $added -or
            $after.records.Count -ne $before.records.Count + $added -or $after.entityCount -ne $before.entityCount + 1) {
            throw 'Unexpected number of new DWG records'
        }
        $line = $new | Where-Object handle -eq $lineHandle
        $layer = $after.records | Where-Object handle -eq '4E'
        if (!$line -or !$layer -or $line.type -cne 'Line' -or $layer.type -cne 'Layer' -or
            $line.owner -ne '40' -or $layer.owner -ne '2' -or $line.entity.layerHandle -ne $layer.handle -or
            $layer.name -cne 'OpenCadCloud-Drawing' -or $line.entity.layer -cne $layer.name -or
            $line.entity.weight -ne 25 -or $line.entity.color -ne 7 -or $null -ne $line.entity.rgb) {
            throw 'Unexpected external LINE or layer'
        }
        $d = 630 / [Math]::Sqrt(1549)
        if ($Repeat) {
            Assert-DimensionPoint $line.entity.geometry.start (60 - $d) (50 - $d)
            Assert-DimensionPoint $line.entity.geometry.end (60 + $d) (50 + $d)
        } else {
            if ($layer.handle -notin $new.handle) { throw 'Missing new drawing layer' }
            Assert-DimensionPoint $line.entity.geometry.start (60 - $d) (50 + $d)
            Assert-DimensionPoint $line.entity.geometry.end (60 + $d) (50 - $d)
            $after.layers = @($after.layers | Where-Object handle -ne $layer.handle)
        }
        # On repeat only the new LINE, HANDSEED and model-space member list may change.
        $before.header.handleSeed = ([Convert]::ToInt32($before.header.handleSeed,16) + $added).ToString('X')
        $before.blocks[0].members += $line.handle
        $after.records = @($after.records | Where-Object handle -notin $new.handle)
        $after.recordCount -= $added
        $after.entityCount -= 1
        Assert-SameInventory $before $after $output
    }
    function Assert-ChangeInventory([string]$source, [string]$edited, [string]$deleted) {
        $expected = Read-Inventory $source
        $line = $expected.records | Where-Object handle -eq '4F'
        $model = $expected.blocks | Where-Object handle -eq '40'
        if (!$line -or !$model -or $expected.header.handleSeed -cne '50' -or
            $model.members[-1] -cne '4F' -or $line.type -cne 'Line' -or $line.owner -cne '40' -or
            $line.entity.layerHandle -cne '4E' -or $line.entity.layer -cne 'OpenCadCloud-Drawing' -or
            $line.entity.weight -ne 25 -or $line.entity.color -ne 7 -or $null -ne $line.entity.rgb) {
            throw "Missing expected second external LINE in $source"
        }
        $d = 630 / [Math]::Sqrt(1549)
        Assert-DimensionPoint $line.entity.geometry.start (60 - $d) (50 - $d)
        Assert-DimensionPoint $line.entity.geometry.end (60 + $d) (50 + $d)

        # Derive both expected inventories from the original. Neither operation consumes a handle.
        $line.entity.geometry.start = @(0, 0, 0)
        $line.entity.color = 1
        Assert-SameInventory $expected (Read-Inventory $edited) $edited

        $model.members = @($model.members | Where-Object { $_ -cne '4F' })
        $expected.records = @($expected.records | Where-Object handle -ne '4F')
        $expected.recordCount -= 1
        $expected.entityCount -= 1
        Assert-SameInventory $expected (Read-Inventory $deleted) $deleted
    }
    function Assert-ExternalBox($source,$added,$edited,$erased,[switch]$Tablet,[switch]$AddedOnly) {
        $baseline = Read-Inventory $source
        $style = $baseline.textStyles | Where-Object name -eq 'Standard'
        if (!$style -or !$baseline.header.handleSeed) { throw 'Unexpected external box fixture' }
        $seed = [Convert]::ToInt32($baseline.header.handleSeed, 16)
        $textId = $seed.ToString('X')
        $frameId = ($seed + 1).ToString('X')
        $layerId = ($seed + 2).ToString('X')
        $baseline.header.handleSeed = ($seed + 3).ToString('X')
        $files = if ($AddedOnly) { $added } else { $added,$edited,$erased }
        foreach ($file in $files) {
            $actual = Read-Inventory $file
            $layer = $actual.records | Where-Object handle -eq $layerId
            if (!$layer -or $layer.type -ne 'Layer' -or $layer.owner -ne '2' -or $layer.name -cne 'OpenCadCloud-Text') {
                throw 'Missing text layer'
            }
            $textLayer = $actual.layers | Where-Object handle -eq $layerId
            if (!$textLayer.on -or !$textLayer.plot -or $textLayer.flags -ne 0 -or $textLayer.weight -ne 100 -or
                $textLayer.color -ne 1 -or $null -ne $textLayer.rgb -or $textLayer.lineType -cne 'Continuous') {
                throw 'Invalid text layer style'
            }
            $actual.layers = @($actual.layers | Where-Object handle -ne $layerId)
            $actual.records = @($actual.records | Where-Object handle -ne $layerId)
            $actual.recordCount--
            if ($file -ne $erased) {
                $text = $actual.records | Where-Object handle -eq $textId
                $frame = $actual.records | Where-Object handle -eq $frameId
                $color = if ($file -eq $added) {1} else {3}
                $raw = if ($file -eq $added) {'SALON 01\PÖlçü \{A\}'} elseif ($Tablet) {'Bölüm 2\PÖlçü \{B\}'} else {'Bölüm 2'}
                $t = $text.entity.geometry
                $v = $frame.entity.geometry.vertices
                if ($text.type -ne 'MText' -or $frame.type -ne 'LwPolyline' -or $v.Count -ne 4 -or
                    $frame.entity.geometry.flags -ne 1 -or $t.style -ne $style.handle -or $t.attachment -ne 5 -or
                    $t.text -cne ('{\fArial|b0|i0;\W1;\Q0;\pxqc;' + $raw + '}') -or
                    $t.point[0] -ne ($v[0].point[0]+$v[2].point[0])/2 -or $t.point[1] -ne ($v[0].point[1]+$v[2].point[1])/2 -or
                    $t.width -ne 0.8*[Math]::Abs($v[0].point[0]-$v[2].point[0]) -or $t.height -le 0 -or
                    $actual.blocks[0].members[-2] -ne $textId -or $actual.blocks[0].members[-1] -ne $frameId) {
                    throw "Unexpected pair in $file"
                }
                if ($v[0].point[0] -ne $v[3].point[0] -or $v[1].point[0] -ne $v[2].point[0] -or
                    $v[0].point[1] -ne $v[1].point[1] -or $v[2].point[1] -ne $v[3].point[1] -or
                    $v[0].point[1] -eq $v[2].point[1] -or $v[0].point[0] -eq $v[2].point[0] -or
                    ($v | Where-Object { $_.bulge -ne 0 -or $_.startWidth -ne 0 -or $_.endWidth -ne 0 })) {
                    throw 'Invalid text frame corners'
                }
                # The tablet drag starts at the top left. Editing uses positive
                # dimensions from the bottom left, as in the reference editor.
                if ($file -eq $added) {
                    $expectedCorners = if ($Tablet) { $v[3,2,1,0] } else { $v }
                    if (!$Tablet -and (($v | ForEach-Object { $_.point -join ',' }) -join '|') -cne '10,10|90,10|90,40|10,40') {
                        throw 'Unexpected desktop fixture bounds'
                    }
                } else {
                    for ($i = 0; $i -lt 4; $i++) {
                        if ($v[$i].point[0] -ne $expectedCorners[$i].point[0] -or
                            $v[$i].point[1] -ne $expectedCorners[$i].point[1]) { throw 'Text frame moved' }
                    }
                }
                foreach ($record in $text,$frame) {
                    if ($record.owner -ne $baseline.blocks[0].handle -or $record.entity.layerHandle -ne $layerId -or
                        $record.entity.weight -ne 25 -or $record.entity.color -ne $color) { throw 'Invalid box style' }
                }
                $actual.blocks[0].members = @($actual.blocks[0].members | Where-Object {$_ -notin $textId,$frameId})
                $actual.records = @($actual.records | Where-Object handle -notin $textId,$frameId)
                $actual.entityCount -= 2
                $actual.recordCount -= 2
            }
            Assert-SameInventory $baseline $actual $file
        }
    }
    if ($BlockBoxSample) {
        Assert-ExternalBox output/BlockStroke100-note101.dwg output/BlockBox101.dwg -Tablet -AddedOnly
    }
    if ($LabelBoxSample) {
        Assert-ExternalBox output/AC1032-rich-text96.dwg output/TextBox96.dwg -Tablet -AddedOnly
    }
    function Assert-LegacyBoxes([string]$root, [switch]$Tablet) {
        foreach ($version in 'AC1024','AC1027') {
            if ($Tablet) {
                $source = "$root/$version-boxedit.dwg"
                $files = foreach ($stage in 'Added','Edited','Removed') { "$root/$version-Box$stage.dwg" }
            } else {
                $source = "$root/$version-ellipses.dwg"
                $files = foreach ($stage in 'drawn','changed','erased') { "$root/$version-box-$stage.dwg" }
            }
            if ((Read-Inventory $source).header.version -cne $version) { throw 'Unexpected box source version' }
            Assert-ExternalBox $source @files -Tablet:$Tablet
        }
    }
    Assert-LegacyBoxes $env:VERSION_FIXTURES
    foreach ($name in 'AC1032-blocks','AC1027-blocks','AC1024-blocks','AC1032-byblock') {
        $files = foreach ($stage in 'drawn','changed','erased') { "$env:VERSION_FIXTURES/$name-box-$stage.dwg" }
        Assert-ExternalBox "$env:VERSION_FIXTURES/$name.dwg" @files
    }
    if ($LegacyBoxSample) { Assert-LegacyBoxes output -Tablet }
    $textBase = $env:FOREIGN_BOX_PREFIX
    Assert-ExternalBox $env:ELLIPSE_SOURCE "$textBase-drawn.dwg" "$textBase-changed.dwg" "$textBase-erased.dwg"
    Remove-Item -LiteralPath "$textBase-drawn.dwg", "$textBase-changed.dwg", "$textBase-erased.dwg"
    function Assert-ExternalSchedule($source,$path,$seed,$insert,$owner,$values,$position) {
        $baseline = Read-Inventory $source
        if ($baseline.header.handleSeed -ne '4D') { throw 'Unexpected schedule source' }
        $baseline.header.handleSeed = $seed
        $actual = Read-Inventory $path
        $json = & $dotnet verification/bin/Release/net10.0/DwgCheck.dll $path
        Assert-ExitCode 'External coordinate schedule'
        $plan = $json | ConvertFrom-Json -Depth 40
        $byId = @{}
        foreach ($record in $actual.records) { $byId.Add($record.handle,$record) }
        if ($byId['4D'].owner -ne '2' -or $byId['4D'].type -ne 'Layer' -or
            $byId['4D'].name -cne 'OpenCadCloud-Coordinate') { throw 'Invalid coordinate layer' }
        $skip = @('4D')
        if ($insert) {
            Assert-Schedule $plan $values
            $table = $plan.schedules[0]
            $block = $actual.blocks | Where-Object handle -eq $owner
            $ref = $byId[$insert]
            $g = $ref.entity.geometry
            $origin = $position.Split(',')
            Assert-DimensionPoint $g.point ([double]$origin[0]) ([double]$origin[1])
            $start = [Convert]::ToInt32($owner,16)
            $members = @(1..($table.count+2) | ForEach-Object { ($start+$_).ToString('X') })
            if ($table.insert -ne $insert -or $table.block -ne $owner -or $ref.type -ne 'Insert' -or
                $byId[$owner].owner -ne '1' -or $ref.owner -ne '40' -or $ref.entity.layerHandle -ne '4D' -or
                $block.name -cne $table.name -or $block.flags -ne 0 -or $block.begin -ne $members[0] -or
                $block.end -ne $members[-1] -or ($block.members -join ',') -ne ($table.members -join ',') -or
                ($table.members -join ',') -ne ($members[1..$table.count] -join ',') -or
                $g.block -ne $owner -or $g.rotation -ne 0 -or ($g.scale -join ',') -ne '1,1,1' -or
                ($g.normal -join ',') -ne '0,0,1' -or $g.rows -ne 1 -or $g.columns -ne 1 -or
                $g.attributes.Count -or
                $actual.blocks[0].members[-1] -ne $insert) { throw "Invalid schedule ownership in $path" }
            foreach ($id in $members) {
                $record = $byId[$id]
                if ($record.owner -ne $owner -or $record.entity.layerHandle -ne '4D' -or
                    ($record.type -eq 'MText' -and $record.entity.geometry.style -ne '2D')) {
                    throw "Unexpected schedule member $id"
                }
            }
            $skip += @($insert,$owner) + $members
            $actual.entityCount -= 1 + $members.Count
            $actual.blocks[0].members = @($actual.blocks[0].members | Where-Object {$_ -ne $insert})
            $actual.blocks = @($actual.blocks | Where-Object handle -ne $owner)
        } elseif ($plan.schedules.Count -or $plan.inserts.Count) { throw 'Table removal incomplete' }
        $actual.layers = @($actual.layers | Where-Object handle -ne '4D')
        $actual.records = @($actual.records | Where-Object handle -notin $skip)
        $actual.recordCount -= $skip.Count
        Assert-SameInventory $baseline $actual $path
    }
    $tableBase = $env:FOREIGN_TABLE_PREFIX
    function Assert-ScheduleCycle($source, $tableBase) {
        $oneRow = 'No,X,Y,1,12.3457,-6.0000'
        $fullRows = 'No,X,Y,Z,' + ((1..255 | ForEach-Object { "$_,$_.0000,-$_.0000,-" }) -join ',')
        Assert-ExternalSchedule $source "$tableBase-xy.dwg" 5F 5E 4E $oneRow '10,70,0'
        Assert-ExternalSchedule $source "$tableBase-xyz.dwg" 7C 5E 5F 'No,X,Y,Z,1,100.1256,345.7891,0.0000,2,400.5000,213.8750,-,3,617.2500,406.5000,-12.3750' '100,200,0'
        Assert-ExternalSchedule $source "$tableBase-removed.dwg" 7C
        Assert-ExternalSchedule $source "$tableBase-large.dwg" '558' '557' 4E $fullRows '0,85,0'
        Assert-ExternalSchedule $source "$tableBase-small.dwg" '568' '557' '558' $oneRow '10,70,0'
        Assert-ExternalSchedule $source "$tableBase-clean.dwg" '568'
    }
    Assert-ScheduleCycle $env:ELLIPSE_SOURCE $tableBase
    foreach ($part in 'xy','xyz','removed','large','small','clean') {
        Remove-Item -LiteralPath "$tableBase-$part.dwg"
    }
    if ($TableSample) {
        $reordered = 'No,X,Y,Z,' + ((1..255 | ForEach-Object {
            $value = if ($_ -le 3) { @(2,3,1)[$_-1] } else { $_ }
            "$_,$value.0000,-$value.0000,-"
        }) -join ',')
        Assert-ExternalSchedule $env:ELLIPSE_SOURCE output/TableMax-edited.dwg 'A61' '557' '558' $reordered '0,85,0'
        if ((Get-FileHash output/ForeignTable-removed.dwg).Hash -ne (Get-FileHash output/TableFit-removed.dwg).Hash) {
            throw 'Viewport change altered the saved drawing'
        }
        Assert-ExternalSchedule $env:ELLIPSE_SOURCE output/TableMax-removed.dwg 'A61'
        $old = Read-Inventory output/TableMax-removed.dwg
        $wide = Read-Inventory output/WideLine-added.dwg
        $line = $wide.records | Where-Object handle -eq 'A61'
        $layer = $wide.records | Where-Object handle -eq 'A62'
        if ($old.header.handleSeed -ne 'A61' -or $wide.header.handleSeed -ne 'A63' -or
            $line.type -ne 'Line' -or $line.owner -ne '40' -or $line.entity.layerHandle -ne 'A62' -or
            $layer.type -ne 'Layer' -or $layer.owner -ne '2' -or $layer.name -cne 'OpenCadCloud-Drawing' -or
            $wide.blocks[0].members[-1] -ne 'A61') { throw 'Invalid line after schedule deletion' }
        Assert-DimensionPoint $line.entity.geometry.start 0 0
        Assert-DimensionPoint $line.entity.geometry.end 60 50
        $old.header.handleSeed = 'A63'
        $wide.blocks[0].members = @($wide.blocks[0].members | Where-Object {$_ -ne 'A61'})
        $wide.recordCount -= 2
        $wide.entityCount -= 1
        $wide.layers = @($wide.layers | Where-Object handle -ne 'A62')
        $wide.records = @($wide.records | Where-Object handle -notin @('A61','A62'))
        Assert-SameInventory $old $wide 'WideLine-added'
        Assert-ExternalSchedule $env:ELLIPSE_SOURCE output/ForeignTable-added.dwg '67' '66' '4E' 'No,X,Y,1,0.0000,0.0000,2,100.0000,0.0000,3,200.0000,0.0000' '-31.0160350259577,134.240888174461,0'
        Assert-ExternalSchedule $env:ELLIPSE_SOURCE output/ForeignTable-edited.dwg '83' '66' '67' 'No,X,Y,1,0.0000,0.0000,2,60.0000,50.0000,3,100.0000,0.0000,4,200.0000,0.0000' '-18.375581798343,168.272709382221,0'
        Assert-ExternalSchedule $env:ELLIPSE_SOURCE output/ForeignTable-removed.dwg '83'
    }
    function Assert-ExternalDimensions($source, $prefix, [switch]$Tablet, [switch]$Moved) {
        $baseline = Read-Inventory $source
        if ($baseline.header.handleSeed -ne '4D') { throw 'Unexpected external dimension source' }
        $stages = @(
            @{name='added'; seed='56'; ids=@('4E'); pictures=@('4F')},
            @{name='aligned'; seed='5E'; ids=@('4E','56'); pictures=@('4F','57')},
            @{name='edited'; seed='65'; ids=@('4E','56'); pictures=@('5E','57')},
            @{name='removed'; seed='65'; ids=@('56'); pictures=@('57')},
            @{name='clean'; seed='65'; ids=@(); pictures=@()}
        )
        if ($Moved) {
            $stages = @(@{name='DimMoved'; seed='5D'; ids=@('4E'); pictures=@('56')})
        }
        foreach ($stage in $stages) {
            $path = "$prefix-$($stage.name).dwg"
            $actual = Read-Inventory $path
            $json = & $dotnet verification/bin/Release/net10.0/DwgCheck.dll $path
            Assert-ExitCode 'External dimension geometry'
            $plan = $json | ConvertFrom-Json -Depth 40
            $baseline.header.handleSeed = $stage.seed
            $byId = @{}
            foreach ($r in $actual.records) { $byId.Add($r.handle,$r) }
            if ($byId['4D'].owner -ne '2' -or $byId['4D'].type -ne 'Layer' -or
                $byId['4D'].name -cne 'OpenCadCloud-Dimension' -or $plan.inserts.Count -ne 0 -or
                $plan.dimensions.Count -ne $stage.ids.Count -or
                ($actual.blocks[0].members -join ',') -cne (($baseline.blocks[0].members + $stage.ids) -join ',')) {
                throw "Unexpected dimension layer or model in $path"
            }
            $skip = @('4D')
            for ($i = 0; $i -lt $stage.ids.Count; $i++) {
                $dim = $plan.dimensions[$i]
                $id = $stage.ids[$i]
                $picture = $stage.pictures[$i]
                $block = $actual.blocks | Where-Object handle -eq $picture
                $members = @(1..6 | ForEach-Object { ([Convert]::ToInt32($picture,16)+$_).ToString('X') })
                if ($dim.handle -ne $id -or $dim.blockHandle -ne $picture -or $dim.styleHandle -ne '3D' -or
                    $byId[$id].owner -ne '40' -or $byId[$id].entity.layerHandle -ne '4D' -or
                    $byId[$id].xdata[0].handle -ne '39' -or $byId[$picture].owner -ne '1' -or
                    $block.flags -ne 1 -or $block.begin -ne $members[0] -or $block.end -ne $members[5] -or
                    ($block.members -join ',') -ne ($members[1..4] -join ',') -or
                    $byId[$members[4]].entity.geometry.style -ne '2D') { throw "Incorrect picture in $path" }
                foreach ($handle in $members) {
                    if ($byId[$handle].owner -ne $picture -or $byId[$handle].entity.layerHandle -ne '4D') {
                        throw "Invalid dimension member in $path"
                    }
                }
                if ($Tablet) {
                    $label = $dim.mtexts[0]
                    $x = $dim.second[0]
                    $y = $dim.second[1]
                    $expected = [Math]::Sqrt($x*$x+$y*$y)
                    $height = $label.height
                    if (($dim.first -join ',') -ne '0,0,0' -or $dim.second[2] -ne 0 -or
                        [Math]::Abs($dim.measurement - $expected) -gt 1e-9 -or $dim.lines.Count -ne 3 -or
                        $dim.acad[7].value -ne $height/2 -or $dim.acad[9].value -ne $height -or
                        $dim.acad[11].value -ne 1 -or $height -le 0) { throw "Wrong measurement in $path" }
                    if ($id -eq '56') {
                        # Nearest point on the vertical ellipse, with quadrant snap disabled.
                        $ellipse = [Math]::Pow(($x-60)/18,2)+[Math]::Pow(($y-50)/35,2)
                        if ($dim.type -ne 'DimensionAligned' -or $dim.color -ne 3 -or $label.value -cne '104.06' -or
                            [Math]::Abs($ellipse-1) -gt 1e-9 -or [Math]::Abs($x-60) -gt 0.04 -or $y -lt 84.99) {
                            throw "Bad ellipse pick in $path"
                        }
                        $dim.block = '*D'
                        $geometry = $dim | ConvertTo-Json -Depth 12 -Compress
                        if ($stage.name -eq 'aligned') { $savedAligned = $geometry }
                        elseif ($geometry -cne $savedAligned) { throw "Other dimension changed in $path" }
                    } else {
                        $length = if ($picture -eq '4F') {200} else {100}
                        $ink = if ($picture -eq '4F') {7} else {1}
                        if ($dim.type -ne 'DimensionLinear' -or $dim.color -ne $ink -or $x -ne $length -or
                            $y -ne 0 -or $label.value -cne "$length.00") { throw "Incorrect endpoint in $path" }
                    }
                }
                else {
                    if ($Moved) { Assert-DimensionPicture $dim 1 60 }
                    elseif ($id -eq '56') { Assert-DimensionPicture $dim 3 50 }
                    elseif ($picture -eq '4F') { Assert-DimensionPicture $dim 1 40 }
                    else { Assert-DimensionPicture $dim 5 30 }
                }
                $skip += @($id,$picture) + $members
            }
            $actual.blocks[0].members = $baseline.blocks[0].members
            $actual.blocks = @($actual.blocks | Where-Object handle -notin $stage.pictures)
            $actual.records = @($actual.records | Where-Object handle -notin $skip)
            $actual.layers = @($actual.layers | Where-Object handle -ne '4D')
            $actual.recordCount -= $skip.Count
            $actual.entityCount -= 7*$stage.ids.Count
            Assert-SameInventory $baseline $actual $path
        }
    }
    function Assert-LegacyPictures($root) {
        foreach ($version in 'AC1024','AC1027') {
            $source = "$root/$version-ellipses.dwg"
            if ((Read-Inventory $source).header.version -cne $version) { throw 'Unexpected picture source version' }
            Assert-ExternalDimensions $source "$root/$version-dim"
            Assert-ScheduleCycle $source "$root/$version-schedule"
        }
    }
    Assert-LegacyPictures $env:VERSION_FIXTURES
    function Assert-MixedBlocks($root) {
        foreach ($name in 'AC1032-blocks','AC1027-blocks','AC1024-blocks','AC1032-byblock',
            'AC1032-aligned','AC1024-dimension') {
            $before = Read-Inventory "$root/$name.dwg"
            $seed = [Convert]::ToInt32($before.header.handleSeed, 16)
            $before.header.handleSeed = ($seed + 34).ToString('X')
            foreach ($stage in 'combined','removed') {
                $path = "$root/$name-$stage.dwg"
                $actual = Read-Inventory $path
                $extra = @($actual.layers | Where-Object handle -notin $before.layers.handle)
                if ($extra.Count -ne 3 -or ($extra.name -join ',') -cne 'OpenCadCloud-Markup,OpenCadCloud-Dimension,OpenCadCloud-Coordinate') {
                    throw "Invalid combined layers in $path"
                }
                if ($stage -eq 'combined') {
                    $owners = $actual.blocks[0].members
                    $notes = foreach ($id in $owners[-3..-1]) { $actual.records | Where-Object handle -eq $id }
                    if (($notes.type -join ',') -cne 'Insert,DimensionAligned,Insert' -or
                        ($notes.entity.layer -join ',') -cne ($extra.name -join ',') -or
                        $actual.blocks.Count -ne $before.blocks.Count + 3) { throw "Invalid annotations in $path" }
                    $actual.blocks[0].members = $owners[0..($owners.Count - 4)]
                    $actual.blocks = @($actual.blocks | Where-Object handle -in $before.blocks.handle)
                    $actual.recordCount -= 31
                    $actual.entityCount -= 28
                }
                $actual.recordCount -= 3
                $actual.layers = @($actual.layers | Where-Object handle -in $before.layers.handle)
                $actual.records = @($actual.records | Where-Object handle -in $before.records.handle)
                Assert-SameInventory $before $actual $path
            }
        }
    }
    Assert-MixedBlocks $env:VERSION_FIXTURES
    function Assert-MixedCloudEdit {
        $before = Read-Inventory output/AC1032-blocks-combined-mixed103.dwg
        $after = Read-Inventory output/MixedCloud103.dwg
        $pair = @($before.records | Where-Object handle -in '5F','60')
        if (($pair.type -join ',') -cne 'LwPolyline,MText') { throw 'Expected the fixture cloud and text' }
        foreach ($item in $pair) {
            if ($item.entity.color -ne 1 -or $item.entity.layer -cne 'OpenCadCloud-Markup') {
                throw 'Unexpected original markup color or layer'
            }
            $item.entity.color = 2
        }
        Assert-SameInventory $before $after 'MixedCloud103'
    }
    if ($MixedCloudSample) { Assert-MixedCloudEdit }
    function Assert-MixedPictureEdit($source, $name, $old, $new, [switch]$Table) {
        $before = Read-Inventory "output/$source.dwg"
        $after = Read-Inventory "output/$name.dwg"
        $created = $after.blocks[-1]
        $next = ([Convert]::ToInt32($new,16) + 3 + $created.members.Count).ToString('X')
        if ($before.header.handleSeed -ne $new -or $after.header.handleSeed -ne $next -or
            $created.handle -ne $new -or $old -in $after.blocks.handle) { throw "Unexpected allocation in $name" }
        $before.header.handleSeed = $next
        $cells = 'No,X,Y,1,12.3457,-6.0000'
        if ($Table) {
            $cells += ',2,30.0000,20.0000'
            ($before.records | Where-Object handle -eq '7D').entity.geometry.block = $new
            # The anonymous dimension moves ahead of the replacement schedule.
            ($before.blocks | Where-Object handle -eq '7E').name = '*D3'
            ($before.records | Where-Object handle -eq '7E').name = '*D3'
        } else {
            ($before.records | Where-Object handle -eq '64').entity.color = 4
        }
        foreach ($inv in $before,$after) {
            $id = if ($inv -eq $before) { $old } else { $new }
            $picture = $inv.blocks | Where-Object handle -eq $id
            $ids = @($picture.handle,$picture.begin,$picture.end) + @($picture.members)
            $inv.records = @($inv.records | Where-Object handle -notin $ids)
            $inv.blocks = @($inv.blocks | Where-Object handle -ne $id)
            $inv.recordCount -= $ids.Count
            $inv.entityCount -= ($ids.Count - 1)
        }
        Assert-SameInventory $before $after $name
        $doc = Read-SyntheticDrawing $name 12
        $dim = $doc.dimensions[0]
        $schedule = $doc.schedules[0]
        if ($doc.dimensions.Count -ne 1 -or $dim.handle -ne '64' -or $dim.color -ne 4 -or
            $dim.blockHandle -ne '7E' -or [Math]::Abs($dim.measurement - 50) -gt 1e-9 -or
            $dim.mtexts.Count -ne 1 -or $dim.mtexts[0].value -cne '50.00' -or
            $doc.schedules.Count -ne 1 -or $schedule.insert -ne '7D' -or
            ($schedule.cells.value -join ',') -cne $cells) { throw "Unexpected annotations in $name" }
        Assert-DimensionPoint $dim.first 0 0
        Assert-DimensionPoint $dim.second 30 40
        Assert-DimensionPoint $dim.definition 50 20
        Assert-DimensionPoint $schedule.position 10 70
    }
    if ($MixedEditSample) {
        Assert-MixedPictureEdit MixedCloud103 MixedDimension104 '65' '7E'
        Assert-MixedPictureEdit MixedDimension104 MixedTableFinal104 '6D' '85' -Table
        Assert-MixedPictureEdit MixedCloud103 MixedDimension105 '65' '7E'
        $sourceDim = (Read-SyntheticDrawing MixedCloud103 12).dimensions[0]
        $savedDim = (Read-SyntheticDrawing MixedDimension105 12).dimensions[0]
        $fields = 'first','second','definition','textMiddle','measurement'
        Assert-SameInventory ($sourceDim | Select-Object $fields) ($savedDim | Select-Object $fields) 'MixedDimension105'
    }
    function Assert-TabletPictures {
        Assert-ExternalDimensions "$env:VERSION_FIXTURES/AC1024-ellipses.dwg" 'output/AC1024' -Moved
        Assert-ExternalSchedule "$env:VERSION_FIXTURES/AC1027-ellipses.dwg" output/AC1027-TableExtended.dwg '73' '5E' '5F' 'No,X,Y,1,12.3457,-6.0000,2,60.0000,50.0000' '10,70,0'
    }
    if ($LegacyPictureSample) { Assert-TabletPictures }
    $dimBase = $env:FOREIGN_DIM_PREFIX
    Assert-ExternalDimensions $env:ELLIPSE_SOURCE $dimBase
    foreach ($part in 'added','aligned','edited','removed','clean') {
        Remove-Item -LiteralPath "$dimBase-$part.dwg"
    }
    function Assert-UprightDimension {
        $old = Read-Inventory output/SelectDim-edited.dwg
        $next = Read-Inventory output/UprightDim-edited.dwg
        $prior = ($old.records | Where-Object handle -eq '6A').entity.geometry
        $label = ($next.records | Where-Object handle -eq '6A').entity.geometry
        $json = & $dotnet verification/bin/Release/net10.0/DwgCheck.dll output/UprightDim-edited.dwg
        Assert-ExitCode 'Upright dimension'
        $dim = ($json | ConvertFrom-Json -Depth 40).dimensions[0]
        $angle = [Math]::Atan2(-$dim.second[1],200-$dim.second[0])
        if ($dim.handle -ne '56' -or $dim.blockHandle -ne '65' -or ($dim.first -join ',') -ne '200,0,0' -or
            $label.text -cne '163.76' -or [Math]::Abs($dim.measurement - 163.7605518059214) -gt 1e-9 -or
            [Math]::Abs($label.rotation - $angle) -gt 1e-9 -or
            [Math]::Abs($prior.rotation - $label.rotation - [Math]::PI) -gt 1e-9) {
            throw 'Unexpected right-to-left dimension direction'
        }
        $prior.rotation = $label.rotation
        Assert-SameInventory $old $next 'right-to-left label rotation'
    }
    if ($DimensionSample) {
        Assert-UprightDimension
        Assert-ExternalDimensions $env:ELLIPSE_SOURCE output/ForeignDim -Tablet
    }
    function Assert-ExternalCloud($source,$added,$edited,$erased) {
        $plans = foreach ($path in $source,$added,$edited,$erased) {
            $json = & $dotnet verification/bin/Release/net10.0/DwgCheck.dll $path
            Assert-ExitCode 'External cloud geometry'
            $json | ConvertFrom-Json -Depth 40
        }
        Assert-CloudCycle $plans[0] $plans[1] $plans[2] $plans[3]
        $baseline = Read-Inventory $source
        if ($baseline.header.handleSeed -cne '4D') { throw 'Unexpected cloud source' }
        $baseline.header.handleSeed = '54'
        foreach ($path in $added,$edited,$erased) {
            $actual = Read-Inventory $path
            $byId = @{}
            foreach ($record in $actual.records) { $byId.Add($record.handle,$record) }
            if ($byId['4D'].owner -ne '2' -or $byId['4D'].type -ne 'Layer' -or
                $byId['4D'].name -cne 'OpenCadCloud-Markup') { throw 'Unexpected cloud layer' }
            $actual.layers = @($actual.layers | Where-Object handle -ne '4D')
            $skip = @('4D')
            if ($path -ne $erased) {
                $block = $actual.blocks | Where-Object handle -eq '4E'
                if ($block.begin -ne '4F' -or $block.end -ne '52' -or ($block.members -join ',') -ne '50,51' -or
                    $byId['4E'].owner -ne '1' -or $byId['53'].owner -ne '40' -or
                    $byId['53'].entity.geometry.block -ne '4E' -or $byId['51'].entity.geometry.style -ne '2D' -or
                    $actual.blocks[0].members[-1] -ne '53') { throw 'Invalid cloud ownership' }
                foreach ($id in '4F','50','51','52') {
                    if ($byId[$id].owner -ne '4E') { throw 'Invalid cloud member' }
                }
                foreach ($id in '50','51','53') {
                    if ($byId[$id].entity.layerHandle -ne '4D') { throw 'Invalid cloud layer handle' }
                }
                $skip += '4E','4F','50','51','52','53'
                $actual.blocks = @($actual.blocks | Where-Object handle -ne '4E')
                $actual.blocks[0].members = @($actual.blocks[0].members | Where-Object {$_ -ne '53'})
                $actual.entityCount -= 5
            }
            $actual.records = @($actual.records | Where-Object handle -notin $skip)
            $actual.recordCount -= $skip.Count
            Assert-SameInventory $baseline $actual $path
        }
    }
    function Assert-LegacyClouds([string]$root, [switch]$Tablet) {
        foreach ($version in 'AC1024','AC1027') {
            if ($Tablet) {
                $source = "$root/$version-cloudedit.dwg"
                $files = foreach ($stage in 'Added','Edited','Removed') { "$root/$version-Cloud$stage.dwg" }
            } else {
                $source = "$root/$version-ellipses.dwg"
                $files = foreach ($stage in 'drawn','changed','erased') { "$root/$version-cloud-$stage.dwg" }
            }
            if ((Read-Inventory $source).header.version -cne $version) { throw 'Unexpected cloud source version' }
            Assert-ExternalCloud $source @files
        }
    }
    Assert-LegacyClouds $env:VERSION_FIXTURES
    if ($LegacyCloudSample) { Assert-LegacyClouds output -Tablet }
    $cloudBase = $env:FOREIGN_CLOUD_PREFIX
    Assert-ExternalCloud $env:ELLIPSE_SOURCE "$cloudBase-drawn.dwg" "$cloudBase-changed.dwg" "$cloudBase-erased.dwg"
    Remove-Item -LiteralPath "$cloudBase-drawn.dwg", "$cloudBase-changed.dwg", "$cloudBase-erased.dwg"
    if ($CloudSample) {
        Assert-ExternalCloud output/ellipsewrite-lab-2130.dwg output/ForeignCloudAdded.dwg output/ForeignCloudEdited.dwg output/ForeignCloudRemoved.dwg
        Assert-ExternalCloud output/ellipsewrite-lab-2130.dwg output/DraftCloudAdded.dwg output/DraftCloudEdited.dwg output/DraftCloudRemoved.dwg
    }
    function Assert-PenInventory($source, $output, $added, $removed, [string]$newLayer, [string]$seed) {
        $before = Read-Inventory $source
        $after = Read-Inventory $output
        if ($after.header.handleSeed -cne $seed) { throw "Unexpected pen seed in $output" }
        $before.header.handleSeed = $seed
        if ($newLayer) {
            $layer = $after.records | Where-Object handle -eq $newLayer
            if ($layer.owner -ne '2' -or $layer.type -ne 'Layer' -or $layer.name -cne 'OpenCadCloud-Drawing') {
                throw 'Unexpected pen layer'
            }
            $style = $after.layers | Where-Object handle -eq $newLayer
            if (!$style.on -or !$style.plot -or $style.flags -ne 0 -or $style.weight -ne 100 -or
                $style.color -ne 1 -or $null -ne $style.rgb -or $style.lineType -cne 'Continuous') {
                throw 'Unexpected pen layer style'
            }
            $after.layers = @($after.layers | Where-Object handle -ne $newLayer)
            $after.records = @($after.records | Where-Object handle -ne $newLayer)
            $after.recordCount--
        }
        $pens = @()
        foreach ($id in $added) {
            $p = $after.records | Where-Object handle -eq $id
            if (!$p -or $p.owner -ne '40' -or $p.type -ne 'LwPolyline' -or $p.entity.layer -cne 'OpenCadCloud-Drawing' -or
                $p.entity.invisible -or $null -ne $p.entity.rgb -or $p.entity.geometry.width -ne 0 -or
                ($p.entity.geometry.normal -join ',') -ne '0,0,1' -or $p.entity.geometry.flags -ne 0 -or $p.entity.geometry.elevation -ne 0 -or
                $p.xdata.Count -ne 1 -or $p.xdata[0].app -cne 'ACAD' -or $p.xdata[0].records.Count -ne 1 -or
                $p.xdata[0].records[0].code -ne 1004 -or $p.xdata[0].records[0].value -cne '4F43435F50454E5F3031') {
                throw "Invalid pen $id in $output"
            }
            $pens += $p
        }
        foreach ($id in $removed) {
            if ($id -notin $before.records.handle -or $id -in $after.records.handle) { throw 'Unexpected erasure' }
        }
        $before.blocks[0].members = @($before.blocks[0].members | Where-Object { $_ -notin $removed }) + $added
        $before.records = @($before.records | Where-Object handle -notin $removed)
        $before.recordCount -= $removed.Count
        $before.entityCount -= $removed.Count
        $after.records = @($after.records | Where-Object handle -notin $added)
        $after.recordCount -= $added.Count
        $after.entityCount -= $added.Count
        Assert-SameInventory $before $after $output
        return $pens
    }
    function Assert-PenPath($stroke, $color, $weight, $points) {
        $v = $stroke.entity.geometry.vertices
        $actual = ($v | ForEach-Object { @($_.point[0],$_.point[1],$_.startWidth,$_.endWidth,$_.bulge) -join ',' }) -join '|'
        if ($stroke.entity.layerHandle -ne '4F' -or $stroke.entity.weight -ne $weight -or
            $stroke.entity.color -ne $color -or $actual -ne $points) { throw "Unexpected stroke $actual" }
    }
    function Assert-PenCycle($source, $prefix) {
        $drawn = "$prefix-drawn.dwg"
        $cut = "$prefix-cut.dwg"
        $deleted = "$prefix-deleted.dwg"
        $strokes = Assert-PenInventory $source $drawn @('4D','4E') @() '4F' '50'
        $parts = Assert-PenInventory $drawn $cut @('50','51') @('4D') '' '52'
        Assert-PenInventory $drawn $deleted @() @('4D') '' '50'
        Assert-PenPath $strokes[0] 1 30 '10,20,0,0,0|30,40,0,0,0|50,60,0,0,0'
        Assert-PenPath $strokes[1] 3 0 '10,30,1.5,3,0|30,50,3,2,0|50,70,2,2,0'
        Assert-PenPath $parts[0] 1 30 '10,20,0,0,0|20,30,0,0,0'
        Assert-PenPath $parts[1] 1 30 '40,50,0,0,0|50,60,0,0,0'
        Remove-Item -LiteralPath $drawn, $cut, $deleted
    }
    Assert-PenCycle $env:ELLIPSE_SOURCE $env:PEN_CHECK_PREFIX
    foreach ($version in 'AC1024','AC1027') {
        Assert-PenCycle "$env:VERSION_FIXTURES/$version-ellipses.dwg" "$env:VERSION_FIXTURES/$version-pen"
    }
    if ($BoxSample) {
        Assert-ExternalBox output/ellipsewrite-lab-2130.dwg output/ForeignBoxAdded.dwg output/ForeignBoxEdited.dwg output/ForeignBoxRemoved.dwg -Tablet
    }
    function Assert-TabletPen($source, $prefix, [switch]$Freehand, [switch]$BothTips) {
        $ink = Assert-PenInventory $source "${prefix}Draw.dwg" @('4D','4E') @() '4F' '50'
        $halves = Assert-PenInventory "${prefix}Draw.dwg" "${prefix}Cut.dwg" @('50','51') @('4D') '' '52'
        Assert-PenInventory "${prefix}Cut.dwg" "${prefix}Erase.dwg" @() @('4E') '' '52'
        foreach ($stroke in ($ink + $halves)) {
            # The two freehand captures reverse briefly just before lift.
            $vertices = if (($Freehand -and $stroke.handle -in '4D','51') -or ($BothTips -and $stroke.handle -eq '4E')) { 3 } else { 2 }
            if ($stroke.entity.color -ne 1 -or $stroke.entity.weight -ne 30 -or $stroke.entity.geometry.vertices.Count -ne $vertices) {
                throw 'Unexpected tablet pen shape'
            }
        }
        $left = $halves[0].entity.geometry.vertices
        $right = $halves[1].entity.geometry.vertices
        $original = $ink[0].entity.geometry.vertices
        if ($BothTips) {
            $second = $ink[1].entity.geometry.vertices
            $turn = $second[1].point[0] - $second[2].point[0]
            if ($turn -le 0 -or $turn -gt 0.6 -or $second[1].point[1] -ne $second[2].point[1]) {
                throw 'Unexpected secondary freehand endpoint'
            }
        }
        if ($Freehand) {
            $extra = $original[1].point[0] - $original[2].point[0]
            if ($extra -le 0 -or $extra -gt 0.6 -or
                ($right[2] | ConvertTo-Json -Compress) -cne ($original[2] | ConvertTo-Json -Compress)) {
                throw 'Freehand endpoint changed'
            }
        }
        if ($left[0].point[0] -ne $original[0].point[0] -or $right[1].point[0] -ne $original[1].point[0] -or
            [Math]::Abs(($right[0].point[0] - $left[1].point[0]) - 8.02139014934) -gt 1e-6) {
            throw 'Unexpected tablet pen cut'
        }
        foreach ($v in ($left + $right)) {
            if ($v.point[1] -ne $original[0].point[1]) { throw 'Pen shifted on split' }
        }
    }
    if ($PenSample) { Assert-TabletPen output/ellipsewrite-lab-2130.dwg output/PenForeign }
    if ($LegacyPenSample) {
        foreach ($version in 'AC1024','AC1027') {
            $source = "output/$version-penedit.dwg"
            if ((Read-Inventory $source).header.version -cne $version) { throw "Wrong $version pen sample" }
            Assert-TabletPen $source "output/$version-Ink" -Freehand
            $straight = "output/$version-straight.dwg"
            if ((Get-FileHash $source).Hash -ne (Get-FileHash $straight).Hash) { throw 'Different pen inputs' }
            if ($version -eq 'AC1027') {
                Assert-TabletPen $straight "output/$version-Straight" -Freehand -BothTips
                $straight = "output/$version-linear.dwg"
                if ((Get-FileHash $source).Hash -ne (Get-FileHash $straight).Hash) { throw 'Different pen inputs' }
                Assert-TabletPen $straight "output/$version-Linear"
            } else {
                Assert-TabletPen $straight "output/$version-Straight"
            }
        }
    }
    function Assert-LineCycle([string]$source, [string[]]$stages) {
        Assert-OverlayInventory $source $stages[0]
        Assert-OverlayInventory $stages[0] $stages[1] -Repeat
        Assert-ChangeInventory $stages[1] $stages[2] $stages[3]
    }
    foreach ($cycle in $lineCycles) {
        Assert-LineCycle $cycle.Source $cycle.Stages
    }
    function Assert-TabletLines([string]$version, [string]$release) {
        $stages = foreach ($stage in 'first','second','edit','delete') {
            "output/$release-$stage.dwg"
        }
        $inputPath = "output/$version-lineedit.dwg"
        if ((Read-Inventory $inputPath).header.version -cne $version) {
            throw "Unexpected tablet source version for $release"
        }
        Assert-LineCycle $inputPath $stages
    }
    if ($R2013Sample) { Assert-TabletLines AC1027 R2013 }
    if ($R2010Sample) { Assert-TabletLines AC1024 R2010 }
    Assert-OverlayInventory $env:ELLIPSE_SOURCE $candidate
    Assert-OverlayInventory $candidate $secondCandidate -Repeat
    Assert-ChangeInventory $secondCandidate $editCandidate $deleteCandidate
    Remove-Item -LiteralPath $env:ELLIPSE_SOURCE, $candidate, $secondCandidate, $editCandidate, $deleteCandidate
    if ($RepeatSample) {
        Assert-OverlayInventory 'output/ellipsewrite-after-2130.dwg' 'output/ellipsewrite-next-2130.dwg' -Repeat
    }
    if ($ReopenSample) {
        Assert-OverlayInventory 'output/ellipsewrite-lab-2130.dwg' 'output/fresh-after.dwg'
        Assert-OverlayInventory 'output/fresh-after.dwg' 'output/fresh-next.dwg' -Repeat
        Assert-ChangeInventory 'output/ellipsewrite-next-2130.dwg' 'output/reopen-Edit.dwg' 'output/reopen-Delete.dwg'
    }
    if ($ChangeSample) {
        Assert-ChangeInventory 'output/ellipsewrite-next-2130.dwg' 'output/ellipsewrite-edit-2130.dwg' 'output/ellipsewrite-delete-2130.dwg'
    }
    function Assert-ExternalEllipseEdit {
        $before = Read-SyntheticDrawing 'ellipsewrite-lab-2117' 5
        $after = Read-SyntheticDrawing 'ellipsewrite-after-2117' 6
        if ($before.ellipses.Count -ne 3 -or $before.circles.Count -ne 1 -or
            $before.circles[0].center[2] -ne 5 -or $before.lines.Count -ne 1 -or $after.lines.Count -ne 2) {
            throw 'Unexpected external ellipse fixture'
        }
        foreach ($group in 'layers','lines','ellipses','circles') {
            foreach ($item in $before.$group) {
                $same = @($after.$group | Where-Object { $_.handle -eq $item.handle })
                if ($same.Count -ne 1 -or
                    ($same[0] | ConvertTo-Json -Depth 10 -Compress) -cne ($item | ConvertTo-Json -Depth 10 -Compress)) {
                    throw "Changed $group record $($item.handle)"
                }
            }
        }
        $line = $after.lines | Where-Object { $_.handle -ne $before.lines[0].handle }
        if ($line.layer -ne 'OpenCadCloud-Drawing' -or $line.weight -ne 25 -or $line.color -ne 7) {
            throw 'Unexpected external LINE style'
        }
        $delta = 35 * 18 / [Math]::Sqrt(35 * 35 + 18 * 18)
        Assert-DimensionPoint $line.start (60 - $delta) (50 + $delta)
        Assert-DimensionPoint $line.end (60 + $delta) (50 - $delta)
    }
    if ($DeviceSamples) {
        Assert-ExternalEllipseEdit
        Assert-OverlayInventory 'output/ellipsewrite-lab-2130.dwg' 'output/ellipsewrite-after-2130.dwg'
        Assert-DimensionCycle $basePlan '' -Tablet
        Assert-CatalogChanges
        $tableBase = Read-SyntheticDrawing 'CloudRestored' 13
        $tableAdded = Read-SyntheticDrawing 'TableAdded' 14
        $tableEdited = Read-SyntheticDrawing 'TableCorrected' 14
        $tableRemoved = Read-SyntheticDrawing 'TableRemoved' 13
        Assert-Schedule $tableAdded $xyzValues
        Assert-Schedule $tableEdited ($xyzValues + ',4,0.0000,500.0000,0.0000')
        $first = $tableAdded.schedules[0]
        $last = $tableEdited.schedules[0]
        if ($first.insert -ne $last.insert -or $first.block -eq $last.block -or
            $first.position[0] -eq $last.position[0] -or $first.position[1] -eq $last.position[1] -or
            $tableRemoved.schedules.Count -ne 0) { throw 'Invalid tablet schedule lifecycle' }
        foreach ($tableStage in $tableAdded,$tableEdited,$tableRemoved) {
            foreach ($key in 'clouds','lines','texts','circles') {
                if (($tableBase.$key | ConvertTo-Json -Depth 10 -Compress) -cne
                    ($tableStage.$key | ConvertTo-Json -Depth 10 -Compress)) {
                    throw "Coordinate table operation changed $key"
                }
            }
        }
        $prior = Read-SyntheticDrawing 'CloudEdited' 13
        $restored = Read-SyntheticDrawing 'CloudRestored' 13
        Assert-CloudCycle (Read-SyntheticDrawing 'BoxRemoved' 12) (Read-SyntheticDrawing 'CloudAdded' 13) $prior (Read-SyntheticDrawing 'CloudRemoved' 12)
        $original = $prior.clouds[0]
        $copy = $restored.clouds[0]
        # History converts model coordinates to the editor frame and back.
        # Compare positive fixture coordinates within two representable doubles.
        function Assert-HistoryNumber([double]$a, [double]$b) {
            if (![double]::IsFinite($a) -or ![double]::IsFinite($b) -or $a -lt 0 -or $b -lt 0 -or
                [Math]::Abs([BitConverter]::DoubleToInt64Bits($a) - [BitConverter]::DoubleToInt64Bits($b)) -gt 2) {
                throw "Markup history drifted from $a to $b"
            }
        }
        Assert-HistoryNumber $copy.mt.height $original.mt.height
        Assert-HistoryNumber $copy.mt.width $original.mt.width
        foreach ($i in 0..2) { Assert-HistoryNumber $copy.mt.position[$i] $original.mt.position[$i] }
        foreach ($i in 0..31) {
            $v = $copy.polyline.vertices[$i]
            $source = $original.polyline.vertices[$i]
            Assert-HistoryNumber $v.x $source.x
            Assert-HistoryNumber $v.y $source.y
            if ($v.bulge -ne $source.bulge) { throw 'Restoring a markup changed arc curvature' }
        }
        if ($copy.name -ceq $original.name -or $copy.insert -eq $original.insert -or
            $copy.mt.value -cne $original.mt.value -or $copy.mt.color -ne $original.mt.color -or
            $copy.polyline.color -ne $original.polyline.color -or $copy.polyline.vertices.Count -ne 32 -or
            !$copy.polyline.closed -or $copy.count -ne 2 -or $copy.mt.attachment -ne 'MiddleCenter') {
            throw 'Restoring a local markup revision changed its content or reused an identity'
        }
        $basePlan = Read-SyntheticDrawing 'BoxBase' 12
        $added = Read-SyntheticDrawing 'BoxTablet' 14
        $edited = Read-SyntheticDrawing 'BoxEdited' 14
        $removed = Read-SyntheticDrawing 'BoxRemoved' 12
        foreach ($plan in $added,$edited,$removed) {
            foreach ($key in 'lines','texts','circles') {
                if (($plan.$key | ConvertTo-Json -Depth 8 -Compress) -cne ($basePlan.$key | ConvertTo-Json -Depth 8 -Compress)) {
                    throw "Tablet text operation changed $key"
                }
            }
        }
        if ($removed.mtextCount -or $removed.polylineCount) { throw 'Tablet text deletion left an orphan' }
        foreach ($plan in $added,$edited) {
            $label = $plan.mtexts[0]
            $frame = $plan.polylines[0]
            $ink = if ($plan -eq $added) { 1 } else { 3 }
            $note = if ($plan -eq $added) { 'SALON 01\PÖlçü \{A\}' } else { 'Bölüm 2\PÖlçü \{B\}' }
            $p = $frame.vertices
            if ($label.handle -ne $added.mtexts[0].handle -or [Convert]::ToUInt64($frame.handle,16) -ne (1 + [Convert]::ToUInt64($label.handle,16)) -or
                $label.layer -cne 'OpenCadCloud-Text' -or $frame.layer -cne $label.layer -or !$frame.closed -or $p.Count -ne 4 -or
                $label.color -ne $ink -or $frame.color -ne $ink -or $frame.weight -ne 25 -or $label.weight -ne 25 -or
                $label.position[0] -ne (($p[0].x+$p[2].x)/2) -or $label.position[1] -ne (($p[0].y+$p[2].y)/2) -or
                $label.width -ne (0.8*[Math]::Abs($p[0].x-$p[2].x)) -or $label.attachment -ne 'MiddleCenter' -or
                $label.value -cne ('{\fArial|b0|i0;\W1;\Q0;\pxqc;' + $note + '}')) {
                throw "Invalid tablet box $ink"
            }
        }
        $blank = Read-SyntheticDrawing 'Yeni' 1
        $before = Read-SyntheticDrawing 'Atolye-01' 13
        $after = Read-SyntheticDrawing 'Hassas' 14
        $pen = Read-SyntheticDrawing 'Pen-15' 15
        $line = $after.lines[-1]
        if ($blank.lineCount -ne 1 -or $after.lineCount -ne 10 -or $pen.types.LwPolyline -ne 1 -or
            $line.layer -cne 'OpenCadCloud' -or $line.color -ne 30 -or $line.weight -ne 25 -or
            ($line.start -join ',') -ne '100,320,0' -or ($line.end -join ',') -ne '350,200,0') {
            throw 'Draft verification failed'
        }
        foreach ($key in 'lines','circles','texts') {
            foreach ($entity in $before.$key) {
                if (($entity | ConvertTo-Json -Compress) -cne
                    ($after.$key | Where-Object handle -eq $entity.handle | ConvertTo-Json -Compress)) {
                    throw "Original $key changed"
                }
            }
            if (($after.$key | ConvertTo-Json -Compress) -cne ($pen.$key | ConvertTo-Json -Compress)) {
                throw "Pen altered $key"
            }
        }
        $drawn = Read-SyntheticDrawing 'Kalem-ACadRust' 15
        $cut = Read-SyntheticDrawing 'Silgi-ACadRust' 16
        $outline = Read-SyntheticDrawing 'Outline' 5
        if ($outline.lineCount -ne 4 -or $outline.circleCount -ne 1 -or
            $drawn.pens.Count -ne 2 -or $cut.pens.Count -ne 3 -or
            $drawn.pens[0].handle -in $cut.pens.handle -or
            ($drawn.pens[1] | ConvertTo-Json -Depth 6 -Compress) -cne
            ($cut.pens[0] | ConvertTo-Json -Depth 6 -Compress)) { throw 'Pen identity or import changed' }
        foreach ($stroke in ($drawn.pens + $cut.pens)) {
            if (!$stroke.marker -or $stroke.weight -ne 30 -or $stroke.layer -cne 'OpenCadCloud-Drawing') {
                throw 'Pen style or ownership marker changed'
            }
        }
        foreach ($key in 'lines','circles','texts') {
            foreach ($drawing in @($drawn, $cut)) {
                if (($before.$key | ConvertTo-Json -Compress) -cne ($drawing.$key | ConvertTo-Json -Compress)) {
                    throw "Stroke editing altered $key"
                }
            }
        }
        'ACadSharp confirmed fresh geometry, twenty-seven device fixtures, an external ellipse edit and preserved entities.'
    }
} finally { Pop-Location }
