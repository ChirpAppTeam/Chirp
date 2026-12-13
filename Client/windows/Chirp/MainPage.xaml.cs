using System.Globalization;
using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Windows.System;

namespace Chirp;

public sealed partial class MainPage : Page
{
    private static string Storage => DesktopStorage.Root;
    private static AudioService audio => App.Audio;
    private static ProtocolClient? protocol => App.Protocol;
    internal MainWindow Owner { get; init; } = null!;
    internal void PreferencesUnavailable() => Notice(T("偏好设置无法写入，仅本次有效。", "Preferences could not be saved. Changes apply for this session only."), InfoBarSeverity.Warning);
    private static long UnixNow => DateTimeOffset.UtcNow.ToUnixTimeSeconds();
    private CultureInfo DisplayCulture => CultureInfo.GetCultureInfo(english ? "en-US" : "zh-CN");
    private string LocalTime(long seconds) => seconds is > 0 and <= 253402300799 ?
        DateTimeOffset.FromUnixTimeSeconds(seconds).ToLocalTime().ToString("g", DisplayCulture) : "—";
    private string T(string zh, string en) => english ? en : zh;
    internal string TrayExitLabel => T("退出 Chirp", "Exit Chirp");
    internal string TrayOpenLabel => T("打开 Chirp", "Open Chirp");
    internal string TrayMuteLabel => T("麦克风静音", "Mute microphone");
    internal bool CanMute => call is not null && !call.Bool("muted");
    private readonly DispatcherTimer clock = new() { Interval = TimeSpan.FromSeconds(1) };
    private JsonNode? state, me, lobby, directory, call;
    private string section = "", pendingCallback = "";
    private bool english, loaded, changingPage, locking, lockedByOS, stopped, statusBusy;
    private volatile bool closed;
    private int sessionNumber, workingCount;
    private readonly SessionOrder order = new();
    private long nextRefresh;
    internal bool CanShowDialog => !closed && !stopped && !locking && !lockedByOS && !prompting && Owner.AppWindow.IsVisible;
    private bool Online => me != null && !closed && !locking && !lockedByOS;
    private string Entry => call.Str("entry");
    private string Group => call.Str("group");
    private string CurrentUser => me.Str("account");

    public MainPage()
    {
        InitializeComponent();
        Loaded += async (_, _) =>
        {
            if (loaded || closed) return;
            loaded = true;
            Nav.IsPaneToggleButtonVisible = !Owner.CustomCaption;
            ApplyAppearance();
            FitWindow();
            await Run(Start);
        };
        SizeChanged += (_, _) => FitWindow();
        Nav.RegisterPropertyChangedCallback(NavigationView.IsPaneOpenProperty,
            (_, _) => WorkspaceIdentity.Visibility = Visible(Online && Nav.IsPaneOpen));
        Nav.SelectionChanged += (_, args) =>
        {
            if (!changingPage && Online && args.SelectedItem is NavigationViewItem { Tag: string tag }) Navigate(tag);
        };
        LinkNotice.CloseButtonClick += (_, _) =>
        {
            pendingCallback = "";
            LinkNotice.ActionButton = null;
        };
        WelcomeSettings.Click += async (_, _) => { DisarmLaunch(); await Run(WelcomeOptions); };
        WelcomeExit.Click += async (_, _) => await App.Quit();
        WorkspaceIdentity.Click += (_, _) => Navigate("profile");
        ReturnCall.Click += (_, _) => Navigate("stage");
        DockSubtitle.SizeChanged += (_, _) => UpdateDockSummary();
        MicButton.Click += async (_, _) => await Run(ToggleMic);
        ListenButton.Click += async (_, _) => await Run(ToggleListening);
        ChatButton.Click += (_, _) => ToggleChat();
        LeaveButton.Click += async (_, _) => await Run(Leave);
        SoundButton.Click += async (_, _) => await Run(AudioOptions);
        RoundButton.Click += async (_, _) => await Run(RoundDetails);
        Shortcut(VirtualKey.Number1, () => Navigate("rooms"));
        Shortcut(VirtualKey.Number2, () => Navigate("stage"));
        Shortcut(VirtualKey.Number3, () => Navigate("friends"));
        Shortcut(VirtualKey.Number4, () => Navigate("profile"));
        Shortcut((VirtualKey)0xBC, () =>
        {
            if (Online) Navigate("settings");
            else { DisarmLaunch(); _ = Run(WelcomeOptions); }
        }, atWelcome: true); // VK_OEM_COMMA
        Shortcut(VirtualKey.F, FocusSearch);
        Shortcut(VirtualKey.M, () => _ = Run(ToggleMic), shift: true, allowed: () => call != null && MicButton.IsEnabled);
        Shortcut(VirtualKey.D, () => _ = Run(ToggleListening), shift: true, allowed: () => call != null && ListenButton.IsEnabled);
        Shortcut(VirtualKey.L, () => _ = Run(Leave), shift: true, allowed: () => call != null);
        Shortcut(VirtualKey.B, ToggleChat, shift: true);
        Shortcut(VirtualKey.Enter, () => _ = Run(JoinSelected), allowed: () => section == "rooms" && selectedRoom.Length > 0);
        Shortcut(VirtualKey.I, () => InspectRoom(selectedRoom), alt: true, allowed: () => section == "rooms" && selectedRoom.Length > 0);
        Shortcut(VirtualKey.C, ShowChat, shift: true);
        clock.Tick += (_, _) => Tick();
        activityClock.Tick += (_, _) =>
        {
            foreach (var seat in seats.Values)
                if (seat.Member) ShowActivity(seat, false);
        };
    }

    private void Shortcut(VirtualKey key, Action action, bool shift = false, bool alt = false, Func<bool>? allowed = null, bool atWelcome = false)
    {
        var shortcut = new KeyboardAccelerator
        {
            Key = key, Modifiers = VirtualKeyModifiers.Control | (shift ? VirtualKeyModifiers.Shift : VirtualKeyModifiers.None)
                | (alt ? VirtualKeyModifiers.Menu : VirtualKeyModifiers.None)
        };
        shortcut.Invoked += (_, args) =>
        {
            if (!Online && (!atWelcome || !CanShowDialog || state == null || accessBusy)) return;
            if (prompting || Dialogs.NoticeFor(XamlRoot) != null || !Owner.AtFront() || allowed?.Invoke() == false) return;
            args.Handled = true;
            action();
        };
        KeyboardAccelerators.Add(shortcut);
    }

    private void FitWindow()
    {
        var wide = ActualWidth >= 900 && ActualHeight >= 570;
        var shortWindow = ActualHeight < 540;
        NoticeList.MaxHeight = Math.Clamp(ActualHeight * .23, 110, 176);
        var iconBar = ActualWidth < 640;
        var side = shortWindow || iconBar ? 8 : 16;
        var edge = shortWindow ? 2 : 9;
        DockLayout.Padding = new Thickness(side, edge, side, edge);
        DockLayout.MinHeight = shortWindow ? 54 : 68;
        ReturnCall.Padding = iconBar ? new Thickness(4, 4, 4, 4) : new Thickness(12, 4, 12, 4);
        DockMark.Visibility = Visible(ActualWidth >= 590);
        CallBar.MaxWidth = Math.Max(142, ActualWidth - 154);
        CallBar.DefaultLabelPosition = iconBar ? CommandBarDefaultLabelPosition.Collapsed : CommandBarDefaultLabelPosition.Right;
        // Keep all four call actions reachable without opening overflow at the minimum width.
        MicButton.Width = ListenButton.Width = ChatButton.Width = LeaveButton.Width = iconBar ? 40 : double.NaN;
        ArtColumn.MaxWidth = Math.Max(330, ActualHeight * .89);
        ArtColumn.Width = wide ? new GridLength(1, GridUnitType.Star) : new GridLength(0);
        Art.Visibility = Visible(wide);
        var banner = !wide && ActualHeight >= 565;
        if (banner && SmallArt.Content == null)
        {
            var logo = Text("Chirp", 27, "ChirpOnCover");
            logo.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
            SmallArt.Content = Cover(Coast.Tide, logo, 104);
        }
        SmallArt.Visibility = Visible(banner);
        SmallBrand.Visibility = Visible(!wide && !banner && ActualHeight >= 430);
        WelcomeBody.Spacing = wide ? 26 : 18;
        WelcomeBody.Padding = shortWindow ? new Thickness(24, 12, 24, 16) : new Thickness(24, 24, 24, 28);
    }

    // Match the focal point of the 3:1 welcome panorama shared with macOS.
    // Keep the gull centred independently of the site's form and notices.
    private void SizeTide(object sender, SizeChangedEventArgs args)
    {
        var size = args.NewSize;
        var first = double.IsNaN(Tide.Width) && size.Width > 0 && size.Height > 0;
        if (first) SettleArtwork((Canvas)sender, size.Width, size.Height);
        var height = Math.Min(size.Height, size.Width * 1.8);
        Tide.Width = 3 * height;
        Tide.Height = height;
        Canvas.SetLeft(Tide, size.Width / 2 - Tide.Width * .68);
        Canvas.SetTop(Tide, size.Height * .48 - height / 2);
        ((Canvas)sender).Clip = new Microsoft.UI.Xaml.Media.RectangleGeometry
        {
            Rect = new Windows.Foundation.Rect(0, 0, size.Width, size.Height)
        };
    }

    private void ApplyTheme()
    {
        if (XamlRoot?.Content is FrameworkElement root)
            root.RequestedTheme = DesktopStorage.GetInt("theme", 0) switch
            {
                1 => ElementTheme.Light, 2 => ElementTheme.Dark, _ => ElementTheme.Default
            };
    }

    private void ApplyAppearance()
    {
        english = DesktopText.English(DesktopStorage.GetInt("language", 0), Windows.System.UserProfile.GlobalizationPreferences.Languages);
        Language = english ? "en-US" : "zh-Hans";
        if (XamlRoot?.Content is FrameworkElement root) root.Language = Language;
        ApplyTheme();
        BrandLine.Text = T("和朋友聊一会儿。", "Catch up with friends.");
        BrandPrivacy.Text = T("语音和消息端到端加密", "End-to-end encrypted voice and messages");
        BrandMuted.Text = T("加入房间时默认静音", "Join with your microphone muted");
        void WelcomeAction(Button button, string icon, string label)
        {
            button.Content = Line(new TextBlock { Text = label, VerticalAlignment = VerticalAlignment.Center }, Glyph(icon, 15));
            Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(button, label);
        }
        WelcomeAction(WelcomeSettings, "\uE713", T("设置", "Settings"));
        WelcomeAction(WelcomeExit, "\uE7E8", T("退出", "Exit"));
        RoomsItem.Content = T("房间", "Rooms");
        StageItem.Content = T("当前通话", "Current call");
        FriendsItem.Content = T("好友", "Friends");
        AdminItem.Content = T("空间管理", "Administration");
        ProfileItem.Content = T("我的账号", "My account");
        SettingsItem.Content = T("设置", "Settings");
        SoundButton.Label = T("声音与麦克风", "Sound and microphone");
        RoundButton.Label = T("房间与换钥", "Room and keys");
        if (state is null) return;
        ResetLocalizedViews();
        UpdateShell();
        if (Online) Navigate(section, true);
        else RenderAccess();
    }

    private async Task Start()
    {
        try
        {
            DesktopStorage.CheckPath(starting: true);
            Directory.CreateDirectory(Storage);
            App.Protocol = new ProtocolClient(Storage, Storage, OnNotification, action => DispatcherQueue.TryEnqueue(() => action()));
            ConfigureAudio();
            clock.Start();
            AcceptState(await Rpc("state"));
        }
        catch (Exception e) when (e is not OperationCanceledException) { EngineStopped(e.Message); }
    }

    // Generation boundaries keep file pickers, delayed RPCs and confirmations
    // from crossing logout, replacement of the active identity, or a screen lock.
    private async Task<JsonNode?> Rpc(string op, object? args = null)
    {
        var owner = sessionNumber;
        if (closed || locking || lockedByOS || stopped) throw new OperationCanceledException();
        var reply = await (protocol ?? throw new IOException("PROTOCOL_STOPPED")).Send(op, args);
        RequireSession(owner);
        return reply;
    }
    private void RequireSession(int owner)
    {
        if (closed || stopped || locking || lockedByOS || owner != sessionNumber) throw new OperationCanceledException();
    }
    private void RequireEntry(string entry, int owner)
    {
        RequireSession(owner);
        if (entry.Length == 0 || entry != Entry) throw new OperationCanceledException();
    }
    private async Task Run(Func<Task> action, bool progress = true)
    {
        if (closed) return;
        if (progress) { workingCount++; UpdateProgress(); }
        var owner = sessionNumber;
        try { await action(); }
        catch (OperationCanceledException) { }
        catch (Exception e)
        {
            if (closed || owner != sessionNumber || lockedByOS || stopped) return;
            if (e.Message == "AUDIO_INPUT_FAILED") MicrophoneIssue();
            else Notice(Error(e is CryptographicException ? "HELLO_KEY_UNAVAILABLE" : e.Message), InfoBarSeverity.Error);
        }
        finally
        {
            if (progress) { workingCount--; UpdateProgress(); }
        }
    }
    internal void UpdateProgress() => Working.Visibility = Visible(!closed && Dialogs.NoticeFor(XamlRoot) == null &&
        workingCount > (exchange?.Resume == null ? 0 : 1));
    private void Notice(string message, InfoBarSeverity severity = InfoBarSeverity.Informational, FrameworkElement? details = null)
    {
        if (closed || lockedByOS) return;
        var target = Dialogs.NoticeFor(XamlRoot) ?? Banner;
        target.Content = details;
        target.Message = message;
        target.Severity = severity;
        target.IsOpen = true;
        if (target == Banner) NoticeList.ChangeView(null, 0, null, true);
    }
    private void OnNotification(string kind, JsonNode? value)
    {
        if (closed) return;
        if (kind == "audio") { ReceiveAudio(value); return; }
        DispatcherQueue.TryEnqueue(() =>
        {
            if (closed) return;
            if (kind == "stopped") { EngineStopped(value?.ToString() ?? "PROTOCOL_STOPPED"); return; }
            if (stopped || locking || lockedByOS) return;
            switch (kind)
            {
                case "clock": ShowClock(value); break;
                case "session": AcceptState(value); break;
                case "identity" when Online:
                    me = value; UpdateShell(); RefreshProfile(); break;
                case "lobby" when Online:
                    SetLobby(value); LobbyUpdated(); break;
                case "friends" when Online:
                    directory = SessionOrder.Latest(directory, value); FriendsUpdated(); break;
                case "verification": VerificationEvent(value); break;
                case "room" when Online: UpdateCall(value); break;
                case "chat" when Online && Entry != "" && value.Str("entry") == Entry: AppendMessage(value!); break;
                case "cacheCleared" when Online && Entry != "" && value.Str("entry") == Entry: CacheCleared(); break;
                case "file" when Online && Entry != "" && value.Str("entry") == Entry: TransferUpdated(value!); break;
                case "left" when call != null && value.Str("entry") == Entry:
                    EndCall();
                    if (value.Str("reason").Length > 0) Notice(Error(value.Str("reason")), InfoBarSeverity.Warning);
                    break;
                case "warning": Notice(Error(value.Str("error")), InfoBarSeverity.Warning); break;
            }
        });
    }

    private void SetLobby(JsonNode? next)
    {
        var old = lobby?["profile"];
        lobby = SessionOrder.Latest(lobby, next);
        if (me is null || lobby is null) return;
        // An avatar edit can finish before the next lobby event.
        if (old != null && old.Str("account") == CurrentUser && old.Num("revision") > lobby["profile"].Num("revision"))
            lobby["profile"] = old.DeepClone();
        if (lobby["profile"] is { } profile) me["name"] = profile.Str("name");
        UpdateWorkspaceIdentity();
    }

    private void AcceptState(JsonNode? next)
    {
        if (closed || stopped || locking || lockedByOS || next is null || !order.Advance(next)) return;
        var wasOnline = me != null;
        if (wasOnline != (next["me"] != null)) LinkNotice.IsOpen = false;
        if (wasOnline && (next?["me"].Str("id") != me.Str("id") || next.Str("scope") != state.Str("scope"))) ResetSession();
        state = next;
        me = state?["me"];
        if (state?["clock"] is { } reading) ShowClock(reading);
        SetLobby(state?["lobby"]);
        directory = SessionOrder.Latest(directory, state?["directory"]);
        UpdateShell();
        if (!Online)
        {
            RenderAccess();
            if (!state.Bool("reconnecting") && !state.Bool("expired") && state.Str("reason").Length != 0)
                Notice(Error(state.Str("reason")), InfoBarSeverity.Warning);
        }
        else if (section.Length == 0)
        {
            Access.Content = null;
            Banner.IsOpen = false;
            nextRefresh = AudioService.Now + 60_000;
            Navigate("rooms");
            FriendsUpdated();
            AccountReminders();
        }
        else
        {
            LobbyUpdated();
            FriendsUpdated();
        }
        ResumeCallback();
    }

    private void UpdateShell()
    {
        RefreshClock();
        UpdateWorkspaceIdentity();
        Welcome.Visibility = Visible(!Online);
        Nav.Visibility = Visible(Online);
        Owner.SetWorkspaceChrome(Online);
        StageItem.Visibility = Visible(Online && call != null);
        AdminItem.Visibility = Visible(Online && me.Bool("admin"));
        UpdateAccountBadges();
        Dock.Visibility = Visible(Online && call != null);
        if (!Online) { ServiceNotice.IsOpen = Invitation.IsOpen = false; FriendsItem.InfoBadge = null; return; }
        if (call != null) UpdateDock();
        UpdateNotices();
    }
    private void UpdateWorkspaceIdentity()
    {
        WorkspaceIdentity.Visibility = Visible(Online && Nav.IsPaneOpen);
        var profile = Online ? lobby?["profile"] ?? me : null;
        string key = profile == null ? "" : $"{profile.Str("account")}/{profile.Str("avatar")}/{MemberName(profile)}";
        if (WorkspacePortrait.Tag as string != key)
        {
            WorkspacePortrait.Tag = key;
            WorkspacePortrait.Content = profile == null ? null : Portrait(profile, 42);
        }
        WorkspaceName.Text = profile == null ? "" : MemberName(profile);
        string origin = Online ? (state?["site"]).Str("origin") : "";
        WorkspaceSite.Text = origin.StartsWith("https://", StringComparison.Ordinal) ? origin[8..] : origin;
        Label(WorkspaceIdentity, profile == null ? "" : $"{ProfileItem.Content} · {WorkspaceName.Text}\n{origin}");
    }
    private void UpdateNotices()
    {
        var maintenance = lobby?["maintenance"];
        ServiceNotice.IsOpen = Online && maintenance.Bool("active");
        if (ServiceNotice.IsOpen)
        {
            var end = maintenance.Num("end");
            var timing = end > UnixNow ? T($"预计至 {LocalTime(end)}", $"Planned until {LocalTime(end)}") :
                T("等待管理员结束", "Waiting for the administrator to end maintenance");
            ServiceNotice.Message = T($"站点维护中，暂停加入房间和发送新附件。{timing}。", $"Maintenance pauses room entry and new uploads. {timing}.");
        }
        UpdateInvitations();
    }
    private string CertificateTime(long expiry) => expiry is > 0 and <= 253402300799
        ? DateTimeOffset.FromUnixTimeSeconds(expiry).ToLocalTime().ToString("yyyy-MM-dd HH:mm:ss zzz", DisplayCulture) : "—";
    private void UpdateAccountBadges()
    {
        int count = Online ? me.List("reviews").Count : 0;
        if (count == 0) ProfileItem.InfoBadge = null;
        else if (ProfileItem.InfoBadge is { } review) review.Value = count;
        else ProfileItem.InfoBadge = new InfoBadge { Value = count };
        bool due = Online && DesktopText.CertificateDue(me.Bool("admin"), me.Num("expiry"), UnixNow);
        if (due && AdminItem.InfoBadge == null) AdminItem.InfoBadge = new InfoBadge { Value = 1 };
        else if (!due) AdminItem.InfoBadge = null;
    }
    private void AccountReminders()
    {
        if (me.List("reviews").Count > 0)
            Notice(T("有新授权的个人设备待核对，请打开「我的账号」。", "Review newly authorized devices in My account."), InfoBarSeverity.Warning);
    }
    private void LobbyUpdated()
    {
        UpdateNotices();
        RefreshLobby();
        RefreshContacts();
        RefreshProfile();
        AdminLobbyUpdated();
        if (call != null) { UpdateDock(); RefreshStage(); }
    }
    internal void TogglePane() { if (Online) Nav.IsPaneOpen = !Nav.IsPaneOpen; }

    private void Navigate(string target, bool force = false)
    {
        if (!Online) return;
        if (target == "stage" && call is null || target == "admin" && !me.Bool("admin")) target = "rooms";
        if (!force && target == section) return;
        bool changed = section != target;
        if (section == "rooms" && target != section) CancelRoomCheck();
        if (target != section) protocol?.Notify("logs", new { action = target });
        changingPage = true;
        try
        {
            section = target;
            Nav.SelectedItem = target switch
            {
                "stage" => StageItem, "admin" => AdminItem, "friends" => FriendsItem,
                "profile" => ProfileItem, "settings" => SettingsItem, _ => RoomsItem
            };
            if (Nav.DisplayMode != NavigationViewDisplayMode.Expanded) Nav.IsPaneOpen = false;
            Surface.Content = target switch
            {
                "stage" => StageView(), "admin" => AdministrationView(), "friends" => FriendsView(),
                "profile" => ProfileView(), "settings" => SettingsView(), _ => RoomsView()
            };
        }
        finally { changingPage = false; }
        if (changed) Reveal(Surface);
        UpdateActivityTimer();
        RefreshClock();
        UpdateDock();
    }
    private void FocusSearch()
    {
        if (section == "friends") friendQuery?.Focus(FocusState.Keyboard);
        else if (section == "admin" && adminQuery?.Visibility == Visibility.Visible) adminQuery.Focus(FocusState.Keyboard);
        else
        {
            CancelRoomCheck();
            Navigate("rooms");
            showingDetail = false;
            roomColumns?.Fit(false, roomList?.Items.Count == 0);
            roomQuery?.Focus(FocusState.Keyboard);
        }
    }
    private void Tick()
    {
        UpdateUnlockActivity();
        TryLaunchLogin();
        if (!Online) return;
        UpdateAccountBadges();
        if (call != null) TickCall();
        if (section == "friends") RefreshRoomVerifications();
        if (validDirectoryUntil > 0 && AudioService.Now >= validDirectoryUntil) { validDirectoryUntil = 0; RefreshContacts(true); }
        if (AudioService.Now >= nextRefresh && !statusBusy)
        {
            nextRefresh = AudioService.Now + 60_000;
            if (ServiceNotice.IsOpen) UpdateNotices();
            if (Owner.IsForeground) _ = Run(Refresh, false);
        }
    }
    private async Task Refresh()
    {
        if (!Online || statusBusy) return;
        statusBusy = true;
        try { AcceptState(await Rpc("refresh")); }
        finally { statusBusy = false; }
    }
    internal void WindowActivity()
    {
        UpdateActivityTimer();
        UpdateUnlockActivity();
        if (!loaded || closed || !Owner.AtFront()) return;
        ResumeCallback();
        if (!Online) return;
        CheckRead();
        if (AudioService.Now + 30_000 > nextRefresh)
        {
            nextRefresh = AudioService.Now + 60_000;
            _ = Run(Refresh, false);
        }
    }
    private void ResetSession()
    {
        sessionNumber++;
        DisarmLaunch();
        EntryNotice.IsOpen = false;
        EntryNotice.ActionButton = null;
        InterruptUnlock();
        CancelVerificationUI();
        Dialogs.Dismiss(XamlRoot);
        Banner.IsOpen = Invitation.IsOpen = ServiceNotice.IsOpen = LinkNotice.IsOpen = false;
        LinkNotice.ActionButton = null;
        Banner.Message = ServiceNotice.Message = Invitation.Message = "";
        Invitation.ActionButton = null;
        section = "";
        state = me = lobby = directory = null;
        Surface.Content = Access.Content = null;
        EndCall();
        ResetLocalizedViews();
        ClearSessionViews();
        avatars.Clear();
        UpdateShell();
    }
    private void EngineStopped(string reason)
    {
        if (closed || stopped) return;
        stopped = true;
        clock.Stop();
        ResetSession();
        Access.Content = Stack(Heading(T("需要重新打开 Chirp", "Please restart Chirp"), 26),
            Secondary(Error(reason)), ActionButton(T("退出", "Exit"), App.Quit, true));
        UpdateShield();
    }
    internal void Detach()
    {
        if (closed) return;
        closed = true;
        clock.Stop();
        ResetSession();
    }
    internal async Task Shutdown()
    {
        if (protocol is null || stopped) return;
        try { await protocol.Send("shutdown").WaitAsync(TimeSpan.FromSeconds(3)); }
        catch (Exception e) when (e is IOException or TimeoutException or InvalidOperationException) { }
    }
}
