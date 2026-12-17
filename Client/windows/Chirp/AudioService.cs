using System.Runtime.InteropServices;
using Concentus;
using Concentus.Enums;
using Concentus.Structs;
using NAudio.CoreAudioApi;
using NAudio.Wave;
using Windows.Devices.Enumeration;

namespace Chirp;

internal sealed class AudioService : IDisposable
{
    [DllImport("kernel32.dll")] private static extern ulong GetTickCount64();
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
    internal static long Now => (long)GetTickCount64();
    private static readonly WaveFormat Format = RoomSounds.Format;
    internal sealed record Endpoint(string Id, string Name);
    private readonly object sync = new();
    private readonly Mixer mixer;
    private readonly RoomSounds sounds = new();
    internal AudioService() : this(new Mixer()) { }
    internal AudioService(Mixer mixer) => this.mixer = mixer;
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
    private long lease, playbackLease, leaseRevision, captureVersion, testUntil;
    private string entry = "", group = "", captureGroup = "";
    private long captureAfterQpc;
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
    internal bool Listen { get => mixer.Listen; set => mixer.Listen = value; }
    internal double Level { get { lock (sync) return gate.Level; } }
    internal bool PeerSpeaking(string peer) => mixer.Speaking(peer);
    internal int RestoreVolume(string peer) => mixer.RestoreVolume(peer);
    internal bool Speaking { get { lock (sync) return Activation ? gate.Open : gate.Level >= -45; } }
    internal double PeerVolume(string peer) => mixer.GetVolume(peer);
    internal void SetPeerVolume(string peer, double volume) => mixer.Volume(peer, (int)volume);
    internal void RetainPeers(IEnumerable<string> members)
    {
        var peers = members.ToHashSet(StringComparer.Ordinal);
        lock (sync)
        {
            mixer.RetainPeers(peers);
            foreach (var id in decoders.Keys.Where(id => !peers.Contains(id)).ToArray())
            {
                decoders[id].Dispose();
                decoders.Remove(id);
            }
        }
    }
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
    internal bool Renew(string identity, string id, long deadline, long revision, string previousGroup = "", long? playbackDeadline = null)
    {
        lock (sync)
        {
            if (identity == "" || identity != entry || revision < leaseRevision) return false;
            long now = Now;
            var receive = playbackDeadline ?? deadline;
            if (input != null && !testing && captureGroup == group && CaptureTransition.CanKeep(
                group, id, previousGroup, Math.Max(lease, playbackLease), Math.Max(deadline, receive), now))
            {
                // A receive-only grace can retain the device, never the
                // recording grant. Restart processing *at* the new grant,
                // dropping WASAPI packets captured during the entire gap.
                if (group != id || lease <= now && deadline > now)
                {
                    captureGroup = "";
                    filled = 0;
                    Array.Clear(frame);
                    gate.Reset();
                    observedPreset = -1;
                    if (deadline > now)
                    {
                        ResetCaptureProcessors(false);
                        captureAfterQpc = System.Diagnostics.Stopwatch.GetElapsedTime(0).Ticks;
                    }
                    captureGroup = id;
                }
            }
            else if (input != null && !testing)
            {
                // No continuous binding, even if the same ID reappears.
                captureGroup = "";
                filled = 0;
            }
            // A verified replacement may keep the previous receive key briefly.
            // Never let that window authorize capture or extend queued playback.
            InstallLease(Math.Max(deadline, receive) > Now ? id : "", deadline, revision, receive);
            return true;
        }
    }
    internal bool Permitted(string identity, string id)
    {
        lock (sync) return identity != "" && identity == entry && id != "" && id == group && Now < lease;
    }
    internal void RevokeCapture()
    {
        // Do not wait for a room snapshot, or affect the playback grant.
        lock (sync) lease = 0;
        StopCapture();
    }
    // A failure racing with a pause must revoke the choice even if the UI
    // hasn't dispatched the recording-stopped callback yet.
    internal void PauseCapture() => StopCapture(reportFailure: true);
    internal bool CanPlay(string identity, string id)
    {
        lock (sync) return identity != "" && identity == entry && id != "" && id == group && Now < playbackLease;
    }
    internal void BeginEntry(string identity)
    {
        lock (sync)
        {
            if (entry != identity) { mixer.Clear(); mixer.ResetVolumes(); }
            entry = identity; InstallLease("", 0, 0);
        }
    }
    private void InstallLease(string value, long deadline, long revision, long receive = 0)
    {
        var changed = group != value;
        var expired = playbackLease > 0 && playbackLease <= Now;
        leaseRevision = revision;
        playbackLease = value == "" ? 0 : receive;
        // Renew can retain the recorder across adjacent groups. Retire the
        // old receive queue before making the new deadline visible to Read.
        if (changed || expired)
        {
            mixer.ClearRemote();
            foreach (var decoder in decoders.Values) decoder.Dispose();
            decoders.Clear();
        }
        mixer.SetDeadline(playbackLease);
        lease = deadline;
        group = value;
        if (changed && captureGroup != value) { captureGroup = ""; filled = 0; }
    }
    internal void StartCapture(string id, string? expected = null) => StartInput(id, false, expected);
    private void StartInput(string id, bool probe, string? expected = null)
    {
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
        observedPreset = -1;
        if (echo != IntPtr.Zero) { chirp_aec_free(echo); echo = IntPtr.Zero; }
        if (noise != IntPtr.Zero) { rnnoise_destroy(noise); noise = IntPtr.Zero; }
        encoder?.Dispose();
        encoder = null;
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
        if (!probe) encoder = OpusCodecFactory.CreateEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
    }
    private void Capture(WasapiRecorder sender, ReadOnlySpan<byte> buffer, AudioClientBufferFlags flags, long packetQpc)
    {
        try
        {
            lock (sync)
            {
                if (input != sender || inputFaulted || (testing ? Now >= testUntil : captureGroup == "" || captureGroup != group || Now >= lease)) { filled = 0; return; }
                if (captureAfterQpc != 0)
                {
                    if (flags.HasFlag(AudioClientBufferFlags.TimestampError) || packetQpc < captureAfterQpc) return;
                    captureAfterQpc = 0;
                }
                // WASAPI marks a silent buffer independently of its contents.
                if (flags.HasFlag(AudioClientBufferFlags.DataDiscontinuity)) filled = 0;
                bool silent = flags.HasFlag(AudioClientBufferFlags.Silent);
                foreach (var sample in MemoryMarshal.Cast<byte, short>(buffer))
                {
                    frame[filled++] = silent ? (short)0 : sample;
                    if (filled != frame.Length) continue;
                    filled = 0;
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
                    else if (encoder is not null && captureGroup == group && Now < lease)
                    {
                        var length = encoder.Encode(frame, frame.Length, compressed, compressed.Length);
                        if (length > 0) Encoded?.Invoke(group, compressed[..length], audioLevel);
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
            lease = 0;
            Failed?.Invoke(captureVersion, message);
        }
    }
    private void StopCapture(bool reportFailure = false)
    {
        WasapiRecorder? rec; MMDevice? device;
        bool failed;
        lock (sync)
        {
            rec = input; input = null; captureVersion++; device = captureDevice; captureDevice = null;
            failed = inputFaulted;
            inputFaulted = false;
            observedPreset = -1;
            testing = false; captureAfterQpc = 0; filled = 0; captureGroup = ""; gate.Reset(); Array.Clear(frame);
            Array.Clear(noiseIn); Array.Clear(noiseOut); Array.Clear(compressed);
            Array.Clear(speaker); Array.Clear(microphone); Array.Clear(processed);
            mixer.EnableReference(false);
            if (echo != IntPtr.Zero) { chirp_aec_free(echo); echo = IntPtr.Zero; }
            encoder?.Dispose(); encoder = null;
            if (noise != IntPtr.Zero) { rnnoise_destroy(noise); noise = IntPtr.Zero; }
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
    internal void Play(string identity, string id, string peer, byte[] packet, long deadline)
    {
        lock (sync)
        {
            if (identity == "" || identity != entry || id == "" || id != group || Now >= Math.Min(playbackLease, deadline) || packet.Length is < 1 or > 1275 || !Listen) return;
            EnsureOutput();
            if (!decoders.TryGetValue(peer, out var decoder)) decoders[peer] = decoder = OpusCodecFactory.CreateDecoder(48000, 1);
            var pcm = DecodePacket(decoder, packet);
            if (pcm.Length > 0) mixer.Add(peer, pcm, Math.Min(deadline, playbackLease));
        }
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
        lock (sync) { mixer.Clear(); player = output; output = null; device = renderDevice; renderDevice = null; }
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
