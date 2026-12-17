# Requires Build-Native.ps1 -Test and a local LiveKit server binary.
param(
    [Parameter(Mandatory)][string]$LiveKit,
    [ValidateSet('E01','E02','Both')][string]$Case = 'Both',
    [switch]$Race,
    [switch]$ProtocolRace
)
$ErrorActionPreference = 'Stop'
if ($Race -and $ProtocolRace) { throw 'Choose either -Race or -ProtocolRace' }
$root = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$server = (Resolve-Path -LiteralPath $LiveKit).Path
Push-Location $root
try {
    $dest = (Resolve-Path .build/winui-native).Path
    $run = New-Item -ItemType Directory -Path (Join-Path $root ".build/p11/media-$([guid]::NewGuid().ToString('N'))") -Force
    dotnet build Client/windows/tests/DesktopBehavior.csproj -c Release --nologo
    if ($LASTEXITCODE) { throw 'Desktop codec build failed' }
    $env:CHIRP_TEST_CODEC = (Resolve-Path 'Client/windows/tests/bin/Release/net11.0-windows10.0.26100.0/win-x64/DesktopBehavior.dll').Path
    $env:CHIRP_WINDOWS_CORE_CHECKS = (Resolve-Path "$dest/CoreChecks/CoreChecks.dll").Path
    $env:CHIRP_TEST_LIVEKIT = $server
    & $server --version
    if ($LASTEXITCODE) { throw 'LiveKit required' }
    # Replace only the two Compose service addresses at test compile time.
    $listener = [Net.Sockets.TcpListener]::new([Net.IPAddress]::Loopback, 0)
    $listener.Start()
    try { $env:CHIRP_TEST_PORT = [string]$listener.LocalEndpoint.Port }
    finally { $listener.Stop() }
    $path = (Resolve-Path 'internal/httpapi/server.go').Path
    $source = Get-Content -LiteralPath $path -Raw -Encoding utf8
    if ([regex]::Matches($source, 'livekit:7880').Count -ne 2) { throw 'Review gateway endpoints' }
    $local = Join-Path $run 'server.go'
    $source.Replace('livekit:7880', "127.0.0.1:$env:CHIRP_TEST_PORT") | Set-Content -LiteralPath $local -Encoding utf8NoBOM
    # Pion normally excludes loopback candidates. Constrain both ends to
    # 127.0.0.1 for this build only, retaining the production signalling path.
    $sdk = go list "-modfile=$dest/windows.mod" -f '{{.Dir}}' github.com/livekit/server-sdk-go/v2
    if ($LASTEXITCODE) { throw 'Missing private Windows module' }
    $transport = Join-Path $sdk 'transport.go'
    $raw = Get-Content -LiteralPath $transport -Raw -Encoding utf8
    $needle = 'se := webrtc.SettingEngine{}'
    if ($raw.Split($needle, [StringSplitOptions]::None).Count -ne 2) { throw 'Review ICE settings' }
    $testTransport = Join-Path $run 'transport.go'
    $raw.Replace($needle, @'
se := webrtc.SettingEngine{}
    se.SetIncludeLoopbackCandidate(true)
    se.SetIPFilter(func(ip net.IP) bool { return ip.Equal(net.IPv4(127, 0, 0, 1)) })
    se.SetRemoteIPFilter(func(ip net.IP) bool { return ip.Equal(net.IPv4(127, 0, 0, 1)) })
'@) | Set-Content -LiteralPath $testTransport -Encoding utf8NoBOM
    # Timestamp the first successful protected sample, and count permit HTTP
    # results. Keep both observations outside the admission lock and off disk.
    $media = (Resolve-Path 'Client/windows/engine/media.go').Path
    $permit = (Resolve-Path 'Client/windows/engine/permit.go').Path
    $testMedia = Join-Path $run 'media.go'
    $testPermit = Join-Path $run 'permit.go'
    $raw = Get-Content -LiteralPath $media -Raw -Encoding utf8
    $sample = '_ = mic.track.WriteSample(media.Sample{Data: out, Duration: 20 * time.Millisecond}, &lk.SampleWriteOptions{AudioLevel: &level})'
    if ($raw.Split($sample, [StringSplitOptions]::None).Count -ne 2) { throw 'Review sample handoff' }
    $raw.Replace($sample, "traceLiveSend(r, group, ticks(), $($sample.Substring(4)))") | Set-Content -LiteralPath $testMedia -Encoding utf8NoBOM
    $raw = Get-Content -LiteralPath $permit -Raw -Encoding utf8
    $post = 'e = r.l.t.post(ctx, "/room/group/permit", q, &p)'
    if ($raw.Split($post, [StringSplitOptions]::None).Count -ne 2) { throw 'Review permit renewals' }
    # Record the result of the real renewal, after releasing r.gate. An HTTP
    # error for a retired request is distinct from a failed live renewal.
    $renew = 'func (r *admission) renewPermit() error {'
    $obsolete = 'if r.ctx.Err() != nil || a != r.live || r.suspended {'
    foreach ($point in @($renew, $obsolete)) {
        if ($raw.Split($point, [StringSplitOptions]::None).Count -ne 2) { throw 'Review permit disposition' }
    }
    $raw = $raw.Replace($renew, 'func (r *admission) renewPermit() (renewErr error) {')
    $raw = $raw.Replace($post, "$post`n`tretired := false`n`tdefer func(httpErr error) { traceLivePermit(r, httpErr, renewErr, retired) }(e)")
    $raw.Replace($obsolete, "$obsolete`n`t`tretired = true") | Set-Content -LiteralPath $testPermit -Encoding utf8NoBOM
    $overlay = Join-Path $run 'overlay.json'
    $files = @{ $path = $local; $transport = $testTransport; $media = $testMedia; $permit = $testPermit }
    @{ Replace = $files } | ConvertTo-Json | Set-Content -LiteralPath $overlay -Encoding utf8NoBOM
    Copy-Item -LiteralPath "$dest/chirp_mls_native.dll" -Destination $run
    $exe = Join-Path $run 'P11.media.test.exe'
    $flags = @()
    if ($Race) { $flags += '-race' }
    go test @flags "-modfile=$dest/windows.mod" "-overlay=$overlay" -tags integration -c -o $exe ./Client/windows/engine
    if ($LASTEXITCODE) { throw 'Media test compilation failed' }
    $env:CHIRP_TEST_PROTOCOL_RACE = '0'
    if ($ProtocolRace) {
        $child = Join-Path $run 'P11.protocol.race.test.exe'
        go test -race "-modfile=$dest/windows.mod" "-overlay=$overlay" -tags integration -c -o $child ./Client/windows/engine
        if ($LASTEXITCODE) { throw 'Race protocol test compilation failed' }
        $env:CHIRP_TEST_PROTOCOL_RACE = '1'
    }
    Write-Output "Gateway race detection=$([bool]$Race), protocol race detection=$($Race -or $ProtocolRace)"
    Set-Location Client/windows/engine
    $pattern = if ($Case -eq 'Both') { '^TestLiveKitE0[12]$' } else { "^TestLiveKit$Case$" }
    $listed = @(& $exe '-test.list' $pattern | Where-Object { $_ -match $pattern })
    if ($LASTEXITCODE -or $listed.Count -ne (1 + [int]($Case -eq 'Both'))) { throw 'Missing media tests' }
    & $exe '-test.v' '-test.count=1' '-test.timeout=20m' '-test.run' ('^TestLivePermitResults$|' + $pattern)
    if ($LASTEXITCODE) { throw 'LiveKit integration failed' }
} finally {
    Pop-Location
}
