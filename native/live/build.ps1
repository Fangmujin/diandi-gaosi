param(
    [ValidateSet("arm64-v8a","x86_64")] [string]$Abi="arm64-v8a",
    [string]$NativeRoot=(Split-Path $PSScriptRoot -Parent),
    [string]$Ndk="$env:ANDROID_SDK_ROOT/ndk/27.2.12479018"
)
$ErrorActionPreference="Stop"
$cv="$NativeRoot/opencv-install/$Abi/sdk/native"
$libs=(Get-ChildItem "$cv/staticlibs/$Abi/*.a").FullName
$arch=if($Abi -eq 'arm64-v8a'){'aarch64'}else{'x86_64'}
$out=Join-Path $PSScriptRoot "../prebuilt/$Abi"
New-Item -ItemType Directory -Force $out | Out-Null
& "$Ndk/toolchains/llvm/prebuilt/windows-x86_64/bin/clang++.exe" "--target=$arch-linux-android24" -std=c++17 -O3 -fPIE -pie -static-libstdc++ -fomit-frame-pointer "-I$cv/jni/include" "$PSScriptRoot/main.cpp" '-Wl,--start-group' $libs '-Wl,--end-group' -lz -ldl -lm -llog '-Wl,-z,max-page-size=16384' -s -o "$out/liblive.so"
if($LASTEXITCODE -ne 0){throw "live build failed for $Abi"}
