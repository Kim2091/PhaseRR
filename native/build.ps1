# Builds rr_shim.dll against a local NGX SDK. Nothing from the SDK is copied into this repo.
param(
  [string]$NgxSdkDir = $env:NGX_SDK_DIR,
  [string]$Config = "Release"
)
$ErrorActionPreference = "Stop"
if (-not $NgxSdkDir) {
  throw "Set -NgxSdkDir (or NGX_SDK_DIR) to an NGX / DLSS SDK root. See ../README.md."
}
$cmake = "C:\Program Files\Microsoft Visual Studio\2022\Professional\Common7\IDE\CommonExtensions\Microsoft\CMake\CMake\bin\cmake.exe"
if (-not (Test-Path $cmake)) { $cmake = "cmake" }
$buildDir = Join-Path $PSScriptRoot "build"
& $cmake -S $PSScriptRoot -B $buildDir -G "Visual Studio 17 2022" -A x64 "-DNGX_SDK_DIR=$($NgxSdkDir -replace '\\','/')"
if ($LASTEXITCODE -ne 0) { throw "CMake configure failed" }
& $cmake --build $buildDir --config $Config
if ($LASTEXITCODE -ne 0) { throw "Build failed" }
Write-Host "Built $(Join-Path $buildDir "$Config\rr_shim.dll")"
