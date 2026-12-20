using System.Text.Json;
using System.Text.Json.Nodes;
using System.Diagnostics;
using System.Threading.Channels;
using Chirp;

internal static class CaptureHandoffChecks
{
    internal const int PermitGapMs = 120;
    internal static JsonNode Snapshot(string entry, string group, long until, long revision,
        long generation = 1, string previous = "", long grace = 0, bool continuous = false,
        long track = 1, long? playback = null, string alias = "remote")
    {
        long cap = Math.Max(until, Math.Max(grace, playback ?? 0));
        return JsonNode.Parse(JsonSerializer.Serialize(new
        {
            entry, group, room = "test-room", scope = "site", rosterHash = "roster", formal = true,
            previousGroup = previous, ready = until > 0, mediaReady = until > 0, muted = false,
            listening = true, canPrepareMic = true, continuous, deliveryGeneration = generation,
            leaseRevision = revision, deadline = until, authorizationDeadline = cap, roundDeadline = cap,
            playbackDeadline = playback ?? until, previousPlaybackDeadline = grace,
            security = new { session = "session", entry, rosterRevision = 1, deadline = cap },
            peers = new object[]
            {
                new { id = entry, formal = true, confirmed = true, account = "me", device = "local",
                    alias = "local", fingerprint = "self", self = true, mic = until > 0 },
                new { id = "peer", formal = true, confirmed = true, account = "other", device = "remote",
                    alias, fingerprint = "other", trackGeneration = track, previousPlaybackDeadline = grace }
            }
        }))!;
    }
    internal static JsonNode Packet(JsonNode room, string source, int sequence, long timestamp, long until) =>
        new JsonObject
        {
            ["entry"] = room.Str("entry"), ["group"] = source, ["peer"] = "peer",
            ["deliveryGroup"] = room.Str("group"), ["deliveryGeneration"] = room.Num("deliveryGeneration"),
            ["leaseRevision"] = room.Num("leaseRevision"), ["deadline"] = until,
            ["rtpSequence"] = (long)sequence, ["rtpTimestamp"] = timestamp, ["trackGeneration"] = room["peers"]![1].Num("trackGeneration")
        };

    internal static void CheckFences()
    {
        foreach (var cause in new[] { "mute", "left", "suspend", "stopped" })
        {
            using var audio = new AudioService();
            audio.BeginEntry("self");
            var epoch = audio.CaptureEpoch;
            var old = Snapshot("self", "a", AudioService.Now + 3000, 1);
            var next = Snapshot("self", "b", AudioService.Now + 3000, 2, 2, "a", AudioService.Now + 600, true);
            audio.BeforeDispatch("room", old);
            if (audio.Permitted("self", "a") || audio.HasInput || !audio.ConfirmCapture(epoch, old))
                throw new InvalidOperationException("reader performed the first open or lost authorization");
            switch (cause)
            {
                case "mute": audio.RevokeCapture(); break;
                case "suspend": audio.Suspend(); break;
                default: audio.BeforeDispatch(cause, old); break;
            }
            audio.BeforeDispatch("room", next);
            audio.BeforeDispatch("room", old);
            if (audio.ConfirmCapture(epoch, next) || audio.ConfirmCapture(epoch, old) || audio.Permitted("self", "a") ||
                audio.Permitted("self", "b") || audio.HasInput || audio.CanTransmit("b"))
                throw new InvalidOperationException("late snapshot or RPC across " + cause);
            if (cause == "suspend")
            {
                audio.Resume();
                if (audio.Renew(old) || !audio.Renew(next) || audio.ConfirmCapture(epoch, next) || audio.HasInput)
                    throw new InvalidOperationException("suspended grant revived on resume");
            }
            if (cause == "mute" && (!audio.CanPlay("self", "b") || audio.Latest(old) != next))
                throw new InvalidOperationException("mute lost independent playback");
        }
        Console.WriteLine("PASS reader before dispatcher, no background open, delayed RPC and snapshot across four fences");
    }

    // Opt-in hardware check. Only group labels and timestamps enter the queue.
    internal static async Task Run()
    {
        using var audio = new AudioService();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(12));
        var frames = Channel.CreateUnbounded<(string Group, long At)>();
        var starts = 0;
        audio.CaptureInitialized += _ => Interlocked.Increment(ref starts);
        audio.Encoded += (group, _, _) => frames.Writer.TryWrite((group, Stopwatch.GetTimestamp()));
        audio.Failed += (_, error) => frames.Writer.TryComplete(new IOException(error));
        const string entry = "capture-test";
        string group = "two";
        audio.BeginEntry(entry);
        var epoch = audio.CaptureEpoch;
        var initial = Snapshot(entry, group, AudioService.Now + 3000, 1);
        if (!audio.Renew(initial) || !audio.ConfirmCapture(epoch, initial)) throw new InvalidOperationException("Initial grant");
        audio.StartCapture(group);

        for (var revision = 2; revision <= 6; revision++)
        {
            long lastOld = 0;
            for (var i = 0; i < 12; i++)
            {
                var frame = await frames.Reader.ReadAsync(timeout.Token);
                if (frame.Group != group) throw new InvalidOperationException("Unexpected capture generation");
                lastOld = frame.At;
            }
            var next = $"group-{revision}";
            if (revision == 4)
            {
                // A valid switch can arrive before the new send grant.
                if (!audio.Renew(Snapshot(entry, next, 0, 2 * revision - 1, revision, group, AudioService.Now + 1000)) ||
                    !audio.Capturing(next) || audio.Permitted(entry, next))
                    throw new InvalidOperationException("Receive-only handoff opened the sender or lost the recorder");
                await Task.Delay(PermitGapMs, timeout.Token);
                while (frames.Reader.TryRead(out var held))
                {
                    if (held.Group != group) throw new InvalidOperationException("Recorded in the permit gap");
                    lastOld = held.At;
                }
            }
            var nextView = Snapshot(entry, next, AudioService.Now + 3000, 2 * revision, revision,
                group, AudioService.Now + 1000, revision != 4);
            if (!audio.Renew(nextView) || !audio.ConfirmCapture(epoch, nextView) || !audio.Capturing(next))
                throw new InvalidOperationException("Recorder did not rebind to the prepared group");
            while (true)
            {
                var frame = await frames.Reader.ReadAsync(timeout.Token);
                if (frame.Group == group) { lastOld = frame.At; continue; }
                if (frame.Group != next) throw new InvalidOperationException("Unexpected capture generation");
                Console.WriteLine($"WASAPI old_to_new_ms={Stopwatch.GetElapsedTime(lastOld, frame.At).TotalMilliseconds:F1}");
                break;
            }
            group = next;
        }
        if (starts != 1) throw new InvalidOperationException($"Recorder initialized {starts} times");
        Console.WriteLine("PASS five hardware capture handoffs with one recorder initialization");
    }
}
