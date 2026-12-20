# W supplies the processing DLLs. No WASAPI input or output is opened.
$ErrorActionPreference = 'Stop'
$root = (Resolve-Path (Join-Path $PSScriptRoot '../../..')).Path
$dir = Join-Path $root ".build/room-rotation/R07/probe-$([guid]::NewGuid().ToString('N'))"
$work = New-Item -ItemType Directory -Path $dir
$previous = $env:Path

function Copy-ObservedAudioSource([string]$name, [System.Collections.IDictionary]$edits) {
    $body = (Get-Content -LiteralPath (Join-Path $PSScriptRoot "../Chirp/$name") -Raw -Encoding utf8).Replace("`r`n", "`n")
    foreach ($key in $edits.Keys) {
        if ($body.Split([string]$key, [StringSplitOptions]::None).Count -ne 2) {
            throw "Review audio observation in $name at $key"
        }
        $body = $body.Replace([string]$key, [string]$edits[$key])
    }
    $body | Set-Content -LiteralPath (Join-Path $work $name) -Encoding utf8NoBOM
}

try {
    # Simulate a retained recorder in Renew only. Capture still checks owner,
    # generation, lease, packet timestamp, silence and discontinuity flags.
    $invoke = 'Encoded?.Invoke(owner, compressed[..length], audioLevel);'
    Copy-ObservedAudioSource 'AudioService.cs' @{
        'gate.Reset();' = 'gate.Reset(); GateResets++;'
        "private void ResetCaptureProcessors(bool probe)`n    {" = "private void ResetCaptureProcessors(bool probe)`n    {`n        ProcessorResets++;"
        $invoke = '{ var begin = RoomAudioProbe.Start(); ' + $invoke + ' RoomAudioProbe.Encoded.Add(RoomAudioProbe.Elapsed(begin)); }'
    }
    Copy-ObservedAudioSource 'AudioLease.cs' @{
        'if (input != null && !testing' = 'if ((input != null || synthetic) && !testing'
        'if (input != null && captureGroup == group' = 'if ((input != null || synthetic) && captureGroup == group'
        'mixer.ClearRemote();' = 'mixer.ClearRemote(); RemoteClears++; DecoderDrops += decoders.Count;'
        'decoder!.Dispose();' = 'decoder!.Dispose(); DecoderDrops++;'
    }
    $serialize = 'line = JsonSerializer.SerializeToUtf8Bytes(new { op = "voice", args = new { group, packet, audioLevel } });'
    Copy-ObservedAudioSource 'ProtocolClient.cs' @{
        '!writer.Wait(0)' = '!RoomAudioProbe.Acquire(writer)'
        $serialize = 'var begin = RoomAudioProbe.Start(); ' + $serialize + ' RoomAudioProbe.Serialized.Add(RoomAudioProbe.Elapsed(begin));'
        'await Write(line).ConfigureAwait(false);' = 'var begin = RoomAudioProbe.Start(); await Write(line).ConfigureAwait(false); RoomAudioProbe.Written.Add(RoomAudioProbe.Elapsed(begin));'
    }
    $native = (Resolve-Path -LiteralPath (Join-Path $root '.build/winui-native')).Path
    $env:Path = "$native;$previous"
    $artifacts = Join-Path $work 'artifacts'
    dotnet build (Join-Path $PSScriptRoot 'DesktopBehavior.csproj') -c Release "-p:RoomProbe=$dir" --artifacts-path $artifacts --nologo
    if ($LASTEXITCODE) { throw 'Could not build audio fixture' }
    $program = @(Get-ChildItem -LiteralPath (Join-Path $artifacts 'bin') -Filter DesktopBehavior.dll -Recurse)
    if ($program.Count -ne 1) { throw 'Expected one DesktopBehavior test assembly' }
    dotnet $program[0].FullName --rotation-probe
    if ($LASTEXITCODE) { throw 'Audio measurement failed' }
} finally {
    $env:Path = $previous
    if ((Resolve-Path -LiteralPath $work.FullName).Path -eq $dir) {
        Remove-Item -LiteralPath $work.FullName -Force -Recurse
    }
}
