using System.Net.NetworkInformation;
using System.Runtime.InteropServices;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Devices.Enumeration;

namespace Chirp;

public sealed partial class MainPage
{
    private static AudioRoute CurrentRoute() => new(audio.InputId, audio.OutputId, audio.Preset);
    private event Action? RoutesChanged;
    private readonly RoomPresence presence = new();
    private string resolvedInput = "", resolvedOutput = "";
    private volatile bool routeSuspended;
    private bool changingMicrophone, mayCapture, changingListening, resumingAudio;
    private long lastOutputIssue, nextPlaybackCheck;
    private int interruption;
    private bool routeFellBack;
    private int captureAction;
    internal bool KeepInTray => DesktopStorage.GetInt("tray", 1) == 1;
    internal void HideToTray()
    {
        InterruptUnlock();
        MuteLocally();
        exchange?.Resume?.TrySetResult(false);
        Dialogs.Dismiss(XamlRoot);
        DisarmLaunch();
        if (resumingSaved) _ = Run(CancelSavedLogin, false);
        if (joining != null) _ = Run(CancelEntry, false);
    }

    private void ConfigureAudio()
    {
        audio.Master = Math.Clamp(DesktopStorage.GetInt("volume", 100), 0, 200);
        audio.InputGain = Math.Clamp(DesktopStorage.GetInt("gain", 100), 0, 200);
        audio.SetAdaptiveGain(DesktopStorage.GetInt("adaptiveGainDb", AudioService.MaximumAdaptiveGainDb));
        audio.Activation = DesktopStorage.GetInt("activation", 0) != 0;
        audio.Threshold = Math.Clamp(DesktopStorage.GetInt("threshold", -45), -80, -10);
        audio.Preset = DesktopStorage.GetInt("preset", AudioService.SystemCommunicationsPreset);
        audio.Listen = true;
        audio.CaptureInitialized += CaptureStarted;
        audio.Encoded += Transmit;
        audio.Failed += AudioFailed;
        audioRouteMonitor = Run(WatchAudioRoutesAsync, false);
    }
    private static void LogAudio(string action) => protocol?.Notify("logs", new { action });
    private static void CaptureStarted(bool denoise) => protocol?.Notify("logs", new { action = "captureInitialized", enabled = denoise });
    private void Transmit(string group, byte[] packet, byte level)
    {
        try
        {
            if (!closed && !routeSuspended && Volatile.Read(ref mayCapture)) protocol?.Voice(group, packet, level);
        }
        finally { Array.Clear(packet); }
    }
    private void ReceiveAudio(JsonNode? value)
    {
        if (routeSuspended || closed || !audio.Listen) return;
        try
        {
            var packet = value.Data("packet");
            try { audio.Play(value.Str("entry"), value.Str("group"), value.Str("peer"), packet, value.Num("deadline")); }
            finally { Array.Clear(packet); }
        }
        catch (Exception)
        {
            long now = AudioService.Now;
            if (now - Interlocked.Read(ref lastOutputIssue) < 5000) return;
            Interlocked.Exchange(ref lastOutputIssue, now);
            DispatcherQueue.TryEnqueue(() => { if (Online && call != null) RenderFailed(); });
        }
    }
    private void MicrophoneIssue() => Notice(Error("AUDIO_INPUT_FAILED"), InfoBarSeverity.Error,
        Identify(new HyperlinkButton
        {
            Content = T("打开麦克风隐私设置", "Open microphone privacy settings"),
            NavigateUri = new Uri("ms-settings:privacy-microphone")
        }, "OpenMicrophoneSettings"));

    private void AudioFailed(long version, string message) => DispatcherQueue.TryEnqueue(() =>
    {
        if (closed || !audio.IsCurrentInput(version)) return;
        MuteLocally();
        LogAudio("captureFailed");
        MicrophoneIssue();
    });
    private void RenderFailed()
    {
        LogAudio("renderFailed");
        Notice(Error("AUDIO_OUTPUT_FAILED"), InfoBarSeverity.Warning);
    }
    internal void MuteLocally()
    {
        captureAction++;
        Volatile.Write(ref mayCapture, false);
        if (Entry != "") protocol?.Notify("mute", new { entry = Entry, enabled = true });
        try { audio.CancelTest(); audio.StopCapture(); }
        catch (Exception) { LogAudio("captureFailed"); }
        microphoneChanged?.Invoke();
    }

    private event Action? microphoneChanged;
    internal Button? DialogMute()
    {
        if (Entry == "" || !call.Bool("formal")) return null;
        var entry = Entry;
        bool Open() => entry == Entry && (mayCapture || changingMicrophone || !call.Bool("muted"));
        void Mute()
        {
            if (!Open()) return;
            MuteLocally();
            UpdateDock();
        }
        var button = Identify(ActionButton(T("关闭麦克风", "Mute microphone"),
            () => { Mute(); return Task.CompletedTask; }, glyph: "\uEC54"), "DialogMute");
        void Update() => button.Visibility = Visible(Open());
        button.Loaded += (_, _) => { microphoneChanged += Update; Update(); };
        button.Unloaded += (_, _) => microphoneChanged -= Update;
        var shortcut = new Microsoft.UI.Xaml.Input.KeyboardAccelerator
        {
            Key = Windows.System.VirtualKey.M,
            Modifiers = Windows.System.VirtualKeyModifiers.Control | Windows.System.VirtualKeyModifiers.Shift
        };
        shortcut.Invoked += (_, args) => { args.Handled = true; Mute(); };
        button.KeyboardAccelerators.Add(shortcut);
        Update();
        return button;
    }
    private async Task ToggleMic()
    {
        if (call is null || changingMicrophone) return;
        if (!call.Bool("muted") || mayCapture)
        {
            MuteLocally();
            UpdateDock();
            return;
        }
        if (!CanPrepareMic || !Owner.AtFront()) return;
        var ticket = ++captureAction;
        string entry = Entry, group = Group;
        changingMicrophone = true;
        try
        {
            await Rpc("mute", new { entry, group, enabled = false });
            if (ticket != captureAction || entry != Entry || !Owner.AtFront() || !CanPrepareMic || group != Group)
            {
                if (entry == Entry) MuteLocally();
                return;
            }
            Volatile.Write(ref mayCapture, true);
            ApplyAudio();
        }
        finally { changingMicrophone = false; UpdateDock(); }
    }
    private async Task ToggleListening()
    {
        if (call == null || changingListening || routeSuspended || call.Bool("interrupted")) return;
        var entry = Entry;
        bool next = !call.Bool("listening");
        changingListening = true;
        try
        {
            if (!next) { audio.Listen = false; StopCues(); }
            else presence.Resynchronize();
            await Rpc("listening", new { entry, enabled = next });
        }
        finally
        {
            changingListening = false;
            if (entry == Entry) ApplyAudio();
            UpdateDock();
        }
    }
    private bool MediaOpen => HasPermit && call.Bool("mediaReady") && !call.Bool("interrupted") && !routeSuspended;
    private bool CanPrepareMic => readiness.CanPrepareMic(call, AudioService.Now, routeSuspended);
    private void ApplyAudio()
    {
        if (call == null || closed) return;
        var active = MediaOpen;
        var receive = routeSuspended || call.Bool("interrupted") ? 0 : call.Num("playbackDeadline");
        try
        {
            if (!audio.Renew(Entry, Group, active ? call.Num("deadline") : 0, call.Num("leaseRevision"),
                call.Str("previousGroup"), receive)) return;
            if (!changingListening || !call.Bool("listening"))
                audio.Listen = !routeSuspended && !call.Bool("interrupted") && call.Bool("listening");
            if (!audio.Listen) StopCues();
            var keepDevice = receive > AudioService.Now && Group != "" && audio.Capturing(Group);
            if (!active && !keepDevice || call.Bool("muted") || !mayCapture || call.Bool("exhausted"))
            {
                if (audio.HasInput && !audio.TestBusy) audio.StopCapture();
                if (call.Bool("muted") && !changingMicrophone) Volatile.Write(ref mayCapture, false);
            }
            else if (active && !audio.Capturing(Group)) audio.StartCapture(Group);
        }
        catch (Exception)
        {
            MuteLocally();
            LogAudio("captureFailed");
            MicrophoneIssue();
        }
    }
    private void ClearAudio()
    {
        captureAction++;
        Volatile.Write(ref mayCapture, false);
        StopCues();
        reminders = new();
        presence.Reset();
        try { audio.Reset(); }
        catch (Exception) { LogAudio("deviceChanged"); }
        audio.Listen = true;
    }
    private DeviceWatcher? inputWatcher, outputWatcher;
    private DispatcherTimer? routeTimer;
    private readonly TaskCompletionSource stopAudioRoutes = new(TaskCreationOptions.RunContinuationsAsynchronously);
    private Task audioRouteMonitor = Task.CompletedTask;
    private PowerCallback? powerCallback;
    private nint powerRegistration;
    private delegate nint PowerCallback(nint hwnd, uint message, nuint wParam, nint lParam, nuint subclass, nuint data);
    [DllImport("comctl32.dll")] private static extern bool SetWindowSubclass(nint hwnd, PowerCallback callback, nuint id, nuint data);
    [DllImport("comctl32.dll")] private static extern bool RemoveWindowSubclass(nint hwnd, PowerCallback callback, nuint id);
    [DllImport("comctl32.dll")] private static extern nint DefSubclassProc(nint hwnd, uint message, nuint wParam, nint lParam);
    [DllImport("user32.dll")] private static extern nint RegisterSuspendResumeNotification(nint recipient, uint flags);
    [DllImport("user32.dll")] private static extern bool UnregisterSuspendResumeNotification(nint registration);

    private async Task WatchAudioRoutesAsync()
    {
        // Let Loaded return before setting up the window's device watchers.
        await Task.Yield();
        if (stopAudioRoutes.Task.IsCompleted) return;
        var dispatcher = DispatcherQueue;
        routeTimer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
        routeTimer.Tick += (_, _) => { routeTimer.Stop(); _ = Run(() => { RefreshRoutes(); return Task.CompletedTask; }); };
        void QueueRouteRefresh() => dispatcher.TryEnqueue(() =>
        {
            if (closed) return;
            routeTimer.Stop();
            routeTimer.Start();
        });
        DeviceWatcher Watch(DeviceClass kind)
        {
            var watcher = DeviceInformation.CreateWatcher(kind);
            watcher.Added += (_, _) => QueueRouteRefresh(); watcher.Removed += (_, _) => QueueRouteRefresh();
            watcher.Updated += (_, _) => QueueRouteRefresh(); watcher.Start(); return watcher;
        }
        inputWatcher = Watch(DeviceClass.AudioCapture); outputWatcher = Watch(DeviceClass.AudioRender);
        NetworkChange.NetworkAvailabilityChanged += NetworkChanged;
        powerCallback = (hwnd, message, wParam, lParam, _, _) =>
        {
            if (message == 0x0218 && !closed)
            {
                if (wParam == 4) _ = Run(SuspendAudio);
                if (wParam is 7 or 18) _ = Run(ResumeAudio);
            }
            return DefSubclassProc(hwnd, message, wParam, lParam);
        };
        var hwnd = WinRT.Interop.WindowNative.GetWindowHandle(Owner);
        if (SetWindowSubclass(hwnd, powerCallback, 1, 0)) powerRegistration = RegisterSuspendResumeNotification(hwnd, 0);
        QueueRouteRefresh();
        await DefaultAudioDevices.WatchAsync(QueueRouteRefresh, stopAudioRoutes.Task);
    }
    private void NetworkChanged(object? sender, NetworkAvailabilityEventArgs e)
    {
        if (e.IsAvailable) DispatcherQueue.TryEnqueue(() => { if (Online) _ = Run(Refresh, false); });
    }
    private async Task SuspendAudio()
    {
        interruption++;
        routeSuspended = true;
        InterruptUnlock();
        presence.Resynchronize();
        StopCues();
        MuteLocally();
        audio.Listen = false;
        audio.BeginEntry(Entry);
        if (Entry != "") protocol?.Notify("interrupt", new { entry = Entry, enabled = true });
        try { audio.StopOutput(); }
        finally { UpdateDock(); }
        await Task.CompletedTask;
    }
    private async Task ResumeAudio()
    {
        if (resumingAudio || !routeSuspended && !call.Bool("interrupted")) return;
        resumingAudio = true;
        int current = interruption;
        try
        {
            if (Online && Entry != "") await Rpc("interrupt", new { entry = Entry, enabled = false });
            if (closed || current != interruption) return;
            routeSuspended = false;
            nextPlaybackCheck = 0;
            RefreshRoutes();
            ApplyAudio();
            if (Online) await Refresh();
        }
        finally
        {
            resumingAudio = false;
            if (!closed) { UpdateDock(); RefreshStage(); }
        }
    }
    private void KeepRoomOutput()
    {
        if (routeSuspended || Entry == "" || !audio.Listen || resolvedOutput == "" || AudioService.Now < nextPlaybackCheck) return;
        nextPlaybackCheck = AudioService.Now + 1000;
        try { audio.OpenOutput(); }
        catch (Exception) { nextPlaybackCheck += 5000; RenderFailed(); }
    }
    internal async Task StopAudioRoutesAsync()
    {
        audio.Encoded -= Transmit;
        audio.Failed -= AudioFailed;
        audio.CaptureInitialized -= CaptureStarted;
        var firstStop = stopAudioRoutes.TrySetResult();
        await audioRouteMonitor;
        if (!firstStop || routeTimer is null) return;
        routeTimer.Stop();
        StopWatcher(inputWatcher);
        StopWatcher(outputWatcher);
        NetworkChange.NetworkAvailabilityChanged -= NetworkChanged;
        if (powerRegistration != 0) UnregisterSuspendResumeNotification(powerRegistration);
        if (powerCallback is not null) RemoveWindowSubclass(WinRT.Interop.WindowNative.GetWindowHandle(Owner), powerCallback, 1);

        static void StopWatcher(DeviceWatcher? watcher)
        {
            if (watcher?.Status is DeviceWatcherStatus.Started or DeviceWatcherStatus.EnumerationCompleted) watcher.Stop();
        }
    }
    private void RefreshRoutes()
    {
        if (routeSuspended) return;
        var saved = CurrentRoute();
        var available = saved.WithAvailableEndpoints(AudioService.ActiveId);
        ChangeRoute(available);
        if (saved != available)
        {
            routeFellBack = true;
            Notice(T("所选设备已断开，已恢复系统默认设备。", "A device was disconnected. Using Windows defaults."), InfoBarSeverity.Warning);
        }
        KeepRoomOutput();
        RoutesChanged?.Invoke();
    }
    private void ChangeRoute(AudioRoute next)
    {
        var previous = CurrentRoute();
        var input = AudioService.ActiveId(true, next.Input); var output = AudioService.ActiveId(false, next.Output);
        if (next.Input.Length > 0 && input.Length == 0 || next.Output.Length > 0 && output.Length == 0) throw new IOException("AUDIO_DEVICE_UNAVAILABLE");
        if (next == previous && input == resolvedInput && output == resolvedOutput) return;
        var needInput = next.Input != previous.Input || input != resolvedInput;
        var needOutput = next.Output != previous.Output || output != resolvedOutput;
        var changePreset = next.Preset != previous.Preset;
        if (changePreset)
            audio.ValidateProcessing(next.Preset != 2, next.Preset != AudioService.SystemCommunicationsPreset);
        var play = needOutput && (audio.HasOutput || Entry.Length > 0);
        if ((needInput || needOutput) && (audio.HasInput || mayCapture || audio.TestBusy))
        {
            MuteLocally();
            Notice(T("音频设备已变化。需要说话时请重新开麦。", "Audio devices changed. Unmute when you're ready."), InfoBarSeverity.Warning);
        }
        // An explicit preset change on the same devices may keep an
        // already-open microphone. Never start from a muted state.
        bool live = changePreset && !needInput && !needOutput && audio.Capturing(Group) &&
            mayCapture && !call.Bool("muted") && MediaOpen && !audio.TestBusy;
        if (changePreset && !live && audio.HasInput) MuteLocally();
        void Apply(AudioRoute route, bool canPlay)
        {
            if (live) audio.StopCapture();
            if (needOutput) { StopCues(); audio.StopOutput(); }
            audio.InputId = route.Input; audio.OutputId = route.Output;
            audio.Preset = route.Preset;
            if (canPlay) audio.OpenOutput();
            if (live && mayCapture && MediaOpen) audio.StartCapture(Group);
        }
        next.ApplyOrRestore(() => Apply(next, play && output.Length != 0),
            () => Apply(previous, play && AudioService.ActiveId(false, previous.Output) != ""), _ => MuteLocally());
        resolvedInput = input;
        resolvedOutput = output;
        LogAudio("deviceChanged");
        if (changePreset) DesktopStorage.Set("preset", next.Preset);
    }

    private VerificationSounds reminders = new();
    private void NotifyPresence()
    {
        if (!call.Bool("formal")) return;
        reminders.Update(call.Rows("reservations").Select(p => p.ToString()));
        var audible = audio.Listen && !routeSuspended && !call.Bool("interrupted");
        if (!readiness.Started && audible) return;
        if (readiness.Started && HasPermit)
            foreach (bool joined in presence.Confirm(call.Rows("peers").Select(p => p.Str("id")), Entry)) Sound(joined);
        reminders.Observe(call.Rows("waiting"), roomSnapshotAt, AudioService.Now, audible && DesktopStorage.GetInt("reminders", 1) != 0);
        var due = reminders.Due(AudioService.Now);
        if (playingCues && verificationCue && !due) StopCurrentCue();
        if (!playingCues && (due || cues.Count != 0)) _ = PlayCues(cueGeneration);
    }
    private readonly List<(bool Joined, long Deadline)> cues = new();
    private int cueGeneration;
    private bool playingCues, verificationCue;
    private void Sound(bool joined)
    {
        if (DesktopStorage.GetInt("sounds", 1) == 0 || !audio.Listen || routeSuspended) return;
        var now = AudioService.Now;
        cues.RemoveAll(c => c.Deadline < now);
        if (cues.Count > 0 && cues[^1].Joined == joined) cues[^1] = (joined, now + 3000);
        else
        {
            if (cues.Count == 4) cues.RemoveAt(0);
            cues.Add((joined, now + 3000));
        }
    }
    private async Task PlayCues(int generation)
    {
        playingCues = true;
        try
        {
            while (generation == cueGeneration && (cues.Count != 0 || reminders.Due(AudioService.Now)))
            {
                verificationCue = cues.Count == 0;
                bool? joined = null;
                long deadline = long.MaxValue;
                if (!verificationCue)
                {
                    (joined, deadline) = cues[0];
                    cues.RemoveAt(0);
                    if (deadline < AudioService.Now) continue;
                }
                try
                {
                    var samples = await Task.Run(() => AudioService.ReadCue(joined));
                    if (generation != cueGeneration || deadline < AudioService.Now) continue;
                    if (verificationCue && !reminders.Due(AudioService.Now)) continue;
                    await Task.Delay(audio.PlayCue(samples));
                }
                catch (Exception) { if (generation == cueGeneration) RenderFailed(); }
                finally
                {
                    if (generation == cueGeneration && verificationCue) reminders.Finished(AudioService.Now);
                }
            }
        }
        finally { if (generation == cueGeneration) playingCues = false; }
    }
    private void StopCurrentCue()
    {
        cueGeneration++; playingCues = false;
        audio.StopCue();
    }
    private void StopCues()
    {
        cues.Clear();
        reminders.Pause();
        StopCurrentCue();
    }
}
