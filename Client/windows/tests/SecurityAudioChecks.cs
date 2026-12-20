using static CaptureHandoffChecks;
using System.Runtime.InteropServices;
using Chirp;
using NAudio.Wave;

internal static class SecurityAudioChecks
{
    private static void Check(bool pass, string reason)
    {
        if (!pass) throw new InvalidOperationException(reason);
    }

    // Opt-in, render only. Never open capture, a loopback recorder or a real room.
    internal static async Task PlayOutput()
    {
        using var output = new AudioService { Master = 15 };
        output.BeginEntry("offline");
        var change = new SecurityChange("test", "offline", "offline", 1, 1, true);
        var watch = System.Diagnostics.Stopwatch.StartNew();
        var result = await output.PlaySecurity(change, false).WaitAsync(TimeSpan.FromSeconds(3));
        Console.WriteLine($"WASAPI {result} after {watch.Elapsed.TotalMilliseconds:F2} ms");
        if (result is "muted" or "unavailable")
        {
            Console.WriteLine("SKIP no audible default endpoint");
            return;
        }
        Check(result == "started", "default render failed");
        await output.AlertsDone.WaitAsync(TimeSpan.FromSeconds(9));
        var spoken = watch.Elapsed;
        var sounds = new RoomSounds();
        Check(spoken.TotalSeconds >= sounds.CopySecurity(true, false).Length / 48000d - .1 &&
            output.Playing && !output.HasInput, "incomplete warning");
        watch.Restart();
        Check(await output.PlaySecurity(change with { Id = 2, Warning = false }, false) == "", "recovery failed");
        await output.AlertsDone.WaitAsync(TimeSpan.FromSeconds(5));
        var restored = watch.Elapsed;
        Check(restored.TotalSeconds >= sounds.CopySecurity(false, false).Length / 48000d - .1 &&
            output.Playing && !output.HasInput, "incomplete recovery");
        await Task.Delay(150);
        Console.WriteLine($"PASS default WASAPI, Chinese warning {spoken.TotalSeconds:F3} s including open, recovery {restored.TotalSeconds:F3} s, no capture");
    }

    internal static async Task Run(string folder)
    {
        // Decode the deployed files independently of the app's language selection and cache.
        short[] Read(string path)
        {
            using var source = new MediaFoundationReader(Path.Combine(folder, path));
            using var converter = new MediaFoundationResampler(source, new WaveFormat(48000, 16, 1));
            using var pcm = new MemoryStream();
            var buffer = new byte[8192];
            int n;
            while ((n = converter.Read(buffer)) > 0) pcm.Write(buffer, 0, n);
            var samples = MemoryMarshal.Cast<byte, short>(pcm.ToArray()).ToArray();
            Check(samples.Any(s => Math.Abs((int)s) > 1000), "silent " + path);
            Console.WriteLine($"PCM {path}: {samples.Length} samples, {samples.Length / 48000d:F6} s");
            return samples[Array.FindIndex(samples, s => s != 0)..];
        }
        var invitation = Read("Sounds/VerificationNeeded.m4a");
        var recordings = new Dictionary<(bool English, string Name), short[]>();
        foreach (var name in new[] { "Join", "Left", "Warning", "SecurityRestored" })
        {
            var cn = recordings[(false, name)] = Read($"Assets/Sounds/CN/{name}CN.mp3");
            var en = recordings[(true, name)] = Read($"Assets/Sounds/EN/{name}EN.mp3");
            Check(!cn.SequenceEqual(en), "identical languages for " + name);
        }
        var sounds = new RoomSounds();
        long now = 100;
        var mixer = new AudioService.Mixer(() => now);
        using var service = new AudioService(mixer);
        service.BeginEntry("a");
        var bytes = new byte[960];
        int acknowledgements = 0;
        long revision = 0, generation = 0;
        foreach (bool english in new[] { false, true, false, true })
        {
            foreach (bool? joined in new bool?[] { true, false, null })
            {
                var cue = sounds.CopyCue(joined, english);
                var target = joined.HasValue ? recordings[(english, joined.Value ? "Join" : "Left")] : invitation;
                var rendered = new byte[2 * target.Length];
                var done = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
                mixer.AddCue(cue, AudioMix.CueDeadline(now, cue.Length), done);
                mixer.Read(rendered);
                Check(done.Task.IsCompleted && MemoryMarshal.Cast<byte, short>(rendered).SequenceEqual(target),
                    $"incorrect room cue joined={joined}, English={english}");
                mixer.Read(bytes);
                Check(bytes.All(b => b == 0) && cue.All(s => s == 0), "replayed cue or retained buffer");
            }
            var expected = recordings[(english, "Warning")];
            var copy = sounds.CopySecurity(true, english);
            Check(copy.SequenceEqual(expected), "wrong language, duplicate warning or wiped master");
            var sent = now;
            var start = mixer.AddAlert(copy, 5, true);
            mixer.Read(Span<byte>.Empty);
            Check(!start.IsCompleted && !service.AlertsDone.IsCompleted, "ack on enqueue or empty read");
            if (revision == 0) now += 330; // An expired IPC wait must not cause a second local playback.
            var first = now;
            for (int i = 0; i < expected.Length; i += 480, now += 10)
            {
                if (i == 480)
                {
                    var until = now + 25000;
                    Check(service.Renew(Snapshot("a", "old", until, ++revision, ++generation)), "old lease");
                    short[] remote = [500, 500];
                    mixer.Add("peer", remote, until, "old");
                    Check(service.Renew(Snapshot("a", "new", until, ++revision, ++generation, "old", now + 1000, true))
                        && remote.All(s => s == 500) && service.PeerSpeaking("peer"), "continuous switch discarded active audio");
                    Check(service.Renew(Snapshot("a", "new", 0, ++revision, generation)) && remote.All(s => s == 0),
                        "grant gap retained audio");
                    Check(service.Renew(Snapshot("a", "new", until, ++revision, generation)), "same group");
                    short[] replaced = [550];
                    mixer.Add("peer", replaced, until, "new");
                    Check(service.Renew(Snapshot("a", "new", until, ++revision, generation, track: 2))
                        && replaced[0] == 0, "replaced track retained audio");
                    short[] revoked = [750];
                    mixer.Add("peer", revoked, until, "new");
                    Check(service.Renew(Snapshot("a", "new", 0, ++revision, generation, track: 2))
                        && revoked[0] == 0, "revocation retained audio");
                    service.StopCue();
                    service.RevokeCapture();
                    service.KeepAlerts(5);
                }
                if (i == 96000)
                {
                    Check(service.Renew(Snapshot("a", "new", now + 25000, ++revision, generation, track: 2)), "regrant");
                }
                mixer.Read(bytes);
                var n = Math.Min(480, expected.Length - i);
                Check(MemoryMarshal.Cast<byte, short>(bytes)[..n].SequenceEqual(expected.AsSpan(i, n)), $"truncated at {i}");
                if (i == 0)
                {
                    Check(start.IsCompletedSuccessfully && await start == "started", "no signal at first mix");
                    acknowledgements++;
                }
            }
            Check(copy.All(s => s == 0) && service.AlertsDone.IsCompleted && await start == "started",
                "warning cleanup changed the outcome");
            var restored = sounds.CopySecurity(false, english);
            var recovery = recordings[(english, "SecurityRestored")];
            Check(await mixer.AddAlert(restored, 5, false) == "", "acknowledged upgrade");
            var output = new byte[2 * recovery.Length];
            mixer.Read(output);
            Check(MemoryMarshal.Cast<byte, short>(output).SequenceEqual(recovery) && restored.All(s => s == 0) &&
                service.AlertsDone.IsCompleted, "wrong language, repeated or incomplete recovery");
            mixer.Read(bytes);
            Check(bytes.All(b => b == 0), "replayed the alert");
            Console.WriteLine($"PASS {(english ? "EN" : "CN")} #{acknowledgements} join, leave, invitation, " +
                $"warning first +{first - sent} ms, recovery, no replay");
        }

        var change = new SecurityChange("room", "s", "a", 5, 1, true);
        service.Listen = false;
        Check(await service.PlaySecurity(change, false) == "muted" && !service.Listen, "deafened before start");
        service.Listen = true;
        service.Master = 0;
        Check(await service.PlaySecurity(change, true) == "muted" && service.Master == 0, "zero gain");
        service.Master = 100;
        service.OutputId = "missing-device";
        Check(await service.PlaySecurity(change, true) == "unavailable", "no device");
        Check(await mixer.AddAlert([], 5, true) == "failed", "empty recording");
        foreach (string fault in new[] { "stop", "volume", "system", "output", "leave", "expiry", "roster", "failed" })
        {
            service.BeginEntry("a");
            var copy = sounds.CopySecurity(true, false);
            var pending = mixer.AddAlert(copy, 5, true);
            switch (fault)
            {
                case "stop": service.Listen = false; service.Listen = true; break;
                case "volume": service.Master = 0; service.Master = 100; break;
                case "system": mixer.SystemMuted(true); mixer.SystemMuted(false); break;
                case "output": service.StopOutput(); break;
                case "leave": service.BeginEntry("b"); break;
                case "expiry": now += 10000; break;
                case "roster": service.KeepAlerts(6); break;
                case "failed": mixer.Clear("failed"); break;
            }
            mixer.Read(bytes);
            var reason = fault switch { "stop" or "volume" or "system" => "muted",
                "expiry" or "failed" => "failed", _ => "unavailable" };
            Check(pending.IsCompleted && await pending == reason && bytes.All(b => b == 0) && copy.All(s => s == 0),
                "false start or late playback after " + fault);
        }
        Console.WriteLine("PASS deafen, zero gain, system mute, device loss, leave, expiry, stale roster, playback failure");
        mixer.AddCue([450], now + 1000);
        mixer.Read(bytes);
        Check(BitConverter.ToInt16(bytes) == 450, "ordinary cue missing");
        var one = mixer.AddAlert([500], 7, true);
        Check(await mixer.AddAlert([600], 7, false) == "", "recovery needs no ack");
        var two = mixer.AddAlert([700], 7, true);
        mixer.Read(bytes.AsSpan(0, 2));
        Check(await one == "started" && !two.IsCompleted && BitConverter.ToInt16(bytes) == 500, "wrong start");
        mixer.Read(bytes.AsSpan(0, 2));
        Check(!two.IsCompleted && BitConverter.ToInt16(bytes) == 600, "wrong recovery start");
        mixer.Read(bytes.AsSpan(0, 2));
        Check(await two == "started" && BitConverter.ToInt16(bytes) == 700, "second start lost");
        Console.WriteLine("PASS ordered distinct starts across a rapid downgrade, recovery and downgrade");
        var finished = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
        mixer.AddCue([900, 800], now + 800, finished);
        mixer.Read(bytes.AsSpan(0, 2));
        Check(BitConverter.ToInt16(bytes) == 900 && !finished.Task.IsCompleted, "invitation onset");
        var warning = sounds.CopySecurity(true, false);
        var interrupt = mixer.AddAlert(warning, 8, true);
        mixer.Read(new byte[warning.Length * 2]);
        now += (warning.Length + 47) / 48;
        Check(await interrupt == "started" && !finished.Task.IsCompleted, "alert failed to pause invitation");
        mixer.Read(bytes);
        Check(BitConverter.ToInt16(bytes) == 800 && finished.Task.IsCompleted, "invitation lost or repeated");
        Console.WriteLine("PASS an active invitation resumes once after a priority warning");
        Check(await mixer.AddAlert([500, 500], 9, false) == "", "unexpected upgrade receipt");
        mixer.Read(bytes.AsSpan(0, 2));
        var urgent = mixer.AddAlert([900], 9, true);
        mixer.Read(bytes.AsSpan(0, 2));
        Check(urgent.IsCompletedSuccessfully && await urgent == "started" && BitConverter.ToInt16(bytes) == 900,
            "recovery speech delayed or overlapped the next warning");
        mixer.Read(bytes);
        Check(bytes.All(b => b == 0), "stale recovery resumed");
    }
}
