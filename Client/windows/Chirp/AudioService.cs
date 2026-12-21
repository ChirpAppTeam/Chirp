using System.Runtime.InteropServices;
using Concentus;
using Concentus.Enums;
using Concentus.Structs;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using Windows.Devices.Enumeration;

namespace Chirp;

internal sealed partial class AudioService : IDisposable
{
    [DllImport("api-ms-win-core-realtime-l1-1-1.dll")] private static extern void QueryInterruptTimePrecise(out ulong time);
    [DllImport("Chirp.RNNoise.dll", CallingConvention = CallingConvention.Cdecl)] private static extern IntPtr rnnoise_create(IntPtr model);
    [DllImport("Chirp.RNNoise.dll", CallingConvention = CallingConvention.Cdecl)] private static extern void rnnoise_destroy(IntPtr state);
    [DllImport("Chirp.RNNoise.dll", CallingConvention = CallingConvention.Cdecl)] private static extern float rnnoise_process_frame(IntPtr state, [Out] float[] output, float[] input);
    [DllImport("chirp_windows_audio.dll", CallingConvention = CallingConvention.Cdecl)] private static extern IntPtr chirp_aec_new();
    [DllImport("chirp_windows_audio.dll", CallingConvention = CallingConvention.Cdecl)]
    [return: MarshalAs(UnmanagedType.I1)]
    private static extern bool chirp_aec_set_max_gain(IntPtr state, int limitDb);
    [DllImport("chirp_windows_audio.dll", CallingConvention = CallingConvention.Cdecl)]
    [return: MarshalAs(UnmanagedType.I1)]
    private static extern bool chirp_aec_frame(IntPtr state, short[] render, short[] microphone, [Out] short[] output, int delayMs);
    [DllImport("chirp_windows_audio.dll", CallingConvention = CallingConvention.Cdecl)] private static extern void chirp_aec_free(IntPtr state);
    internal static long Now { get { QueryInterruptTimePrecise(out var time); return (long)(time / 10000); } }
    private static readonly WaveFormat Format = RoomSounds.Format;
    internal sealed record Endpoint(string Id, string Name);
    private readonly object sync = new();
    private readonly Mixer mixer;
    private readonly RoomSounds sounds = new();
    internal AudioService() : this(new Mixer()) { }
    internal AudioService(Mixer mixer, Action? prepareOutput = null)
    {
        this.mixer = mixer;
        this.prepareOutput = prepareOutput ?? EnsureOutput;
    }
    private readonly Action prepareOutput;
    private readonly Dictionary<string, IOpusDecoder> decoders = new();
    private readonly short[] frame = new short[960];
    private readonly byte[] compressed = new byte[1070];
    private readonly float[] noiseIn = new float[480], noiseOut = new float[480];
    private readonly short[] speaker = new short[480], microphone = new short[480], processed = new short[480];
    private IOpusEncoder? encoder;
    private WasapiRecorder? input;
    private WasapiPlayer? output;
    private MMDevice? captureDevice, renderDevice;
    private IntPtr noise, echo;
    private readonly VoiceGate gate = new();
    private int filled;
    private long lease, captureVersion, testUntil;
    private string entry = "", group = "", captureGroup = "";
    private long captureAfterQpc, groupAfterQpc, lastPacketQpc;
    private int lookahead, capturePreset;
    private string captureRoute = "";
    private bool silentInput;
    private static long CaptureTime => System.Diagnostics.Stopwatch.GetElapsedTime(0).Ticks;
    private MicrophoneClip? test;
    private bool testing, inputFaulted;
    private Guid? testOwner;
    internal event Action<string, byte[], byte>? Encoded;
    internal event Action<long, string>? Failed;
    internal event Action<string>? OutputFailed;
    internal event Action<bool>? CaptureInitialized;
    internal string InputId { get; set; } = "";
    internal string OutputId { get; set; } = "";
    // These IDs are also used by saved preferences and the voice processing picker.
    internal const int SystemCommunicationsPreset = 1;
    internal const int SoftwarePreset = 2;
    internal const int DefaultPreset = SoftwarePreset;
    internal const int MaximumAdaptiveGainDb = 50;
    internal int AdaptiveGainDb { get; private set; } = MaximumAdaptiveGainDb;
    internal int Preset
    {
        get;
        set => field = value is 0 or SystemCommunicationsPreset or SoftwarePreset ? value : DefaultPreset;
    } = DefaultPreset;
    internal bool Denoise => Preset != SystemCommunicationsPreset;
    internal bool Communications => Preset != SoftwarePreset;
    private int observedPreset = -1;
    internal bool ProcessingConfirmed { get { lock (sync) return input != null && observedPreset == Preset; } }
    internal volatile bool Activation = false;
    internal volatile int Threshold = -45;
    internal volatile int InputGain = 100;
    internal int Master { get => mixer.Master; set => mixer.Master = value; }
    internal bool Listen
    {
        get => mixer.Listen;
        set
        {
            lock (sync)
            {
                mixer.Listen = value;
                if (!value) ClearReception();
            }
        }
    }
    internal double Level { get { lock (sync) return gate.Level; } }
    internal bool PeerSpeaking(string peer) => mixer.Speaking(peer);
    internal int RestoreVolume(string peer) => mixer.RestoreVolume(peer);
    internal bool Speaking { get { lock (sync) return Activation ? gate.Open : gate.Level >= -45; } }
    internal double PeerVolume(string peer) => mixer.GetVolume(peer);
    internal void SetPeerVolume(string peer, double volume) => mixer.Volume(peer, (int)volume);
    internal static List<Endpoint> Endpoints(bool capture)
    {
        using var all = new MMDeviceEnumerator();
        return all.EnumerateAudioEndPoints(capture ? DataFlow.Capture : DataFlow.Render, DeviceState.Active)
            .Select(d => { using (d) return new Endpoint(d.ID, d.FriendlyName); }).ToList();
    }
    private static MMDevice Device(bool capture, string id)
    {
        using var all = new MMDeviceEnumerator();
        if (!string.IsNullOrEmpty(id)) return all.GetDevice(id);
        // Requesting the communications render endpoint can duck other apps even for a media stream.
        return capture
            ? all.GetDefaultAudioEndpoint(DataFlow.Capture, Role.Communications)
            : all.GetDefaultAudioEndpoint(DataFlow.Render, Role.Multimedia);
    }
    internal static string ActiveId(bool capture, string id)
    {
        try { using var device = Device(capture, id); return device.State == DeviceState.Active ? device.ID : ""; }
        catch (Exception e) when (e is COMException or UnauthorizedAccessException or InvalidOperationException) { return ""; }
    }
    internal void SetAdaptiveGain(int value)
    {
        value = Math.Clamp(value, 0, MaximumAdaptiveGainDb);
        lock (sync)
        {
            if (AdaptiveGainDb == value) return;
            if (echo != IntPtr.Zero)
            {
                if (!chirp_aec_set_max_gain(echo, value)) throw new IOException("AUDIO_PROCESSING_FAILED");
                observedPreset = -1;
            }
            AdaptiveGainDb = value;
        }
    }
    private IntPtr CreateEchoProcessor()
    {
        var processor = chirp_aec_new();
        if (processor == IntPtr.Zero) throw new IOException("AEC_UNAVAILABLE");
        try
        {
            if (!chirp_aec_set_max_gain(processor, AdaptiveGainDb)) throw new IOException("AUDIO_PROCESSING_FAILED");
            return processor;
        }
        catch { chirp_aec_free(processor); throw; }
    }
    internal void ValidateProcessing(bool communications, bool denoise)
    {
        if (!communications)
        {
            var processor = CreateEchoProcessor();
            chirp_aec_free(processor);
        }
        if (denoise)
        {
            var processor = rnnoise_create(IntPtr.Zero);
            if (processor == IntPtr.Zero) throw new IOException("RNNOISE_UNAVAILABLE");
            rnnoise_destroy(processor);
        }
    }
    internal bool InputAvailable(string expected)
    {
        try
        {
            var access = DeviceAccessInformation.CreateFromDeviceClass(DeviceClass.AudioCapture).CurrentStatus;
            return access is DeviceAccessStatus.Allowed or DeviceAccessStatus.Unspecified &&
                expected != "" && ActiveId(true, InputId) == expected;
        }
        catch (Exception) { return false; }
    }
    internal bool InputFaulted { get { lock (sync) return inputFaulted; } }
    internal bool Capturing(string id) { lock (sync) return input is not null && !testing && !inputFaulted && captureGroup == id; }
    internal bool Live(string identity)
    {
        lock (sync) return identity == entry && CanTransmit(group);
    }
    internal bool CanTransmit(string id)
    {
        lock (sync) return input != null && !testing && !inputFaulted && entry != "" &&
            id != "" && id == captureGroup && id == group && Now < lease;
    }
    internal bool GateOpen { get { lock (sync) return gate.Open; } }
    internal bool HasInput { get { lock (sync) return input is not null; } }
    internal bool IsCurrentInput(long version) { lock (sync) return input is not null && captureVersion == version; }
    internal bool HasOutput { get { lock (sync) return output is not null; } }
    internal bool Playing { get { lock (sync) return output?.PlaybackState == PlaybackState.Playing; } }
    internal void OpenOutput() { lock (sync) EnsureOutput(); }
    internal Task PlayCue(bool? joined, bool english)
    {
        lock (sync)
        {
            if (entry.Length == 0 || !Listen || Master == 0) return Task.CompletedTask;
            var samples = sounds.CopyCue(joined, english);
            if (samples.Length == 0) return Task.CompletedTask;
            EnsureOutput();
            var finished = new TaskCompletionSource(TaskCreationOptions.RunContinuationsAsynchronously);
            mixer.AddCue(samples, AudioMix.CueDeadline(Now, samples.Length), finished);
            return finished.Task;
        }
    }
    internal void StopCue() => mixer.ClearCues();
    internal Task AlertsDone => mixer.AlertsDone;
    internal void KeepAlerts(long revision) => mixer.KeepAlerts(revision);
    internal Task<string> PlaySecurity(SecurityChange change, bool english)
    {
        lock (sync)
        {
            if (entry == "" || change.Entry != entry) return Task.FromResult("unavailable");
            if (!Listen || Master == 0) return Task.FromResult("muted");
            try
            {
                if (renderDevice != null ? renderDevice.State != DeviceState.Active : ActiveId(false, OutputId) == "")
                    return Task.FromResult("unavailable");
                EnsureOutput();
                if (!Playing) return Task.FromResult("failed");
                return mixer.AddAlert(sounds.CopySecurity(change.Warning, english), change.Revision, change.Warning);
            }
            catch (Exception) { return Task.FromResult("failed"); }
        }
    }
    internal bool TestBusy { get { lock (sync) return testOwner is not null; } }
    internal bool OwnsTest(Guid owner) { lock (sync) return testOwner == owner; }
    internal bool IsTesting(Guid owner) { lock (sync) return testOwner == owner && testing; }
    internal long TestRemaining(Guid owner)
    {
        lock (sync) return testOwner == owner && testing ? Math.Max(0, testUntil - Now) : 0;
    }
    internal bool HasClip(Guid owner) { lock (sync) return testOwner == owner && testing && test?.Count > 0; }
    internal void UpdateTest(Guid owner)
    {
        if (OwnsTest(owner) && (IsTesting(owner) ? Now >= testUntil : !mixer.HasLocalPlayback)) CancelTest();
    }
    internal void StartCapture(string id, string? expected = null) => StartInput(id, false, expected);
    private void StartInput(string id, bool probe, string? expected = null)
    {
        lock (sync)
            if (!probe && (id == "" || id != group || Now >= lease)) return;
        StopCapture(reportFailure: !probe);
        try
        {
            lock (sync)
            {
                // A lease can be withdrawn between the UI's ready check and opening the device.
                if (!probe && (id.Length == 0 || group != id || Now >= lease)) return;
                captureGroup = id; testing = probe;
                if (probe) { test = new MicrophoneClip(); testUntil = Now + 10_000; }
                ResetCaptureProcessors(probe);
                captureAfterQpc = groupAfterQpc = CaptureTime;
                captureDevice = Device(true, InputId);
                if (expected != null && captureDevice.ID != expected) throw new IOException("AUDIO_INPUT_FAILED");
                var builder = new WasapiRecorderBuilder().WithDevice(captureDevice).WithSharedMode().WithEventSync().WithBufferLength(20).WithFormat(Format);
                if (Communications) builder.WithCommunicationsMode(); else builder.WithRawMode();
                input = builder.Build();
                var owner = input;
                input.DataAvailable += (buffer, flags, position, timestamp) => Capture(owner, buffer, flags, (long)timestamp);
                input.RecordingStopped += (_, args) => InputFailed(owner, args.Exception?.Message ?? "AUDIO_INPUT_FAILED");
            }
            if (!probe && !Permitted(entry, id)) { PauseCapture(); return; }
            input.StartRecording();
            if (InputFaulted || expected != null && !InputAvailable(expected)) throw new IOException("AUDIO_INPUT_FAILED");
            if (!probe && !Permitted(entry, id)) { PauseCapture(); return; }
            CaptureInitialized?.Invoke(Denoise);
        }
        catch { StopCapture(); throw; }
    }
    // AEC, denoiser and encoder retain samples from preceding frames.
    private void ResetCaptureProcessors(bool probe)
    {
        DiscardCapture();
        if (!Communications)
        {
            echo = CreateEchoProcessor();
            mixer.EnableReference(true);
        }
        if (Denoise)
        {
            noise = rnnoise_create(IntPtr.Zero);
            if (noise == IntPtr.Zero) throw new IOException("RNNOISE_UNAVAILABLE");
        }
        if (probe) return;
        encoder = OpusCodecFactory.CreateEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
        encoder.UseInbandFEC = false;
        encoder.PacketLossPercent = 0;
        lookahead = encoder.Lookahead;
        capturePreset = Preset;
        captureRoute = InputId;
    }

    // All codec input since construction, including lookahead and the
    // unfinished frame, belongs to this uninterrupted admission and route.
    // No packet redundancy may be carried across the boundary.
    private bool CanCarryCapture() => encoder != null && lookahead is >= 0 and < 960 &&
        encoder.Lookahead == lookahead && !encoder.UseInbandFEC && encoder.PacketLossPercent == 0 &&
        capturePreset == Preset && captureRoute == InputId;

    private void DiscardCapture()
    {
        observedPreset = -1;
        filled = lookahead = 0;
        lastPacketQpc = 0;
        silentInput = false;
        gate.Reset();
        Array.Clear(frame);
        Array.Clear(noiseIn); Array.Clear(noiseOut); Array.Clear(compressed);
        Array.Clear(speaker); Array.Clear(microphone); Array.Clear(processed);
        mixer.EnableReference(false);
        if (echo != IntPtr.Zero) { chirp_aec_free(echo); echo = IntPtr.Zero; }
        encoder?.Dispose(); encoder = null;
        if (noise != IntPtr.Zero) { rnnoise_destroy(noise); noise = IntPtr.Zero; }
    }
    private void Capture(WasapiRecorder sender, ReadOnlySpan<byte> buffer, AudioClientBufferFlags flags, long packetQpc)
    {
        try
        {
            lock (sync)
            {
                // A retired recorder must not even clear the new recorder's half-frame.
                if (input != sender || inputFaulted) return;
                if (testing ? Now >= testUntil : captureGroup == "" || captureGroup != group || Now >= lease)
                {
                    if (encoder != null || filled != 0) DiscardCapture();
                    return;
                }
                // NAudio can report an empty read with QPC 0 after draining WASAPI.
                // Preserve the partial frame unless the callback carries a status flag.
                if (buffer.IsEmpty && flags == AudioClientBufferFlags.None) return;
                if (flags.HasFlag(AudioClientBufferFlags.TimestampError) || packetQpc <= 0)
                {
                    ResetCaptureProcessors(testing);
                    captureAfterQpc = CaptureTime;
                    return;
                }
                if (packetQpc < captureAfterQpc || packetQpc <= lastPacketQpc) return;
                // A flagged silent packet may contain arbitrary bytes. Do not
                // leak codec history or a partial frame into or out of silence.
                bool silent = flags.HasFlag(AudioClientBufferFlags.Silent) || InputGain == 0;
                if (flags.HasFlag(AudioClientBufferFlags.DataDiscontinuity) || silent != silentInput)
                    ResetCaptureProcessors(testing);
                lastPacketQpc = packetQpc;
                silentInput = silent;
                var samples = MemoryMarshal.Cast<byte, short>(buffer);
                for (int index = 0; index < samples.Length; index++)
                {
                    frame[filled++] = silent ? (short)0 : samples[index];
                    if (filled != frame.Length) continue;
                    filled = 0;
                    // The last captured sample commits a complete frame. A
                    // delayed WASAPI callback cannot relabel an old frame.
                    if (!testing && (packetQpc + index * TimeSpan.TicksPerSecond / 48000 < groupAfterQpc || Now >= lease))
                    {
                        ResetCaptureProcessors(false);
                        continue;
                    }
                    string owner = captureGroup;
                    for (int offset = 0; offset < frame.Length; offset += 480)
                    {
                        if (echo != IntPtr.Zero)
                        {
                            mixer.TakeReference(speaker);
                            Array.Copy(frame, offset, microphone, 0, microphone.Length);
                            // The render queue is 40 ms and capture is configured for 20 ms.
                            if (!chirp_aec_frame(echo, speaker, microphone, processed, 60))
                                throw new IOException("AUDIO_PROCESSING_FAILED");
                            processed.CopyTo(frame, offset);
                        }
                        if (noise == IntPtr.Zero) continue;
                        for (int i = 0; i < 480; i++) noiseIn[i] = frame[offset + i];
                        rnnoise_process_frame(noise, noiseOut, noiseIn);
                        for (int i = 0; i < 480; i++) frame[offset + i] = (short)Math.Clamp(noiseOut[i], short.MinValue, short.MaxValue);
                    }
                    var gain = InputGain;
                    for (int i = 0; i < frame.Length; i++)
                        frame[i] = (short)Math.Clamp(frame[i] * gain / 100, short.MinValue, short.MaxValue);
                    var audioLevel = gate.Process(frame, Activation, Threshold);
                    observedPreset = Preset;
                    if (testing && test is not null)
                    {
                        if (Now < testUntil) test.Append(frame);
                    }
                    else if (encoder is not null && owner == group && Now < lease)
                    {
                        var length = encoder.Encode(frame, frame.Length, compressed, compressed.Length);
                        if (length > 0 && owner == group && Now < lease) Encoded?.Invoke(owner, compressed[..length], audioLevel);
                    }
                }
            }
        }
        catch (Exception ex) { InputFailed(sender, ex.Message); }
    }
    private void InputFailed(WasapiRecorder owner, string message)
    {
        lock (sync)
        {
            if (!ReferenceEquals(input, owner) || inputFaulted) return;
            // Seal this recorder before the UI callback is queued. Renewal
            // or a new group must never revive a failed input.
            inputFaulted = true;
            captureEpoch++;
            DiscardCapture();
            lease = 0;
            Failed?.Invoke(captureVersion, message);
        }
    }
    private void StopCapture(bool reportFailure = false, bool revoke = false)
    {
        WasapiRecorder? rec; MMDevice? device;
        bool failed;
        lock (sync)
        {
            // Retire both the caller's ticket and the physical callback
            // owner before StopRecording can block or invoke RecordingStopped.
            if (revoke) { captureEpoch++; lease = 0; }
            rec = input; input = null; captureVersion++; device = captureDevice; captureDevice = null;
            failed = inputFaulted;
            inputFaulted = false;
            testing = false; captureAfterQpc = groupAfterQpc = 0; captureGroup = "";
            DiscardCapture();
        }
        try
        {
            if (rec is not null) { try { rec.StopRecording(); } finally { rec.Dispose(); } }
        }
        finally { device?.Dispose(); }
        if (reportFailure && failed) throw new IOException("AUDIO_INPUT_FAILED");
    }
    internal void StartTest(Guid owner)
    {
        if (testOwner is not null || entry.Length != 0) throw new IOException("AUDIO_TEST_BUSY");
        testOwner = owner;
        try { StartInput("", true); }
        catch { CancelTest(); throw; }
    }
    internal void PlayTest(Guid owner)
    {
        if (!IsTesting(owner)) return;
        StopCapture();
        try
        {
            lock (sync)
            {
                var data = test?.Finish(true) ?? []; test = null;
                if (data.Length == 0) { testOwner = null; return; }
                EnsureOutput(); mixer.Add("local-test", data, Now + 4000);
            }
        }
        catch { CancelTest(); throw; }
    }
    internal void EndTest(Guid owner) { if (testOwner == owner) CancelTest(); }
    internal void CancelTest()
    {
        if (testOwner is null) return;
        StopCapture(); lock (sync) { testOwner = null; test?.Finish(false); test = null; }
        StopOutput();
    }
    private void EnsureOutput()
    {
        if (output is not null)
        {
            if (output.PlaybackState != PlaybackState.Playing)
            {
                mixer.Clear("failed");
                output.Play();
            }
            return;
        }
        var device = renderDevice = Device(false, OutputId);
        WasapiPlayer? player = null;
        try
        {
            player = new WasapiPlayerBuilder()
                .WithDevice(renderDevice)
                .WithCategory(AudioStreamCategory.Media)
                .WithSharedMode()
                .WithLatency(40)
                .Build();
            player.Init(mixer);
            player.PlaybackStopped += (_, _) =>
            {
                lock (sync)
                {
                    if (output != player || player.PlaybackState == PlaybackState.Playing) return;
                    mixer.Clear("failed");
                    OutputFailed?.Invoke(entry);
                }
            };
            // Some render drivers do not expose endpoint volume. Only a
            // known mute suppresses the prompt. Never write system volume.
            mixer.SystemMuted(false);
            try
            {
                var volume = device.AudioEndpointVolume;
                volume.OnVolumeNotification += data =>
                {
                    if (Volatile.Read(ref renderDevice) == device)
                        mixer.SystemMuted(data.Muted || data.MasterVolume <= 0);
                };
                mixer.SystemMuted(volume.Mute || volume.MasterVolumeLevelScalar <= 0);
            }
            catch (Exception e) when (e is COMException or UnauthorizedAccessException or InvalidOperationException) { }
            player.Play(); output = player;
        }
        catch { player?.Dispose(); renderDevice.Dispose(); renderDevice = null; throw; }
    }
    internal static short[] DecodePacket(IOpusDecoder decoder, ReadOnlySpan<byte> packet)
    {
        int samples = OpusPacketInfo.GetNumSamples(packet, Format.SampleRate);
        if (samples <= 0) return [];
        var pcm = new short[samples];
        int decoded;
        try { decoded = decoder.Decode(packet, pcm, samples); }
        catch (OpusException ex) { decoded = ex.OpusErrorCode; }
        if (decoded == OpusError.OPUS_INVALID_PACKET) return [];
        if (decoded < 0) throw new IOException("AUDIO_DECODE_FAILED");
        return decoded == samples ? pcm : pcm[..decoded];
    }
    internal void StopOutput()
    {
        WasapiPlayer? player; MMDevice? device;
        lock (sync) { ClearReception(); mixer.Clear(); player = output; output = null; device = renderDevice; renderDevice = null; }
        try { player?.Dispose(); } finally { device?.Dispose(); }
    }
    internal void Reset()
    {
        BeginEntry("");
        try { StopCapture(); }
        finally
        {
            lock (sync) { testOwner = null; test?.Finish(false); test = null; }
            StopOutput();
        }
    }
    public void Dispose() => Reset();

    internal sealed class Mixer(Func<long>? clock = null) : AudioMix(clock ?? (() => Now)), IWaveProvider
    {
        public WaveFormat WaveFormat => Format;
    }
}
