#if ROOM_PROBE
using System.Diagnostics;
using System.IO.Pipes;
using System.Runtime.InteropServices;
using System.Text.Json.Nodes;
using NAudio.CoreAudioApi;
using static CaptureHandoffChecks;

namespace Chirp;

// Compiled only with the temporary sources in Test-RoomAudio.ps1.
internal sealed partial class AudioService
{
    private bool synthetic;
    internal int ProcessorResets, GateResets, RemoteClears, DecoderDrops;
    internal int Partial => filled;
    internal int Lookahead => encoder!.Lookahead;
    internal bool Redundant => encoder!.UseInbandFEC || encoder.PacketLossPercent != 0;
    internal void EnableRedundancy() { encoder!.UseInbandFEC = true; encoder.PacketLossPercent = 10; }
    internal JsonNode StreamView => installed!.View;
    internal bool Apply(JsonNode view) => Renew(view) && ConfirmCapture(CaptureEpoch, view);
    internal int ZeroSamples => frame.Count(s => s == 0);

    internal void StartSynthetic()
    {
        if (input != null || synthetic) throw new InvalidOperationException();
        synthetic = true;
        BeginEntry("test");
        if (!Apply(Snapshot("test", "a", Now + 3000, 1))) throw new InvalidOperationException();
        captureGroup = group;
        ResetCaptureProcessors(false);
        ProcessorResets = GateResets = RemoteClears = DecoderDrops = 0;
    }

    internal void Feed(ReadOnlySpan<short> pcm, long? timestamp = null, AudioClientBufferFlags flags = 0)
    {
        // No physical owner or device. The timestamp uses the same 100 ns
        // units as captureAfterQpc. AudioService performs the actual checks.
        if (!synthetic || input != null) throw new InvalidOperationException();
        Capture(input!, MemoryMarshal.AsBytes(pcm), flags, timestamp ?? Stopwatch.GetElapsedTime(0).Ticks);
        if (inputFaulted) throw new InvalidOperationException("Synthetic capture failed");
    }
}

internal static class RoomAudioProbe
{
    internal static readonly List<double> Encoded = [], Serialized = [], Written = [];
    private static readonly List<int> drops = [];
    private static readonly List<long> attempts = [];
    internal static long Start() => Stopwatch.GetTimestamp();
    internal static double Elapsed(long begin) => (Stopwatch.GetTimestamp() - begin) * 1e6 / Stopwatch.Frequency;
    internal static bool Acquire(SemaphoreSlim writer)
    {
        attempts.Add(Start());
        if (writer.Wait(0)) return true;
        drops.Add(attempts.Count - 1);
        return false;
    }

    private static void Check(bool valid, string error)
    {
        if (!valid) throw new InvalidDataException(error);
    }

    // Feed 10 ms blocks with an absolute cursor. Inject a switch at a
    // half-frame, optionally holding the grant and replaying one stale block.
    private static void Handoff(bool rotate, bool gap, bool stale = false)
    {
        using var audio = new AudioService(new AudioService.Mixer(), () => { }) { Activation = true };
        audio.StartSynthetic();
        var block = new short[480];
        long cursor = 0;
        var frames = new List<(string Group, long End)>();
        audio.Encoded += (group, packet, _) =>
        {
            frames.Add((group, cursor));
            Check(audio.Play(Packet(audio.StreamView, group, frames.Count, cursor, AudioService.Now + 160), packet),
                "loopback delivery");
        };
        void Next(long? stamp = null)
        {
            RoomCodec.Signal(block, cursor);
            cursor += block.Length;
            audio.Feed(block, stamp);
        }
        for (int i = 0; i < 25; ++i) Next();
        Check(frames.Count == 12 && audio.Partial == 480, "Missing old half-frame");
        long old = frames[^1].End;
        string target = rotate ? "b" : "a";
        var until = AudioService.Now + 3000;
        if (gap)
        {
            Check(audio.Renew(Snapshot("test", target, 0, 2, 2, "a", AudioService.Now + 1000)) &&
                !audio.Permitted("test", target) && !audio.CanPlay("test", target), "Receive-only handoff");
            for (int i = 0; i < CaptureHandoffChecks.PermitGapMs / 10; ++i) Next();
            Check(frames.Count == 12 && audio.Partial == 0, "Encoded during grant gap");
        }
        var next = Snapshot("test", target, until, 3, rotate ? 2 : 1, rotate ? "a" : "",
            AudioService.Now + 1000, rotate && !gap);
        Check(audio.Renew(next) && audio.Permitted("test", target) != gap, "Wrong authorization before UI");
        Check(audio.ConfirmCapture(audio.CaptureEpoch, next), "Grant rejected");
        int discarded = 480 - audio.Partial;
        Check(!audio.Renew(Snapshot("test", "a", until, 1)) && audio.Permitted("test", target), "Stale snapshot revived");
        if (stale)
        {
            Next(1);
            Check(audio.Partial == 0 && frames.Count == 12, "Stale capture accepted");
        }
        for (int i = 0; i < 4; ++i) Next();
        Check(frames.Count >= 13 && frames.Skip(12).All(f => f.Group == target), "Wrong capture group");
        long boundary = frames[12].End - old;
        Console.WriteLine($"PASS simulated rotate={rotate} permit_gap_ms={(gap ? CaptureHandoffChecks.PermitGapMs : 0)} " +
            $"rejected_stale_blocks={(stale ? 1 : 0)} old_to_new_samples={boundary} partial_lost={discarded} " +
            $"processor_resets={audio.ProcessorResets} gate_resets={audio.GateResets} clears={audio.RemoteClears} decoder_drops={audio.DecoderDrops}");
        Check(audio.Lookahead is > 0 and < 960 && !audio.Redundant, "unproven encoder delay or redundancy");
        Console.WriteLine($"lookahead={audio.Lookahead} fec={audio.Redundant}");
        if (!gap) Check(boundary == 960 && discarded == 0 && frames.Count == 14 && audio.ProcessorResets == 0 &&
            audio.GateResets == 0 && audio.DecoderDrops == 0 && audio.RemoteClears == 0, "Unstable handoff");
        else Check(discarded == 480 && boundary == (stale ? 7680 : 7200) &&
            audio.ProcessorResets == 1 && audio.DecoderDrops == 1, "gap history not retired");
        audio.RevokeCapture();
        int count = frames.Count;
        Next(); Next();
        Check(frames.Count == count, "Callback after mute");
    }

    private static string Distribution(List<double> values, bool acceptedOnly)
    {
        int index = acceptedOnly ? 250 - drops.Count(n => n < 250) : 250;
        string atSwitch = acceptedOnly && drops.Contains(250) ? "dropped" : values[index].ToString("F2");
        var warm = values.Skip(1).Order().ToArray();
        double P(double p) => warm[(int)Math.Ceiling(warm.Length * p) - 1];
        return $"first={values[0]:F2} switch={atSwitch} " +
            $"warm_n={warm.Length} p50={P(.50):F2} p95={P(.95):F2} max={P(1):F2}";
    }

    private static void EmptyCaptureCallbacks()
    {
        using var audio = new AudioService { Preset = AudioService.SystemCommunicationsPreset };
        audio.StartSynthetic();
        var block = new short[480];
        int emitted = 0;
        audio.Encoded += (_, _, _) => ++emitted;
        // A WASAPI read can end with an empty, unflagged callback after each 10 ms packet.
        for (int i = 0; i < 100; i++)
        {
            RoomCodec.Signal(block, i * block.Length);
            audio.Feed(block);
            audio.Feed([], 0);
        }
        Check(emitted == 50 && audio.Partial == 0 && audio.Speaking &&
            audio.ProcessorResets == 0 && audio.GateResets == 0,
            $"Empty callbacks interrupted capture: frames={emitted}, resets={audio.ProcessorResets}, level={audio.Level}");
        Console.WriteLine($"PASS interleaved empty callbacks frames={emitted} resets={audio.ProcessorResets}");
    }

    private static void Discontinuity()
    {
        using var audio = new AudioService { Preset = AudioService.SystemCommunicationsPreset };
        audio.StartSynthetic();
        var block = new short[480];
        Array.Fill(block, (short)1000);
        int emitted = 0;
        audio.Encoded += (_, _, _) => ++emitted;
        audio.Feed(block);
        audio.Feed(block, flags: AudioClientBufferFlags.DataDiscontinuity);
        Check(emitted == 0 && audio.Partial == 480, "Joined across a capture discontinuity");
        audio.Feed(block, flags: AudioClientBufferFlags.Silent);
        Check(emitted == 0 && audio.ZeroSamples == 960 && audio.Partial == 480, "Silent flag retained previous PCM");
        audio.Feed(block, flags: AudioClientBufferFlags.Silent);
        Check(emitted == 1 && audio.ZeroSamples == 960, "Silent flag did not zero the marked samples");
        Console.WriteLine($"PASS simulated discontinuity discarded=480 silent_flag_zeros={audio.ZeroSamples}");
    }

    private static void Isolation()
    {
        var signal = new short[960];
        RoomCodec.Signal(signal, 1000);
        foreach (var cause in new[] { "fingerprint", "alias", "roster", "recovery", "redundancy", "generation",
            "timestamp", "zero timestamp", "empty timestamp error", "late" })
        {
            using var audio = new AudioService { Preset = AudioService.SystemCommunicationsPreset };
            audio.StartSynthetic();
            audio.Feed(signal);
            audio.Feed(signal.AsSpan(0, 480));
            Check(audio.Partial == 480, "missing partial");
            var prior = Stopwatch.GetElapsedTime(0).Ticks;
            var next = Snapshot("test", "b", AudioService.Now + 3000, 2, 2, "a", AudioService.Now + 500, true);
            var packets = new List<byte[]>();
            audio.Encoded += (group, packet, _) =>
            {
                Check(group == "b", "old capture relabeled");
                packets.Add(packet);
            };
            switch (cause)
            {
                case "fingerprint": case "alias": next["peers"]![1]![cause] = "changed"; break;
                case "roster": next["rosterHash"] = "changed"; break;
                case "recovery": next["continuous"] = false; break;
                case "redundancy": audio.EnableRedundancy(); Check(audio.Redundant, "FEC injection"); break;
                case "generation":
                    next["deliveryGeneration"] = 4L;
                    Check(audio.Renew(next) && !audio.Permitted("test", "b") && audio.Partial == 0,
                        "skipped generation reused media");
                    audio.Feed(signal);
                    Check(packets.Count == 0, "callback crossed abandoned recorder");
                    continue;
                case "timestamp": audio.Feed(signal, flags: AudioClientBufferFlags.TimestampError); break;
                case "zero timestamp": audio.Feed(signal, 0); break;
                case "empty timestamp error": audio.Feed([], 0, AudioClientBufferFlags.TimestampError); break;
                case "late":
                    Thread.Sleep(24);
                    Check(audio.Renew(next), "late handoff");
                    audio.Feed(signal.AsSpan(0, 480), prior);
                    Check(packets.Count == 0 && audio.Partial == 0, "completed old packet sent under new group");
                    break;
            }
            Check(audio.Apply(next) && audio.Partial == 0 && !audio.Redundant && audio.ProcessorResets > 0,
                "history retained after " + cause);
            audio.Feed(new short[960]);
            using var decoder = Concentus.OpusCodecFactory.CreateDecoder(48000, 1);
            var pcm = AudioService.DecodePacket(decoder, packets.Single());
            Check(pcm.Length == 960 && pcm.All(s => Math.Abs((int)s) < 8), "lookahead leaked after " + cause);
        }
        Console.WriteLine("PASS rebuilt codec, no residual speech after identity/alias/roster, recovery, FEC, skipped round, timestamp error or delayed callback");
    }

    private static void ContinuousCapture()
    {
        short[] Render(bool rotate)
        {
            var mix = new AudioService.Mixer();
            using var audio = new AudioService(mix, () => { }) { Preset = AudioService.SystemCommunicationsPreset, Activation = true };
            audio.StartSynthetic();
            int frames = 0;
            audio.Encoded += (group, bytes, _) =>
            {
                ++frames;
                Check(group == (rotate && frames > 250 ? "b" : "a") &&
                    audio.Play(Packet(audio.StreamView, group, frames, frames * 960, AudioService.Now + 160), bytes),
                    "missing, duplicate or wrong generation capture");
            };
            short[] input = new short[480], output = new short[480000];
            for (int i = 0; i <= 1000; i++)
            {
                if (i == 501)
                {
                    var next = Snapshot("test", rotate ? "b" : "a", AudioService.Now + 3000, 2, rotate ? 2 : 1,
                        rotate ? "a" : "", AudioService.Now + 500, rotate);
                    audio.BeforeDispatch("room", next);
                }
                RoomCodec.Signal(input, i * 480);
                audio.Feed(input);
                if (i != 0) mix.Read(MemoryMarshal.AsBytes(output.AsSpan((i - 1) * 480, 480)));
            }
            Check(frames == 500 && audio.Partial == 480 && audio.ProcessorResets == 0 && audio.GateResets == 0 &&
                audio.DecoderDrops == 0 && audio.RemoteClears == 0, "continuous sample path reset");
            return output;
        }
        var reference = Render(false);
        var changed = Render(true);
        Check(reference.SequenceEqual(changed) && Enumerable.Range(0, 1000).All(i =>
            changed.AsSpan(i * 480, 480).ContainsAnyExcept((short)0)), "changed samples or underflow");
        Console.WriteLine("PASS capture-to-mix frames=500 samples=480000 changed=0 lost=0 empty_pulls=0 resets=0 plc=0");
    }

    private static async Task Pipe()
    {
        using var audio = new AudioService { Preset = AudioService.SystemCommunicationsPreset };
        audio.StartSynthetic();
        var name = $"chirp-test-{Guid.NewGuid():N}";
        using var output = new NamedPipeServerStream(name, PipeDirection.Out, 1, PipeTransmissionMode.Byte,
            PipeOptions.Asynchronous | PipeOptions.CurrentUserOnly);
        using var input = new NamedPipeClientStream(".", name, PipeDirection.In, PipeOptions.Asynchronous);
        var connected = output.WaitForConnectionAsync();
        await input.ConnectAsync(3000);
        await connected;
        var drain = input.CopyToAsync(Stream.Null);
        var pipe = new ControlPipe(output, _ => false);
        audio.Encoded += pipe.Voice;
        Encoded.Clear();
        var pcm = new short[960];
        var pace = Stopwatch.StartNew();
        for (int n = 0; n < 500; ++n)
        {
            var wait = TimeSpan.FromMilliseconds(n * 20) - pace.Elapsed;
            if (wait > TimeSpan.Zero) await Task.Delay(wait);
            if (n % 50 == 0)
                Check(audio.Renew(Snapshot("test", n < 250 ? "a" : "b", AudioService.Now + 3000, 2 + n / 50,
                    n < 250 ? 1 : 2, n < 250 ? "" : "a", AudioService.Now + 1000, n >= 250)),
                    "Rejected callback renewal");
            RoomCodec.Signal(pcm, n * 960);
            audio.Feed(pcm);
        }
        await pipe.CloseInput();
        await drain.WaitAsync(TimeSpan.FromSeconds(3));
        Check(Encoded.Count == 500 && attempts.Count == 500 && Serialized.Count + drops.Count == 500 && Written.Count == Serialized.Count,
            "Unaccounted callback or write");
        Console.WriteLine($"PASS software pipe frequency_hz={Stopwatch.Frequency} drops={drops.Count}/500");
        foreach (int n in drops)
            Console.WriteLine($"busy frame={n} previous_attempt_ms={Stopwatch.GetElapsedTime(attempts[n - 1], attempts[n]).TotalMilliseconds:F3}");
        Console.WriteLine($"Encoded_us {Distribution(Encoded, false)}");
        Console.WriteLine($"JSON_us {Distribution(Serialized, true)}");
        Console.WriteLine($"WriteFlush_us {Distribution(Written, true)}");

        // Hold the writer with a control request, not a second voice frame.
        using var held = new BehaviorChecks.HeldStream();
        var blocked = new ControlPipe(held, action => { action(); return true; });
        var command = blocked.Send("state");
        audio.Encoded -= pipe.Voice;
        audio.Encoded += blocked.Voice;
        int before = drops.Count;
        audio.Feed(pcm);
        held.Ready.SetResult();
        await held.Flushed.Task.WaitAsync(TimeSpan.FromSeconds(2));
        blocked.Reply(JsonNode.Parse("""{"id":1}""")!);
        await command;
        await blocked.CloseInput();
        Check(drops.Count == before + 1 && JsonNode.Parse(held.ToArray()).Str("op") == "state", "Expected one busy drop");
        Console.WriteLine("PASS forced control contention drops=1/1");
    }

    internal static async Task Run()
    {
        EmptyCaptureCallbacks();
        Handoff(false, false);
        Handoff(true, false);
        Handoff(true, true);
        Handoff(true, true, stale: true);
        Discontinuity();
        Isolation();
        ContinuousCapture();
        await Pipe();
    }
}
#endif
