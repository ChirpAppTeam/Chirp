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
    private CallMicrophone? callMic;
    private bool CanMute => call != null && callMic?.Wanted == true;
    private bool changingMicrophone => callMic?.Opening == true;
    private bool mayCapture, changingListening, resumingAudio;
    private bool locallyDeafened;
    private long listenAfter = -1;
    private JsonNode? CurrentCall => audio.Latest(call);
    private bool MicLive => Volatile.Read(ref mayCapture) && !routeSuspended && audio.Live(Entry);
    private string MicAction => !CanMute ? T("开麦", "Unmute") : MicLive ?
        T("静音", "Mute") : T("取消开麦", "Cancel unmute");
    private string MicPendingText => callMic?.On == true ? T(" · 麦克风暂停", " · Mic paused") :
        T(" · 等待开麦", " · Waiting to unmute");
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
        resolvedInput = AudioService.ActiveId(true, audio.InputId);
        resolvedOutput = AudioService.ActiveId(false, audio.OutputId);
        audio.Master = Math.Clamp(DesktopStorage.GetInt("volume", 100), 0, 200);
        audio.InputGain = Math.Clamp(DesktopStorage.GetInt("gain", 100), 0, 200);
        audio.SetAdaptiveGain(DesktopStorage.GetInt("adaptiveGainDb", AudioService.MaximumAdaptiveGainDb));
        audio.Activation = DesktopStorage.GetInt("activation", 0) != 0;
        audio.Threshold = Math.Clamp(DesktopStorage.GetInt("threshold", -45), -80, -10);
        audio.Preset = DesktopStorage.GetInt("preset", AudioService.DefaultPreset);
        audio.Listen = true;
        audio.CaptureInitialized += CaptureStarted;
        audio.Encoded += Transmit;
        audio.Failed += AudioFailed;
        audio.OutputFailed += OutputFailed;
        audioRouteMonitor = Run(WatchAudioRoutesAsync, false);
    }
    private static void LogAudio(string action) => protocol?.Notify("logs", new { action });
    private static void CaptureStarted(bool denoise) => protocol?.Notify("logs", new { action = "captureInitialized", enabled = denoise });
    private void Transmit(string group, byte[] packet, byte level)
    {
        try
        {
            if (!closed && !routeSuspended && Volatile.Read(ref mayCapture) && audio.CanTransmit(group))
                protocol?.Voice(group, packet, level);
        }
        finally { Array.Clear(packet); }
    }
    private void ReceiveAudio(JsonNode? value)
    {
        if (routeSuspended || closed || !audio.Listen) return;
        try
        {
            if (value == null || value.Num("deadline") <= AudioService.Now) return;
            var packet = value.Data("packet");
            try { audio.Play(value, packet); }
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
    private void MicrophoneIssue() => Notice(Error("AUDIO_INPUT_FAILED") +
        (call == null ? "" : T("已静音。检查后点「开麦」重试。", " Muted. Select Unmute to retry.")), InfoBarSeverity.Error,
        Identify(new HyperlinkButton
        {
            Content = T("打开麦克风隐私设置", "Open microphone privacy settings"),
            NavigateUri = new Uri("ms-settings:privacy-microphone")
        }, "OpenMicrophoneSettings"));

    private void AudioFailed(long version, string message) => DispatcherQueue.TryEnqueue(() =>
    {
        if (closed || !audio.IsCurrentInput(version)) return;
        InputUnavailable();
    });
    private void InputUnavailable()
    {
        MuteLocally();
        LogAudio("captureFailed");
        MicrophoneIssue();
    }
    private void RenderFailed()
    {
        LogAudio("renderFailed");
        Notice(Error("AUDIO_OUTPUT_FAILED"), InfoBarSeverity.Warning);
    }
    private void OutputFailed(string entry) => DispatcherQueue.TryEnqueue(() =>
    {
        if (closed || !Online || entry == "" || Entry != entry || audio.Playing) return;
        StopCues();
        try { audio.StopOutput(); }
        catch (Exception) { LogAudio("deviceChanged"); }
        RenderFailed();
    });
    private static void StopMicrophone(string entry) => protocol?.Notify("mute", new { entry, enabled = true });

    private void MuteLocally()
    {
        captureAction++;
        Volatile.Write(ref mayCapture, false);
        callMic?.Mute();
        try { audio.RevokeCapture(); audio.CancelTest(); }
        catch (Exception) { LogAudio("captureFailed"); }
        if (Entry != "") StopMicrophone(Entry);
        UpdateDock();
        RefreshStage();
    }

    private bool CanOpenMic => Online && callMic is { Opening: false, On: false } && callMic.Bound(sessionNumber, call) &&
        call.Bool("muted") && MediaOpen && CanPrepareMic && RoomSecurity.Active(call) && !audio.TestBusy;

    private void TryJoinMic()
    {
        if (callMic?.Waiting == true && CanOpenMic) _ = Run(OpenMic, false);
    }

    private Task ToggleMic()
    {
        // The room button can cancel an unmute while the RPC is in flight.
        if (CanMute) MuteLocally();
        else if (CanOpenMic) _ = Run(OpenMic, false);
        return Task.CompletedTask;
    }

    private async Task OpenMic()
    {
        if (!CanOpenMic || callMic is not { } choice) return;
        if (!Owner.AtFront())
        {
            MuteLocally();
            return;
        }
        if (!audio.InputAvailable(resolvedInput))
        {
            InputUnavailable();
            return;
        }
        var ticket = ++captureAction;
        string entry = Entry, group = Group;
        choice.Request(group, audio.CaptureEpoch);
        UpdateDock();
        RefreshStage();
        bool Current() => ticket == captureAction && callMic == choice && choice.Matches(sessionNumber, call);
        try
        {
            await Rpc("mute", new { entry, group, enabled = false });
            if (!Current()) return;
            if (!Online || !choice.Opening || !Owner.AtFront() || !MediaOpen || !CanPrepareMic ||
                group != Group || choice.Epoch != audio.CaptureEpoch || group != CurrentCall.Str("group") ||
                !RoomSecurity.Active(call) || !choice.Observe(sessionNumber, call))
            {
                MuteLocally();
                return;
            }
            choice.Acknowledge();
            ApplyAudio();
            UpdateDock();
            RefreshStage();
        }
        catch
        {
            if (!Current()) return;
            MuteLocally();
            throw;
        }
    }
    private async Task ToggleListening()
    {
        if (call == null || changingListening || routeSuspended || call.Bool("interrupted")) return;
        var entry = Entry;
        var owner = sessionNumber;
        var current = CurrentCall;
        bool next = locallyDeafened || !current.Bool("listening");
        changingListening = true;
        try
        {
            if (!next)
            {
                locallyDeafened = true;
                audio.Listen = false;
                StopCues();
                UpdateDock();
                RefreshStage();
            }
            else presence.Resynchronize();
            await Rpc("listening", new { entry, enabled = next });
            if (next && entry == Entry && owner == sessionNumber)
            {
                locallyDeafened = false;
                listenAfter = current.Num("leaseRevision");
            }
        }
        finally
        {
            if (entry == Entry && owner == sessionNumber)
            {
                changingListening = false;
                ApplyAudio();
                UpdateDock();
                RefreshStage();
            }
        }
    }
    private bool MediaOpen => RoomSecurity.MediaOpen(CurrentCall, AudioService.Now) && !routeSuspended;
    private bool CanPrepareMic => readiness.CanPrepareMic(CurrentCall, AudioService.Now, routeSuspended);
    private void ApplyAudio()
    {
        if (call == null || !Online || callMic is not { } choice) return;
        var view = CurrentCall!;
        var id = view.Str("group");
        var now = AudioService.Now;
        var active = RoomSecurity.MediaOpen(view, now) && !routeSuspended;
        // These are local choices. They must run even when a newer lease
        // was installed on the pipe while the dispatcher was busy.
        if (!changingListening || !view.Bool("listening"))
        {
            bool listen = !locallyDeafened && !routeSuspended && !view.Bool("interrupted") &&
                view.Bool("listening") && view.Num("leaseRevision") > listenAfter;
            if (listen != audio.Listen)
            {
                audio.Listen = listen;
                if (!listen) StopCues();
            }
        }
        try
        {
            var blocked = active && !view.Bool("canPrepareMic") && !view.Bool("exhausted");
            var opening = choice.Opening;
            var matches = choice.Observe(sessionNumber, view);
            if (blocked || choice.Wanted && (!matches || routeSuspended || WaitingExpired ||
                (opening || choice.On) && choice.Epoch != audio.CaptureEpoch ||
                opening && (!active || !Owner.AtFront() || !CanPrepareMic)))
                MuteLocally();
            if (audio.InputFaulted || choice.Wanted && view.Bool("formal") && !audio.InputAvailable(resolvedInput))
                InputUnavailable();
            var capture = choice.On && active && CanPrepareMic && RoomSecurity.Active(view);
            if (!capture)
            {
                Volatile.Write(ref mayCapture, false);
                bool keep = choice.On && !active && id != "" && audio.Capturing(id) &&
                    Math.Max(view.Num("playbackDeadline"), view.Num("previousPlaybackDeadline")) > now;
                if (!keep && audio.HasInput && !audio.TestBusy) audio.PauseCapture();
                return;
            }
            if (!choice.Started && !Owner.AtFront()) { MuteLocally(); return; }
            if (!audio.ConfirmCapture(choice.Epoch, view)) return;
            if (!audio.Capturing(id))
            {
                // StartRecording can call back before initialization returns.
                Volatile.Write(ref mayCapture, false);
                audio.StartCapture(id, resolvedInput);
            }
            bool live = audio.Live(Entry);
            choice.Started |= live;
            Volatile.Write(ref mayCapture, live);
        }
        catch (Exception)
        {
            InputUnavailable();
        }
    }
    private void ClearAudio()
    {
        captureAction++;
        changingListening = locallyDeafened = false;
        listenAfter = -1;
        Volatile.Write(ref mayCapture, false);
        audio.EndEntry(Entry);
        StopCues();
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
        audio.Suspend();
        InterruptUnlock();
        presence.Resynchronize();
        StopCues();
        RevokeEntryMic();
        MuteLocally();
        audio.Listen = false;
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
        var owner = sessionNumber;
        var entry = Entry;
        try
        {
            if (Online && Entry != "") await Rpc("interrupt", new { entry = Entry, enabled = false });
            if (closed || current != interruption || owner != sessionNumber || entry != Entry) return;
            audio.Resume();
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
        audio.OutputFailed -= OutputFailed;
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
        if (next.Input.Length > 0 && input.Length == 0 || next.Output.Length > 0 && output.Length == 0)
        {
            RevokeEntryMic();
            MuteLocally();
            throw new IOException("AUDIO_DEVICE_UNAVAILABLE");
        }
        if (next == previous && input == resolvedInput && output == resolvedOutput) return;
        var needInput = next.Input != previous.Input || input != resolvedInput;
        var needOutput = next.Output != previous.Output || output != resolvedOutput;
        var changePreset = next.Preset != previous.Preset;
        if (changePreset)
            audio.ValidateProcessing(next.Preset != AudioService.SoftwarePreset, next.Preset != AudioService.SystemCommunicationsPreset);
        var play = needOutput && (audio.HasOutput || Entry.Length > 0);
        if ((needInput || needOutput) && (audio.HasInput || CanMute || audio.TestBusy || joining?.WantsMic == true))
        {
            RevokeEntryMic();
            MuteLocally();
            Notice(T("音频设备已变化。需要说话时请重新开麦。", "Audio devices changed. Unmute when you're ready."), InfoBarSeverity.Warning);
        }
        // An explicit preset change on the same devices may keep an
        // already-open microphone. Never start from a muted state.
        bool live = changePreset && !needInput && !needOutput && MicLive && !audio.TestBusy;
        if (changePreset && !live && audio.HasInput) MuteLocally();
        void Apply(AudioRoute route, bool canPlay)
        {
            if (live)
            {
                Volatile.Write(ref mayCapture, false);
                audio.PauseCapture();
            }
            if (needOutput) { StopCues(); audio.StopOutput(); }
            audio.InputId = route.Input; audio.OutputId = route.Output;
            audio.Preset = route.Preset;
            if (canPlay) audio.OpenOutput();
            if (live && route == next && MediaOpen) ApplyAudio();
        }
        next.ApplyOrRestore(() => Apply(next, play && output.Length != 0),
            () => Apply(previous, play && AudioService.ActiveId(false, previous.Output) != ""), _ => MuteLocally());
        resolvedInput = input;
        resolvedOutput = output;
        LogAudio("deviceChanged");
        if (changePreset) DesktopStorage.Set("preset", next.Preset);
    }

    private void SecurityChanged(SecurityChange change)
    {
        if (change.Warning) StopPresence();
        var result = routeSuspended || CurrentCall.Bool("interrupted") || !audio.Listen
            ? Task.FromResult("muted") : audio.PlaySecurity(change, english);
        if (change.Warning) _ = ReportWarning(protocol, change, result);
        if (!playingCues && cues.Count != 0) _ = PlayCues(cueGeneration);
    }
    // Capture the original pipe and immutable event location. The mixer only
    // completes a signal with asynchronous continuations. Never do IPC in Read.
    private static async Task ReportWarning(ProtocolClient? client, SecurityChange change, Task<string> result)
    {
        var outcome = await result.ConfigureAwait(false);
        client?.Notify("securityAudioAck", change.Ack(outcome));
    }
    private void NotifyPresence()
    {
        if (!call.Bool("formal")) return;
        if (readiness.Started && HasPermit && RoomSecurity.Active(call))
            foreach (var cue in presence.Confirm(call, roomHistory, AudioService.Now)) Sound(cue.Joined, cue.Deadline);
        if (!playingCues && cues.Count != 0) _ = PlayCues(cueGeneration);
    }

    // The existing verification sound belongs to a real invitation only.
    // Do not retry it after listening resumes, a switch, or another login.
    private void InvitationSound(JsonNode invitation)
    {
        if (!call.Bool("formal") || !audio.Listen || audio.Master == 0 || routeSuspended || call.Bool("interrupted")) return;
        cues.Add((null, long.MaxValue, invitation.Str("id")));
        if (!playingCues) _ = PlayCues(cueGeneration);
    }

    private readonly List<(bool? Joined, long Deadline, string Invitation)> cues = new();
    private int cueGeneration;
    private bool playingCues;
    private string playingInvitation = "";
    private void Sound(bool joined, long deadline)
    {
        if (DesktopStorage.GetInt("sounds", 1) == 0 || !audio.Listen || audio.Master == 0 || routeSuspended) return;
        var now = AudioService.Now;
        cues.RemoveAll(c => c.Deadline < now);
        if (cues.Count > 0 && cues[^1].Joined == joined) cues[^1] = (joined, deadline, "");
        else
        {
            var old = cues.FindIndex(c => c.Joined.HasValue);
            if (cues.Count >= 4 && old >= 0) cues.RemoveAt(old);
            cues.Add((joined, deadline, ""));
        }
    }
    private async Task PlayCues(int generation)
    {
        playingCues = true;
        try
        {
            while (generation == cueGeneration && cues.Count != 0)
            {
                var (joined, deadline, id) = cues[0];
                cues.RemoveAt(0);
                if (deadline < AudioService.Now) continue;
                playingInvitation = id;
                try
                {
                    while (generation == cueGeneration && audio.AlertsDone is { IsCompleted: false } pending)
                        await pending;
                    if (generation != cueGeneration || deadline < AudioService.Now) continue;
                    if (id != "" && !IdentityDirectory.Invitations(call, lobby).Any(i => i.Str("id") == id)) continue;
                    await audio.PlayCue(joined, english);
                }
                catch (Exception) { if (generation == cueGeneration) RenderFailed(); }
            }
        }
        finally { if (generation == cueGeneration) playingCues = false; }
    }
    private void StopCurrentCue()
    {
        cueGeneration++; playingCues = false;
        audio.StopCue();
    }
    private void StopPresence()
    {
        presence.CancelPending();
        cues.RemoveAll(c => c.Joined.HasValue);
        if (playingCues && playingInvitation == "") StopCurrentCue();
    }
    private void StopCues()
    {
        presence.CancelPending();
        cues.Clear();
        StopCurrentCue();
    }
}
