param([string]$Dotnet = '', [string[]]$Abis = @('arm64-v8a','x86_64'), [switch]$QualifyAc21, [string]$JniRoot = '')
$ErrorActionPreference='Stop'
$project=Split-Path $PSScriptRoot -Parent
if($QualifyAc21 -and !$JniRoot){throw 'AC21 qualification requires an explicit debug JNI output directory'}
if(!$JniRoot){$JniRoot=Join-Path $project 'app/build/generated/markupJni'}
$qualification=if($QualifyAc21){'true'}else{'false'}
if (!$Dotnet) {
 $Dotnet=Join-Path $project 'tools/dotnet/dotnet.exe'
 if (!(Test-Path $Dotnet)) { $Dotnet=(Get-Command dotnet).Source }
}
$ndk=Join-Path $project 'tools/sdk/ndk/27.2.12479018'
$cmake=Join-Path $project 'tools/sdk/cmake/3.22.1/bin/cmake.exe'
$ninja=Join-Path $project 'tools/sdk/cmake/3.22.1/bin/ninja.exe'
$originalPath=$env:PATH
try {
 $env:PATH=(Join-Path $ndk 'toolchains/llvm/prebuilt/windows-x86_64/bin')+';'+$env:PATH
 foreach($abi in $Abis) {
  $rid=if($abi -eq 'arm64-v8a'){'linux-bionic-arm64'}elseif($abi -eq 'x86_64'){'linux-bionic-x64'}else{throw 'Unsupported ABI'}
  & $Dotnet publish "$PSScriptRoot/managed/MarkupContainer.csproj" -c Release -r $rid -p:DisableUnsupportedError=true -p:PublishAotUsingRuntimePack=true "-p:QualifyAc21=$qualification"
  if($LASTEXITCODE){throw "Container build failed: $rid"}
  $nativeBuild=if($QualifyAc21){"$PSScriptRoot/build/qualification-$abi"}else{"$PSScriptRoot/build/$abi"}
  & $cmake -S "$PSScriptRoot/native" -B $nativeBuild -G Ninja "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake" "-DANDROID_ABI=$abi" -DANDROID_PLATFORM=android-26 "-DCMAKE_MAKE_PROGRAM=$ninja" -DCMAKE_BUILD_TYPE=Release
  if($LASTEXITCODE){throw 'Writer configure failed'}
  & $cmake --build $nativeBuild -j 2
  if($LASTEXITCODE){throw 'Writer build failed'}
  $target=Join-Path $JniRoot $abi
  New-Item -ItemType Directory -Force $target | Out-Null
  Copy-Item "$nativeBuild/libcgwriterio.so" $target
  Copy-Item "$nativeBuild/libcgmarkup.so" $target
  Copy-Item "$PSScriptRoot/managed/bin/Release/net10.0/$rid/publish/cgmarkupcontainer.so" "$target/libcgmarkupcontainer.so"
 }
} finally {$env:PATH=$originalPath}
