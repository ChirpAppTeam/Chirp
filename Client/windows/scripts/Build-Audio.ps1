param([Parameter(Mandatory)][string]$Output)
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$package = Join-Path $Output 'rnnoise'
$dll = Join-Path $Output 'Chirp.RNNoise.dll'
$prepare = (Resolve-Path (Join-Path $PSScriptRoot '../../../scripts/prepare-rnnoise.py')).Path
$patch = (Resolve-Path (Join-Path $PSScriptRoot '../../apple/Patches/rnnoise-model-loading.patch')).Path
$stamp = @($PSCommandPath,$prepare,$patch) | Get-FileHash | ForEach-Object Hash

# SDK servicing updates can appear on NuGet before the standalone installer.
# Use matching headers and libraries together, or keep the developer shell's SDK.
$versions = [xml](Get-Content -Raw -LiteralPath (Join-Path $PSScriptRoot '../Directory.Packages.props'))
$sdk = [version]($versions.Project.ItemGroup.PackageVersion | Where-Object Include -eq 'Microsoft.Windows.SDK.BuildTools').Version
$cache = $env:NUGET_PACKAGES
if (!$cache) { $cache = Join-Path $HOME '.nuget/packages' }
$headers = Join-Path $cache "microsoft.windows.sdk.cpp/$sdk/c/Include/$($sdk.ToString(3)).0"
$libs = Join-Path $cache "microsoft.windows.sdk.cpp.x64/$sdk/c"
$includes, $libPaths = @(), @()
if ((Test-Path -LiteralPath "$headers/ucrt/stdlib.h") -and (Test-Path -LiteralPath "$libs/ucrt/x64/libucrt.lib")) {
    $includes = "/I$headers/ucrt", "/I$headers/shared", "/I$headers/um"
    $libPaths = "/LIBPATH:$libs/ucrt/x64", "/LIBPATH:$libs/um/x64"
    $stamp += $sdk.ToString()
}

$versionFile = Join-Path $Output 'rnnoise.build'
if ((Test-Path -LiteralPath $dll) -and (Test-Path -LiteralPath $versionFile) -and
    (Test-Path -LiteralPath "$package/COPYING") -and (Test-Path -LiteralPath "$package/Sources/CRNNoise/denoise.c") -and
    [IO.File]::ReadAllText($versionFile) -eq ($stamp -join ':')) { return }
python -X utf8 $prepare --output $package
if (!(Get-Command cl.exe -ErrorAction SilentlyContinue) -or ($env:VSCMD_ARG_TGT_ARCH -and $env:VSCMD_ARG_TGT_ARCH -ne 'x64')) {
    $vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
    $vs = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if (!$vs) { throw 'Install the Visual Studio x64 C++ build tools.' }
    Import-Module (Join-Path $vs 'Common7/Tools/Microsoft.VisualStudio.DevShell.dll')
    Enter-VsDevShell -VsInstallPath $vs -SkipAutomaticLocation -DevCmdArguments '-arch=x64 -host_arch=x64' | Out-Null
}
$src = Join-Path $package 'Sources/CRNNoise'
Push-Location $package
try {
    $files = (Get-ChildItem -LiteralPath $src -Filter '*.c').FullName
    cl.exe /nologo /O2 /MT /LD /std:c11 /DRNNOISE_BUILD /DDLL_EXPORT /DWIN32 /DDISABLE_DEBUG_FLOAT=1 "/I$src" "/I$src/include" @includes $files /link /MACHINE:X64 @libPaths "/OUT:$dll"
    if ($LASTEXITCODE) { throw 'RNNoise build failed' }
    [IO.File]::WriteAllText($versionFile,($stamp -join ':'))
} finally { Pop-Location }
