# Requires Build-Native.ps1 -Test and a local LiveKit server binary.
param(
    [Parameter(Mandatory)][string]$LiveKit,
    [ValidateSet('E01','E02','Both','Soak','Mixed','Loss')][string]$Case = 'Both',
    [ValidateSet(2,11,100)][int]$Rounds = 11,
    [string]$Serial,
    [int]$AdbPort,
    [switch]$Race,
    [switch]$ProtocolRace
)
$ErrorActionPreference = 'Stop'
if ($Race -and $ProtocolRace) { throw 'Choose either -Race or -ProtocolRace' }
if ($Case -ne 'Soak' -and $PSBoundParameters.ContainsKey('Rounds')) { throw '-Rounds requires -Case Soak' }
if ($Case -eq 'Soak' -and ($Race -or $ProtocolRace)) { throw 'Run Soak separately from race detection' }
if ($Case -eq 'Mixed' -and ($Serial -notmatch '^emulator-[0-9]{4,5}$' -or $AdbPort -lt 1024 -or $AdbPort -gt 65535 -or $Race -or $ProtocolRace)) {
    throw 'Mixed requires an isolated -Serial and -AdbPort, with recording already granted and no race instrumentation'
}
$root = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$server = (Resolve-Path -LiteralPath $LiveKit).Path
Push-Location $root
try {
    $dest = (Resolve-Path .build/winui-native).Path
    $id = [guid]::NewGuid().ToString('N')
    $run = New-Item -ItemType Directory -Path (Join-Path $root ".build/p11/media-$id")
    if ($Case -ne 'Mixed') {
        $env:CHIRP_TEST_TRACE = (New-Item -ItemType Directory -Path (Join-Path $root ".build/room-rotation/R11/media-$id")).FullName
        Write-Output "Anonymous observations in .build/room-rotation/R11/media-$id"
        dotnet build Client/windows/tests/DesktopBehavior.csproj -c Release --nologo
        if ($LASTEXITCODE) { throw 'Desktop codec build failed' }
        $env:CHIRP_TEST_CODEC = (Resolve-Path 'Client/windows/tests/bin/Release/net11.0-windows10.0.26100.0/win-x64/DesktopBehavior.dll').Path
    }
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
    if ($Case -eq 'Mixed') {
        # The AVD reaches host loopback at 10.0.2.2. Translate only that
        # candidate for Pion on the host. Both IP filters remain loopback-only.
        foreach ($edit in @(
            @('func (t *PCTransport) AddICECandidate(candidate webrtc.ICECandidateInit) error {', 'candidate.Candidate'),
            @('func (t *PCTransport) SetRemoteDescription(sd webrtc.SessionDescription) error {', 'sd.SDP')
        )) {
            if ($raw.Split($edit[0], [StringSplitOptions]::None).Count -ne 2) { throw 'Review AVD ICE mapping' }
            $raw = $raw.Replace($edit[0], $edit[0] + "`n" + $edit[1] + ' = strings.ReplaceAll(' + $edit[1] + ', " 10.0.2.2 ", " 127.0.0.1 ")')
        }
    }
    $raw.Replace($needle, @'
se := webrtc.SettingEngine{}
    se.SetIncludeLoopbackCandidate(true)
    se.SetIPFilter(func(ip net.IP) bool { return ip.Equal(net.IPv4(127, 0, 0, 1)) })
    se.SetRemoteIPFilter(func(ip net.IP) bool { return ip.Equal(net.IPv4(127, 0, 0, 1)) })
'@) | Set-Content -LiteralPath $testTransport -Encoding utf8NoBOM
    # Test-only probes. Require an unambiguous match for every insertion,
    # including the post, return and obsolete paths of renewPermit.
    $files = @{ $path = $local; $transport = $testTransport }
    function Add-MediaObservation([string]$name, [System.Collections.IDictionary]$edits) {
        $original = (Resolve-Path "Client/windows/engine/$name").Path
        $body = (Get-Content -LiteralPath $original -Raw -Encoding utf8).Replace("`r`n", "`n")
        foreach ($key in $edits.Keys) {
            if ($body.Split([string]$key, [StringSplitOptions]::None).Count -ne 2) {
                throw "Review media observation in $name at $key"
            }
            $body = $body.Replace([string]$key, [string]$edits[$key])
        }
        $copy = Join-Path $run $name
        $body | Set-Content -LiteralPath $copy -Encoding utf8NoBOM
        $files[$original] = $copy
    }
    $sample = '_ = mic.track.WriteSample(media.Sample{Data: out, Duration: 20 * time.Millisecond}, &lk.SampleWriteOptions{AudioLevel: &level})'
    $send = 'func (m *rtc) send(r *admission, group string, packet []byte, level uint8) {'
    Add-MediaObservation 'media.go' ([ordered]@{
        $sample = "traceLiveSend(r, group, out, ticks(), traceUS(), $($sample.Substring(4)))"
        $send = $send + '
    traceFrame("input", r.entry, "", group, traceUS(), nil)'
        'verifiedGroup = d.group' = 'verifiedGroup = d.group
            traceFrame("auth", r.entry, entry, d.group, traceUS(), pkt.Payload, d.source)'
        'pub.SetMuted(muted)' = 'pub.SetMuted(muted)
        traceMark(r, "publication", group, traceUS(), obj{"muted": muted})'
    })
    if ($Case -eq 'Loss') {
        $media = $files[(Resolve-Path 'Client/windows/engine/media.go').Path]
        $body = Get-Content -LiteralPath $media -Raw -Encoding utf8
        $readLoop = 'for r.ctx.Err() == nil && current() {'
        $preOpen = 'ok := r.openVoice(entry, track.Codec().MimeType, pkt.Payload,'
        foreach ($key in @($readLoop, $preOpen)) {
            if ($body.Split($key, [StringSplitOptions]::None).Count -ne 2) { throw 'Review RTP loss probe' }
        }
        $body.Replace($readLoop, 'drop := liveLoss(r.entry, entry)
    ' + $readLoop).Replace($preOpen, 'if drop() { continue }
        ' + $preOpen) | Set-Content -LiteralPath $media -Encoding utf8NoBOM
    }
    Add-MediaObservation 'voice.go' @{
        'n, token, rc := abiFrame(b, nil, packet, plain)' = 'n, token, rc := abiFrame(b, nil, packet, plain)
    if rc != frameOK { traceFrame("nativeOpenReject", r.entry, peer, r.live.name, traceUS(), packet) }'
        'if !r.voiceAllowed(group) || !abiPermitted(r.tx) {' = 'if !r.voiceAllowed(group) || !abiPermitted(r.tx) {
        if r.live != nil && r.live.name != group { traceFrame("staleInput", r.entry, "", group, traceUS(), nil) }'
        'n, token, rc := abiFrame(r.tx, key(group), opus, out)' = 'n, token, rc := abiFrame(r.tx, key(group), opus, out)
    if rc != frameOK { traceFrame("nativeSealReject", r.entry, "", group, traceUS(), nil) }'
    }
    Add-MediaObservation 'ipc.go' @{
        'w.mu.Lock()' = 'if !w.mu.TryLock() {
            if realtime { traceBusy(payload) }
            w.mu.Lock()
        }
        writingControl.Store(!realtime)'
        'if ticks() >= deadline {' = 'if ticks() >= deadline {
            tracePipeFrame(payload,"expiredWrite")'
        'n, e := w.dst.Write(line)' = 'tracePipeOrder(payload)
        n, e := w.dst.Write(line)'
    }
    Add-MediaObservation 'room_view.go' @{
        'view := r.viewLocked()' = 'view := r.viewLocked()
        view["traceUS"] = traceUS()'
        'if r.ctx.Err() != nil || track == 0 || r.publishedRevision != d.revision' = 'if r.publishedRevision != d.revision {
        traceFrame("retiredView", r.entry, peer, d.group, traceUS(), nil)
    }
    if r.ctx.Err() != nil || track == 0 || r.publishedRevision != d.revision'
        'if valid && ticks() < d.until {' = 'if !valid { traceFrame("retiredDelivery", r.entry, peer, d.group, traceUS(), nil) }
    if valid && ticks() < d.until {'
    }
    Add-MediaObservation 'room.go' @{
        'func(e group.Event) error {' = 'func(e group.Event) error {
            traceDecision(r, e, "switch")'
        'err := r.activateRound(c, e, received)' = 'err := r.activateRound(c, e, received)
    if err == nil { traceDecision(r, e, "activated") }'
    }
    Add-MediaObservation 'confirmation.go' @{
        'c.tQ = continuousTime()' = 'c.tQ = continuousTime()
        traceMark(r, "challenge", c.name, traceUS(), obj{})'
        'c.tA = continuousTime()' = 'c.tA = continuousTime()
        traceMark(r, "freeze", c.name, traceUS(), obj{})'
    }
    Add-MediaObservation 'activation.go' @{
        'r.grant, r.audio, r.rotation = p.grant, p.audio, rotation' = 'r.grant, r.audio, r.rotation = p.grant, p.audio, rotation
        if c.kind == "rotate" {
            traceMark(r, "firstPermit", c.name, traceUS(), obj{"grantMS": max(0,p.grant-ticks()), "proofMS": max(0,p.proof-ticks()), "oldMS": max(0,r.grace-ticks())})
        }'
    }
    $renew = 'func (r *admission) renewPermit(ctx context.Context, loop *permitLoop, sequence uint64, start int64) error {'
    $post = 'e = r.l.t.post(ctx, "/room/group/permit", q, &p)'
    $obsolete = 'return r.finishPermit(loop, sequence, a, start, token, p, e)'
    Add-MediaObservation 'permit.go' ([ordered]@{
        $renew = $renew.Replace(') error {', ') (renewErr error) {')
        'loop.schedule(start, continuousTime(), err, r.nextEvidenceExpiry())' = 'wasQuick := loop.quick != 0
        loop.schedule(start, continuousTime(), err, r.nextEvidenceExpiry())
        if !wasQuick && loop.next < start+time.Second {
            traceMark(r, "regularAdvance", r.live.name, traceUS(), obj{"intervalMS":(loop.next-start).Milliseconds(),"leftMS":r.nextEvidenceExpiry()-ticks()})
        }'
        'data, e := r.l.t.core.call(permitBegin,' = 'beginUS := traceUS()
    data, e := r.l.t.core.call(permitBegin,'
        $post = 'generation, postUS := permitSequence.Add(1), traceUS()
    ' + $post + '
    replyUS, retired := traceUS(), ""
    defer func(httpErr error) {
        if retired == "" && httpErr == nil && renewErr == nil {
            traceMark(r, "grant", a.name, traceUS(), obj{"generation": generation})
        }
        tracePermit(r, a, generation, beginUS, postUS, replyUS, p.Rotation.Reason, httpErr, renewErr, retired)
    }(e)'
        $obsolete = 'if r.obsolete(loop, sequence, a) {
        switch {
        case a != r.live: retired = "superseded"
        case r.ctx.Err() != nil: retired = "cancelled"
        default: retired = "suspended"
        }
    }
    ' + $obsolete
        'r.media.mute(!r.mic)' = 'r.media.mute(!r.mic)
        traceIntent(r)'
    })
    Add-MediaObservation 'room_process_windows_test.go' @{
        'app.serve(ctx, os.Stdin, w)' = 'app.serve(ctx, os.Stdin, w)
        flushMediaTrace(w)'
    }
    $overlay = Join-Path $run 'overlay.json'
    @{ Replace = $files } | ConvertTo-Json | Set-Content -LiteralPath $overlay -Encoding utf8NoBOM
    Copy-Item -LiteralPath "$dest/chirp_mls_native.dll" -Destination $run
    $exe = Join-Path $run 'P11.media.test.exe'
    $flags = @()
    if ($Race) { $flags += '-race' }
    go test @flags "-modfile=$dest/windows.mod" "-overlay=$overlay" -tags integration -c -o $exe ./Client/windows/engine
    if ($LASTEXITCODE) { throw 'Media test compilation failed' }
    if ($Case -eq 'Mixed') {
        python -B -X utf8 scripts/test-android-gateway.py --serial $Serial --adb-port $AdbPort --livekit $server --windows-peer $exe --mixed-recording-rotation
        if ($LASTEXITCODE) { throw 'Mixed recording rotation failed' }
        return
    }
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
    $tests = '^TestLive(PermitResults|MediaTrace)$|' + $pattern
    if ($Case -eq 'Soak') {
        $info = [Diagnostics.ProcessStartInfo]::new($exe)
        $info.UseShellExecute = $false
        $info.WorkingDirectory = $PWD.Path
        $info.Environment['CHIRP_TEST_SOAK_ROUNDS'] = [string]$Rounds
        $parentMinutes = if ($Rounds -eq 100) { 130 } else { 20 }
        foreach ($arg in @('-test.v','-test.count=1',"-test.timeout=${parentMinutes}m",'-test.run',$tests)) {
            $info.ArgumentList.Add($arg)
        }
        $wait = [TimeSpan]::FromMinutes($parentMinutes + 5)
        Write-Output "Soak rounds=$Rounds wrapper wait=$wait (after build)"
        $process = [Diagnostics.Process]::Start($info)
        try {
            if (!$process.WaitForExit([int]$wait.TotalMilliseconds)) {
                $process.Kill($true)
                $process.WaitForExit()
                throw 'LiveKit soak exceeded wrapper budget'
            }
            if ($process.ExitCode) { throw 'LiveKit soak failed' }
        } finally {
            $process.Dispose()
        }
    } else {
        & $exe '-test.v' '-test.count=1' '-test.timeout=20m' '-test.run' $tests
        if ($LASTEXITCODE) { throw 'LiveKit integration failed' }
    }
} finally {
    Pop-Location
    if ($run -and (Resolve-Path -LiteralPath $run.FullName).Path -eq (Join-Path $root ".build/p11/media-$id")) {
        Remove-Item -LiteralPath $run.FullName -Force -Recurse
    }
}
