[CmdletBinding()]
param([switch]$Test, [string]$ProjectAssetsFile, [string]$Configuration = 'Debug')
$ErrorActionPreference = 'Stop'
$PSNativeCommandUseErrorActionPreference = $true
$root = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$dest = Join-Path $root '.build/winui-native'
New-Item -ItemType Directory -Force -Path $dest | Out-Null
$previousPath = $env:Path
$previousGOOS, $previousGOARCH, $previousCGO, $previousAMD64 = $env:GOOS, $env:GOARCH, $env:CGO_ENABLED, $env:GOAMD64
$triple = 'x86_64-pc-windows-msvc'
$release = Join-Path $dest "$triple/release"
# rustup selects Client/windows/rust-toolchain.toml from Cargo's working directory.
Push-Location (Join-Path $PSScriptRoot '..')
try {
    $env:GOOS, $env:GOARCH, $env:CGO_ENABLED, $env:GOAMD64 = 'windows', 'amd64', '0', 'v1'
    & (Join-Path $PSScriptRoot 'Use-DevTools.ps1')
    & (Join-Path $PSScriptRoot 'Build-Audio.ps1') -Output $dest
    python -X utf8 (Join-Path $PSScriptRoot 'Notices.py') rnnoise (Join-Path $dest 'rnnoise') (Join-Path $dest 'rnnoise-third-party.txt')
    # The offline notice collector needs the locked target metadata, including
    # optional manifests a normal incremental build might never download.
    foreach ($manifest in '../apple/MLS/native/Cargo.toml', 'audio/Cargo.toml') {
        cargo fetch --locked --target $triple --manifest-path $manifest
        if ($LASTEXITCODE) { throw "Could not prepare locked dependencies for $manifest" }
    }
    cargo rustc --locked --target $triple --release --lib --manifest-path ../apple/MLS/native/Cargo.toml --target-dir $dest --crate-type cdylib
    if ($LASTEXITCODE) { throw 'OpenMLS build failed' }
    cargo build --locked --target $triple --release --manifest-path audio/Cargo.toml --target-dir $dest
    if ($Test) {
        cargo test --locked --target $triple --release --manifest-path audio/Cargo.toml --target-dir $dest
    }
    python -X utf8 (Join-Path $root 'scripts/prepare-mls-notices.py') --windows

    Set-Location -LiteralPath $root
    foreach ($source in @((Join-Path $release 'chirp_mls_native.dll'),(Join-Path $release 'chirp_windows_audio.dll'))) {
        $target = Join-Path $dest (Split-Path $source -Leaf)
        if (!(Test-Path -LiteralPath $target) -or (Get-FileHash $source).Hash -ne (Get-FileHash $target).Hash) {
            Copy-Item -LiteralPath $source -Destination $target -Force
        }
    }

    $modfile = Join-Path $dest 'windows.mod'
    python -X utf8 Client/windows/scripts/Prepare-LiveKit.py $modfile
    $linkFlags = @(if ($Configuration -eq 'Release') { '-ldflags=-s -w' })
    go build -trimpath @linkFlags "-modfile=$modfile" -o (Join-Path $dest 'Chirp.Protocol.exe') ./Client/windows/engine
    if ($LASTEXITCODE) { throw 'Native protocol build failed' }
    python -X utf8 Client/windows/scripts/Notices.py go $modfile (Join-Path $dest 'go-third-party.txt') (Join-Path $dest 'Chirp.Protocol.exe')
    if ($Test) {
        $tests = Join-Path $dest 'Chirp.Protocol.test.exe'
        go test "-modfile=$modfile" -c -o $tests ./Client/windows/engine
        if ($LASTEXITCODE) { throw 'Protocol test build failed' }
        $checks = Join-Path $dest 'CoreChecks'
        dotnet build Client/windows/tests/CoreChecks/CoreChecks.csproj -c Release -o $checks --nologo
        if ($LASTEXITCODE) { throw 'Portable desktop checks failed to build' }
        $previousChecks = $env:CHIRP_WINDOWS_CORE_CHECKS
        Push-Location (Join-Path $root 'Client/windows/engine')
        try {
            $env:CHIRP_WINDOWS_CORE_CHECKS = Join-Path $checks 'CoreChecks.dll'
            & $tests '-test.count=1' '-test.v'
            if ($LASTEXITCODE) { throw 'Protocol tests failed' }
        } finally {
            $env:CHIRP_WINDOWS_CORE_CHECKS = $previousChecks
            Pop-Location
        }
    }
    if ($ProjectAssetsFile) {
        python -X utf8 (Join-Path $PSScriptRoot 'Notices.py') dotnet $ProjectAssetsFile (Join-Path $dest 'dotnet-third-party.txt')
    }
} finally {
    Pop-Location
    $env:Path = $previousPath
    $env:GOOS, $env:GOARCH, $env:CGO_ENABLED, $env:GOAMD64 = $previousGOOS, $previousGOARCH, $previousCGO, $previousAMD64
}
