param(
    [ValidateSet("OpenCL","clvk")][string]$Backend = "OpenCL",
    [string]$Serial = "",
    [string]$Sdk = "",
    [string]$OpenCLHeaders = "",
    [string]$ClvkLibrary = "",
    [string]$ClvkLicense = "",
    [int]$Jobs = 2
)
$ErrorActionPreference = "Stop"
$root = $PSScriptRoot
function Run([string]$exe, [string[]]$arguments) {
    & $exe @arguments
    if ($LASTEXITCODE -ne 0) { throw "$exe failed: $LASTEXITCODE" }
}
if (!$Sdk) { $Sdk = $env:ANDROID_SDK_ROOT }
if (!$Sdk) { $Sdk = $env:ANDROID_HOME }
if (!$Sdk) { $Sdk = Join-Path $env:LOCALAPPDATA "Android\Sdk" }
$Sdk = (Resolve-Path $Sdk).Path
$ndk = Join-Path $Sdk "ndk\27.3.13750724"
$cmakeDir = Join-Path $Sdk "cmake\3.22.1\bin"
$cmake = Join-Path $cmakeDir "cmake.exe"
$ninja = Join-Path $cmakeDir "ninja.exe"
$readelf = Join-Path $ndk "toolchains\llvm\prebuilt\windows-x86_64\bin\llvm-readelf.exe"
foreach ($path in @($cmake,$ninja,$readelf)) {
    if (!(Test-Path $path -PathType Leaf)) { throw "Missing NDK 27.3.13750724 or CMake 3.22.1: $path" }
}
$work = Join-Path $root ".native-build\gpu"
New-Item -ItemType Directory -Force $work | Out-Null
if (!$OpenCLHeaders) {
    $OpenCLHeaders = Join-Path $work "OpenCL-Headers"
    if (!(Test-Path (Join-Path $OpenCLHeaders "CL\cl.h"))) {
        # Explicit developer setup only; ordinary Gradle never downloads dependencies.
        Run "git" @("clone","--depth","1","--branch","v2024.10.24","https://github.com/KhronosGroup/OpenCL-Headers.git",$OpenCLHeaders)
    }
}
$OpenCLHeaders = (Resolve-Path $OpenCLHeaders).Path
if (!(Test-Path (Join-Path $OpenCLHeaders "CL\cl.h"))) { throw "OpenCL headers missing" }
if ($Backend -eq "OpenCL") {
    $adb = Join-Path $Sdk "platform-tools\adb.exe"
    $adbArgs = @()
    if ($Serial) { $adbArgs = @("-s",$Serial) }
    # Only use the phone's driver as a link-time input. Never package or redistribute it.
    $library = Join-Path $work "vendor-libOpenCL.so"
    $found = $false
    foreach ($remote in @("/vendor/lib64/libOpenCL.so","/vendor/lib64/egl/libGLES_mali.so","/odm/lib64/libOpenCL.so","/vendor/lib64/libGLES_mali.so")) {
        & $adb @adbArgs shell test -r $remote
        if ($LASTEXITCODE -ne 0) { continue }
        Run $adb ($adbArgs + @("pull",$remote,$library))
        $found = $true
        break
    }
    if (!$found) { throw "No readable OpenCL vendor driver found on this device" }
    $suffix = "opencl"
} else {
    if (!$ClvkLibrary -or !$ClvkLicense) { throw "Provide a locally built ARM64 clvk libOpenCL.so and its license notice file" }
    $library = (Resolve-Path $ClvkLibrary).Path
    $ClvkLicense = (Resolve-Path $ClvkLicense).Path
    $suffix = "clvk"
}
$elf = (& $readelf -h -d $library | Out-String)
if ($LASTEXITCODE -ne 0 -or $elf -notmatch "AArch64") { throw "Not an ARM64 ELF library" }
if ($Backend -eq "clvk" -and $elf -notmatch '\(SONAME\).*\[libOpenCL\.so\]') {
    throw "clvk must have SONAME libOpenCL.so"
}
if ($Backend -eq "OpenCL" -and $elf -notmatch '\(SONAME\)') { throw "Vendor library has no SONAME; do not link its local path" }
if ($Backend -eq "clvk" -and $elf -match '\(NEEDED\).*\[libc\+\+_shared\.so\]') {
    throw "Build clvk with static C++ runtime; shared runtime is not bundled by this script"
}
$symbols = (& $readelf --dyn-syms --wide $library | Out-String)
if ($LASTEXITCODE -ne 0 -or $symbols -notmatch '\bclGetPlatformIDs\b') { throw "Library does not expose OpenCL entry points" }
$build = Join-Path $work $suffix
$source = Join-Path $root "third_party\KataGo\cpp"
Run $cmake @("-S",$source,"-B",$build,"-G","Ninja",
    "-DCMAKE_MAKE_PROGRAM=$ninja","-DCMAKE_BUILD_TYPE=Release",
    "-DCMAKE_TOOLCHAIN_FILE=$ndk/build/cmake/android.toolchain.cmake",
    "-DANDROID_ABI=arm64-v8a","-DANDROID_PLATFORM=android-34","-DANDROID_STL=c++_static",
    "-DCMAKE_CXX_FLAGS=-DBYTE_ORDER=1234 -DLITTLE_ENDIAN=1234 -DBIG_ENDIAN=4321",
    "-DUSE_BACKEND=OPENCL","-DOpenCL_INCLUDE_DIR=$OpenCLHeaders","-DOpenCL_LIBRARY=$library",
    "-DNO_GIT_REVISION=1","-DCMAKE_EXE_LINKER_FLAGS=-Wl,-z,max-page-size=16384 -Wl,--allow-shlib-undefined")
Run $cmake @("--build",$build,"--target","katago","--parallel","$Jobs")
$exe = Join-Path $build "katago"
if (!(Test-Path $exe -PathType Leaf)) { throw "KataGo executable not produced" }
$native = Join-Path $root "app\src\main\jniLibs\arm64-v8a"
$dest = Join-Path $native "libkatago_$suffix.so"
function Publish([string]$sourceFile,[string]$destination,[string]$digest) {
    Copy-Item -Force $sourceFile $destination
    (Get-FileHash -Algorithm SHA256 $destination).Hash.ToLowerInvariant() | Set-Content -Encoding ascii $digest
}
if ($Backend -eq "clvk") {
    Publish $library (Join-Path $native "libOpenCL.so") (Join-Path $root "third_party\clvk.arm64.sha256")
    Copy-Item -Force $ClvkLicense (Join-Path $root "app\src\main\assets\licenses\clvk-NOTICES.txt")
}
Publish $exe $dest (Join-Path $root "third_party\KataGo.$suffix.arm64.sha256")
Write-Host "Built $dest. Run gradlew.bat :app:assembleDebug, then test on device."
Write-Host "GPU runtime and tuning are not verified by this cross-build."
