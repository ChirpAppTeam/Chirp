[CmdletBinding()]
param([Parameter(Mandatory)][string] $Payload)

$ErrorActionPreference = 'Stop'

# Per-user install. Stage only the redistributable x64 release CRT from the
# building Visual Studio installation. Never copy DLLs from System32 or PATH.
$roots = @()
if ($env:VCToolsRedistDir) { $roots += $env:VCToolsRedistDir }
$vswhere = Join-Path ${env:ProgramFiles(x86)} 'Microsoft Visual Studio/Installer/vswhere.exe'
if (Test-Path -LiteralPath $vswhere -PathType Leaf) {
    $install = & $vswhere -latest -products '*' -requires Microsoft.VisualStudio.Component.VC.Tools.x86.x64 -property installationPath
    if ($install) {
        $base = Join-Path $install 'VC/Redist/MSVC'
        if (Test-Path -LiteralPath $base -PathType Container) {
            $roots += (Get-ChildItem -LiteralPath $base -Directory -Filter '14.*').FullName
        }
    }
}

$candidates = foreach ($root in $roots) {
    if (!$root) { continue }
    $x64 = Join-Path $root 'x64'
    if (!(Test-Path -LiteralPath $x64 -PathType Container)) { continue }
    foreach ($folder in Get-ChildItem -LiteralPath $x64 -Directory -Filter 'Microsoft.VC*.CRT') {
        if ($folder.Name -notmatch '^Microsoft\.VC14\d\.CRT$') { continue }
        $runtime = Get-Item -LiteralPath (Join-Path $folder.FullName 'vcruntime140.dll') -ErrorAction SilentlyContinue
        if ($runtime) {
            [pscustomobject]@{ Folder = $folder.FullName; Version = $runtime.VersionInfo.FileVersionRaw }
        }
    }
}
$crt = $candidates | Sort-Object -Property Version -Descending | Select-Object -First 1
if (!$crt) { throw 'Missing Visual Studio x64 release CRT. Check the C++ tools or VCToolsRedistDir.' }
Write-Verbose "Staging Visual C++ runtime $($crt.Version)"
foreach ($file in Get-ChildItem -LiteralPath $crt.Folder -File -Filter '*.dll') {
    $dest = Join-Path $Payload $file.Name
    $present = Get-Item -LiteralPath $dest -ErrorAction SilentlyContinue
    if ($present -and $present.VersionInfo.FileVersionRaw -ge $file.VersionInfo.FileVersionRaw) { continue }
    Copy-Item -LiteralPath $file.FullName -Destination $dest -Force
}
