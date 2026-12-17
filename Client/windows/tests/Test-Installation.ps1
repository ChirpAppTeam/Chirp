# Read-only check for a clean per-user installation or its removal.
# No setup/uninstall commands are executed and the profile is never opened.
[CmdletBinding()]
param([switch] $Removed)

$ErrorActionPreference = 'Stop'
if (![Environment]::Is64BitProcess -or [Environment]::OSVersion.Platform -ne 'Win32NT' -or
    [Environment]::OSVersion.Version.Build -lt 17763) {
    throw 'Run the check from 64-bit PowerShell on the target Windows desktop.'
}
$localRoot = [Environment]::GetFolderPath('LocalApplicationData')
$homeDir = Join-Path $localRoot 'Programs\Chirp'
$exe = Join-Path $homeDir 'Chirp.exe'
$classes = 'HKCU:\Software\Classes\chirp'
$registration = 'HKCU:\Software\Microsoft\Windows\CurrentVersion\Uninstall\cn.youzifeile.chirp.windows_is1'
$desktopIcon = Join-Path ([Environment]::GetFolderPath('DesktopDirectory')) 'Chirp.lnk'
$menuIcon = Join-Path ([Environment]::GetFolderPath('Programs')) 'Chirp\Chirp.lnk'
$files = Get-Content -LiteralPath (Join-Path $PSScriptRoot '../installer/payload.txt') -Encoding utf8
$expected = foreach ($file in $files) { Join-Path $homeDir $file }

foreach ($doc in 'ChirpKey', 'ChirpLog') {
    $key = "HKCU:\Software\Classes\.$doc\DefaultIcon"
    $desired = '"{0}\Assets\{1}.ico",0' -f $homeDir, $doc
    $value = if (Test-Path -LiteralPath $key) { (Get-Item -LiteralPath $key).GetValue('') }
    if ($Removed) {
        if ($value -eq $desired) { throw "Uninstall left the .$doc icon." }
    } elseif ($value -ne $desired) {
        throw "Missing .$doc icon. Run the installation check on a clean test profile."
    }
}

if ($Removed) {
    $profileDir = Join-Path $localRoot 'cn.youzifeile.Chirp\Windows\RoomSecurityV1'
    foreach ($path in $expected + @($desktopIcon, $menuIcon, (Split-Path $menuIcon), $homeDir,
            $registration, $classes, $profileDir, 'HKCU:\Software\cn.youzifeile.Chirp\Windows\RoomSecurityV1')) {
        if (Test-Path -LiteralPath $path) { throw "Chirp uninstall left an entry at $path" }
    }
    foreach ($path in @((Split-Path $profileDir), (Join-Path $localRoot 'cn.youzifeile.Chirp'),
            'HKCU:\Software\cn.youzifeile.Chirp\Windows', 'HKCU:\Software\cn.youzifeile.Chirp',
            'HKCU:\Software\Classes\.chirpkey', 'HKCU:\Software\Classes\.chirplog')) {
        if (!(Test-Path -LiteralPath $path)) { continue }
        $item = Get-Item -LiteralPath $path -Force
        if ($item -is [Microsoft.Win32.RegistryKey]) {
            if ($item.ValueCount -eq 0 -and $item.SubKeyCount -eq 0) { throw "Empty key after uninstall: $path" }
        } elseif (!(Get-ChildItem -LiteralPath $path -Force)) { throw "Empty folder after uninstall: $path" }
    }
    Write-Output 'PASS uninstall removed the known payload, shortcuts, activation, settings and data paths.'
    return
}

foreach ($path in $expected) {
    $item = Get-Item -LiteralPath $path -Force
    if ($item.PSIsContainer -or $item.LinkType -or !$item.Length) { throw "Invalid installed file: $path" }
}
foreach ($row in Get-Content -LiteralPath (Join-Path $PSScriptRoot 'assets.sha256')) {
    $digest, $name = $row -split '  ', 2
    $installed = Get-FileHash -LiteralPath (Join-Path $homeDir "Assets\$name") -Algorithm SHA256
    if ($installed.Hash -ne $digest) { throw "Asset mismatch: $name" }
}

$setup = Get-ItemProperty -LiteralPath $registration
$managed = (Get-Item -LiteralPath (Join-Path $homeDir 'Chirp.dll')).VersionInfo
$version = "$($managed.FileMajorPart).$($managed.FileMinorPart).$($managed.FileBuildPart).$($managed.FilePrivatePart)"
if ($setup.DisplayName -ne 'Chirp' -or $setup.DisplayVersion -ne $version -or
    $setup.InstallLocation.TrimEnd('\') -ne $homeDir -or !(Test-Path -LiteralPath $setup.UninstallString.Trim('"') -PathType Leaf)) {
    throw 'Unexpected per-user uninstall metadata or release version.'
}
$command = (Get-Item -LiteralPath "$classes\shell\open\command").GetValue('')
$icon = (Get-Item -LiteralPath "$classes\DefaultIcon").GetValue('')
if ((Get-Item -LiteralPath $classes).GetValue('URL Protocol') -cne '' -or
    $command -ne ('"{0}" "----ms-protocol:%1"' -f $exe) -or $icon -ne ('"{0}",0' -f $exe)) {
    throw 'The chirp: activation command, URL protocol flag or icon is incorrect.'
}

$shell = New-Object -ComObject WScript.Shell
foreach ($link in $desktopIcon, $menuIcon) {
    if (!(Test-Path -LiteralPath $link -PathType Leaf)) { throw "Missing shortcut: $link" }
    $shortcut = $shell.CreateShortcut($link)
    if ($shortcut.TargetPath -ne $exe -or $shortcut.WorkingDirectory -ne $homeDir -or $shortcut.Arguments) {
        throw "Unexpected shortcut target: $link"
    }
}
Write-Output "PASS Chirp $version, $($files.Count) release files, icons, shortcuts, protocol and uninstall metadata."
