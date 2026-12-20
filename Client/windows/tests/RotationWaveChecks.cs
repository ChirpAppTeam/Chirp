using System.Text.Json.Nodes;
using static CaptureHandoffChecks;
using System.Runtime.InteropServices;
using Chirp;
using Concentus;
using Concentus.Enums;

internal static class RotationWaveChecks
{
    internal static void Run()
    {
        foreach (var phase in new[] { 0, 1 })
        {
            var stable = Render(false, phase);
            var changed = Render(true, phase);
            if (!stable.SequenceEqual(changed))
                throw new InvalidDataException("Synthetic playout differs across the switch");
            Console.WriteLine($"Wave phase_ms={phase * 10} changed_samples={stable.Zip(changed).Count(p => p.First != p.Second)}");
        }

        PlaybackLimits();
        var gate = new VoiceGate();
        var raw = new short[960];
        RoomCodec.Signal(raw, 960);
        gate.Process((short[])raw.Clone(), true, -45);
        var stableGate = (short[])raw.Clone();
        gate.Process(stableGate, true, -45);
        gate.Reset();
        gate.Process(raw, true, -45);
        var gain = Rms(raw.Take(240)) / Rms(stableGate.Take(240));
        if (!(gain > 0 && gain < 1) || !raw.AsSpan(240).SequenceEqual(stableGate.AsSpan(240)))
            throw new InvalidDataException("Unexpected voice gate ramp");
        Console.WriteLine($"PASS VoiceGate reset first_5ms_rms_ratio={gain:F4} remaining_15ms_identical=true");
    }

    private static void PlaybackLimits()
    {
        static void Check(bool ok, string reason)
        {
            if (!ok) throw new InvalidDataException(reason);
        }
        long now = 100;
        var mix = new AudioService.Mixer(() => now);
        using var audio = new AudioService(mix, () => { });
        audio.BeginEntry("me");
        var a = Snapshot("me", "a", 2000, 1);
        var b = Snapshot("me", "b", 3000, 2, 2, "a", 160, true);
        using var encoder = OpusCodecFactory.CreateEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        byte[] Encode(int position)
        {
            short[] signal = new short[960];
            RoomCodec.Signal(signal, position * signal.Length);
            var bytes = new byte[1070];
            return bytes[..encoder.Encode(signal, signal.Length, bytes, bytes.Length)];
        }
        bool Play(JsonNode room, string source, int seq, long timestamp, int n, long deadline = 250) =>
            audio.Play(Packet(room, source, seq, timestamp, deadline), Encode(n));
        short[] Pull(int length)
        {
            var samples = new short[length];
            mix.Read(MemoryMarshal.AsBytes(samples.AsSpan()));
            return samples;
        }
        Check(audio.Renew(a) && !Play(b, "b", 1, 960, 0), "early delivery before local installation");
        Check(Play(a, "a", 65534, uint.MaxValue - 1919, 1), "current source");
        audio.SetPeerVolume("peer", 85);
        Check(audio.Renew(b) && audio.PeerVolume("peer") == 85 && audio.PeerSpeaking("peer") &&
            Pull(480).Any(s => s != 0), "lost activity, volume or queued audio");
        Check(!Play(a, "a", 65535, uint.MaxValue - 959, 2) &&
            Play(b, "a", 65535, uint.MaxValue - 959, 2), "old delivery or valid late source");
        Check(!Play(b, "a", 65535, uint.MaxValue - 959, 3) && !Play(b, "b", 65534, 0, 3) &&
            !Play(b, "b", 0, uint.MaxValue - 1000, 3), "duplicate, sequence or timestamp rollback");
        Check(Play(b, "b", 0, 0, 3) && !Play(b, "a", 1, 960, 4), "wrap or predecessor after new audio");
        Check(audio.Play(Packet(b, "b", 1, 48000, 250), [0xf8, 0xff, 0xfe]) &&
            Play(b, "b", 2, 96000, 5), "DTX jump or recovery");
        now = 160;
        Check(Pull(2880).Any(s => s != 0) && Pull(480).All(s => s == 0), "old blocks outlived grace or new blocks lost");
        Check(!Play(b, "a", 3, 96960, 6) && !Play(b, "b", 3, 96960, 6, 160), "expired delivery");
        Check(Play(b, "b", 3, 96960, 6), "valid after rejected packet");
        var track = Snapshot("me", "b", 3000, 3, 2, "a", 1000, true, 2);
        Check(audio.Renew(track) && !audio.PeerSpeaking("peer") && Pull(480).All(s => s == 0) &&
            !Play(track, "a", 1, 960, 7) && !Play(b, "b", 4, 97920, 7) &&
            Play(track, "b", 1, 960, 7), "track change retained history or rejected reset sequence");
        audio.Listen = false;
        audio.Listen = true;
        Check(Pull(960).All(s => s == 0), "deafening replayed a block");
        audio.BeginEntry("me");
        now = 100;
        short[] old = [750, 750, 750];
        Check(audio.Renew(a), "first lease");
        mix.Add("peer", old, 240, "a");
        Check(audio.Renew(b) && Pull(1)[0] != 0, "lost partially played buffer");
        var renewal = Snapshot("me", "b", 3200, 3, 2, "a", 1000, true);
        Check(audio.Renew(renewal), "renew");
        now = 160;
        Check(Pull(2).All(s => s == 0) && old.All(s => s == 0) &&
            !Play(renewal, "a", 0, 0, 0), "renewal extended old reception");
        audio.BeginEntry("me");
        now = 100;
        var grace = Snapshot("me", "b", 0, 2, 2, "a", 200);
        grace["peers"]![1]!["previousPlaybackDeadline"] = 135L;
        Check(audio.Renew(a) && audio.Renew(grace) && !Play(grace, "b", 1, 960, 1) &&
            Play(grace, "a", 1, 960, 1) && Pull(480).Any(s => s != 0), "receive-only predecessor");
        now = 135;
        Check(Pull(480).All(s => s == 0) && !Play(grace, "a", 2, 1920, 2), "peer-specific deadline");
        audio.BeginEntry("me");
        now = 100;
        var add = Snapshot("me", "more", 2000, 2, 2, "a", 250);
        add["security"]!["rosterRevision"] = 2L;
        add["rosterHash"] = "larger";
        var extra = add["peers"]![1]!.DeepClone();
        foreach (var key in new[] { "id", "account", "device", "alias", "fingerprint" }) extra[key] = "other-member";
        extra["trackGeneration"] = 3L;
        add.List("peers").Add(extra);
        var newcomer = Packet(add, "a", 1, 960, 250);
        newcomer["peer"] = "other-member";
        newcomer["trackGeneration"] = 3L;
        Check(audio.Renew(a) && audio.Renew(add) && Play(add, "a", 1, 960, 1) &&
            !audio.Play(newcomer, Encode(2)), "addition granted old media to a new direction or lost the old pair");
        var remove = Snapshot("me", "less", 2000, 3, 3, "more", 250, true);
        remove["security"]!["rosterRevision"] = 3L;
        Check(audio.Renew(remove) && Pull(960).All(s => s == 0) && !Play(remove, "more", 2, 1920, 2),
            "withdrawal retained old audio");
        var valid = Packet(remove, "less", 2, 1920, 250);
        foreach (var field in new[] { "entry", "peer", "deliveryGroup", "deliveryGeneration", "leaseRevision", "trackGeneration" })
        {
            var wrong = valid.DeepClone();
            wrong.AsObject().Remove(field);
            Check(!audio.Play(wrong, Encode(2)), "accepted incomplete binding " + field);
        }
        Check(audio.Play(valid, Encode(2)), "invalid delivery advanced decoder order");
        Console.WriteLine("PASS addition limited to previous peers, removal without grace, invalid delivery never advances order");
        Console.WriteLine("PASS early and late delivery, old/new cutoff, per-peer grace, wrap, reordering, DTX, track change and deafen");
    }

    private static double Rms(IEnumerable<short> values) => Math.Sqrt(values.Average(x => (double)x * x));

    // One continuous encoder drives both the reference decoder and the
    // real Play and Read path. No repeated packet, PLC or artificial silence.
    private static short[] Render(bool rotate, int phase)
    {
        using var encoder = OpusCodecFactory.CreateEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        using var decoder = OpusCodecFactory.CreateDecoder(48000, 1);
        long now = AudioService.Now, cursor = 0;
        var mixer = new AudioService.Mixer(() => now);
        using var audio = new AudioService(mixer, () => { });
        audio.BeginEntry("local");
        var view = Snapshot("local", "a", now + 3000, 1);
        if (!audio.Renew(view)) throw new InvalidOperationException("Initial lease");
        var raw = new short[960];
        var packet = new byte[1070];
        var expected = new Queue<short[]>();
        void Feed()
        {
            RoomCodec.Signal(raw, cursor);
            cursor += raw.Length;
            int length = encoder.Encode(raw, raw.Length, packet, packet.Length);
            var tail = AudioService.DecodePacket(decoder, packet.AsSpan(0, length));
            if (tail.Length != 960 || Rms(tail) < 500) throw new InvalidDataException("Silent or incomplete input");
            expected.Enqueue(tail[..480]);
            expected.Enqueue(tail[480..]);
            if (!audio.Play(Packet(view, view.Str("group"), (int)(cursor / 960), cursor, now + 160), packet[..length]))
                throw new InvalidDataException("Lost an encoded frame");
        }

        Feed();
        var output = new short[480000];
        int missing = 0, longest = 0, zeros = 0, step = 0;
        for (int block = -50 - phase; block < 1000; ++block, now += 10)
        {
            if (block % 100 == 0)
            {
                string group = rotate && block >= 500 ? "b" : "a";
                view = Snapshot("local", group, now + 3000, 2 + block / 100, group == "a" ? 1 : 2,
                    group == "a" ? "" : "a", group == "b" ? now + 800 : 0, group == "b");
                if (!audio.Renew(view)) throw new InvalidOperationException("Renewal rejected");
            }
            if ((block + phase) % 2 == 0) Feed();
            Span<short> pull = block < 0 ? new short[480] : output.AsSpan(block * 480, 480);
            mixer.Read(MemoryMarshal.AsBytes(pull));
            if (expected.TryDequeue(out var reference))
            {
                if (!pull.SequenceEqual(reference)) throw new InvalidDataException("Unexpected mix or dropped PCM");
            }
            else
            {
                if (pull.ContainsAnyExcept((short)0)) throw new InvalidDataException("Nonempty underrun");
                missing += pull.Length;
            }
        }
        for (int i = 0; i < output.Length; ++i)
        {
            zeros = output[i] == 0 ? zeros + 1 : 0;
            longest = Math.Max(longest, zeros);
            if (Math.Abs(i - 240000) <= 960) step = Math.Max(step, Math.Abs(output[i] - output[i - 1]));
        }
        if (expected.Count != 2 + phase || missing != 0 || longest >= 480)
            throw new InvalidDataException("Unstable waveform reference");
        Console.WriteLine($"PASS wave rotate={rotate} phase_ms={phase * 10} frames={cursor / 960} plc=0 underflow={missing} longest_zero={longest} max_step={step} rms={Rms(output):F1}");
        return output;
    }
}
