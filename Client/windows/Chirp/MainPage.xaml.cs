using System.Globalization;
using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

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
    internal string TrayOpenLabel => T("打开 Chirp", "Open Chirp");
    internal string TrayExitLabel => T("退出 Chirp", "Exit Chirp");
    internal string TrayStatus => "Chirp" + (!Online || call == null ? "" :
        MicLive && !audio.Listen ? T(" · 麦克风已开，未收听", " · Mic on, not listening") :
        CanMute && !MicLive ? MicPendingText : "");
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
            // Only interactive content clears the caption. Both backgrounds reach the window edge.
            PagePanel.Padding = new Thickness(0, Owner.CaptionHeight, 0, 0);
            ApplyAppearance();
            FitWindow();
            await Run(Start);
        };
        SizeChanged += (_, _) => FitWindow();
        Nav.RegisterPropertyChangedCallback(NavigationView.IsPaneOpenProperty, (_, _) => FitNavigation());
        Nav.DisplayModeChanged += (_, _) => FitNavigation();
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
        ScanSite.Click += async (_, _) => await ImportSiteQr(CameraCode);
        OpenSiteImage.Click += async (_, _) => await ImportSiteQr(ImageCode);
        WorkspaceIdentity.Click += (_, _) => Navigate("profile");
        Invitation.CloseButtonClick += (_, _) => DispatcherQueue.TryEnqueue(() => UpdateInvitations());
        ReturnCall.Click += (_, _) => Navigate("stage");
        clock.Tick += (_, _) => Tick();
        activityClock.Tick += (_, _) =>
        {
            if (roomDialog == null) RefreshRotation(AudioService.Now);
            foreach (var seat in seats.Values) ShowActivity(seat, false);
        };
    }

    private void FitWindow()
    {
        NoticeList.MaxHeight = Math.Clamp(ActualHeight * .23, 110, 176);
        FitWelcome();
    }

    private void FitNavigation()
    {
        WorkspaceIdentity.Visibility = Visible(Online && Nav.IsPaneOpen);
        // Keep the pane footer in the layout so NavigationView can remeasure
        // its menu when the return button disappears.
        ReturnCall.Visibility = Visible(Online && call != null && section != "stage");
        if (ReturnCall.Visibility == Visibility.Collapsed) return;

        // Compact mode still has an icon rail. Only minimal mode hides it entirely.
        var inline = !Nav.IsPaneOpen && Nav.DisplayMode == NavigationViewDisplayMode.Minimal;
        var host = inline ? InlineCallHost : PaneCallHost;
        if (host.Children.Count == 0)
        {
            var previous = inline ? PaneCallHost : InlineCallHost;
            previous.Children.Remove(ReturnCall);
            host.Children.Add(ReturnCall);
        }
        var compact = !Nav.IsPaneOpen && !inline;
        // Clear the navigation toggle and its focus ring when the pane is hidden.
        ReturnCall.Margin = inline ? new Thickness(12, 48 - Owner.CaptionHeight, 12, 8) : new Thickness(8, 0, 8, 6);
        ReturnCall.Padding = compact ? new Thickness(10, 0, 10, 0) : new Thickness(12, 8, 12, 8);
        ReturnLabel.Visibility = Visible(!compact);
    }

    private void FitWelcome()
    {
        var wide = !Online && ActualWidth >= 900 && ActualHeight >= 570;
        ArtColumn.Width = wide ? new GridLength(1, GridUnitType.Star) : new GridLength(0);
        Art.Visibility = Visible(wide);
        if (Online) return;
        // Keep the ten-character slogan on one line at the narrow end of the split layout.
        BrandLine.FontSize = ActualWidth < 1024 ? 30 : 36;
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
        // Center the form against the full illustration, including the drag region.
        var offset = PagePanel.Padding.Top / 2;
        WelcomeBody.Padding = ActualHeight < 540 ? new Thickness(24, 12, 24, 16) : new Thickness(24, 24 - offset, 24, 28 + offset);
    }

    // Limit the crop of the square illustration so both wingtips stay clear of the fade.
    private void SizeTide(object sender, SizeChangedEventArgs args)
    {
        var size = args.NewSize;
        var first = double.IsNaN(Tide.Width) && size.Width > 0 && size.Height > 0;
        if (first) SettleArtwork((Canvas)sender, size.Width, size.Height);
        Tide.Width = size.Width;
        Tide.Height = Math.Min(size.Height, size.Width * 1.3);
        Canvas.SetTop(Tide, (size.Height - Tide.Height) / 2);
        // The canvas zooms on first display. Keep the clip fixed at the column boundary.
        Art.Clip = new Microsoft.UI.Xaml.Media.RectangleGeometry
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

    private void ApplyAppearance(string siteDraft = "")
    {
        english = DesktopText.English(DesktopStorage.GetInt("language", 0), Windows.System.UserProfile.GlobalizationPreferences.Languages);
        Language = english ? "en-US" : "zh-Hans";
        Owner.SetPreviewCaption(T("已隐藏窗口内容", "Preview hidden"));
        if (XamlRoot?.Content is FrameworkElement root) root.Language = Language;
        ApplyTheme();
        BrandLine.Text = T("为你的声音加一把锁。", "A lock for your voice.");
        BrandPrivacy.Text = T("语音和消息端到端加密", "End-to-end encrypted voice and messages");
        BrandPostQuantum.Text = T("基于后量子加密设计", "Designed with post-quantum encryption");
        Label(SiteQrMenu, T("使用二维码", "Use a QR code"));
        ScanSite.Text = T("扫码", "Scan");
        OpenSiteImage.Text = T("从图片导入", "Open image");
        var settings = T("设置", "Settings");
        WelcomeSettings.Content = Line(new TextBlock { Text = settings, VerticalAlignment = VerticalAlignment.Center }, Glyph("\uE713", 15));
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(WelcomeSettings, settings);
        RoomsItem.Content = T("房间", "Rooms");
        ReturnLabel.Text = T("返回房间", "Return to room");
        Label(ReturnCall, ReturnLabel.Text);
        FriendsItem.Content = T("好友", "Friends");
        AdminItem.Content = T("空间管理", "Administration");
        ProfileItem.Content = T("我的账号", "My account");
        SettingsItem.Content = SystemSettingsTitle;
        if (state is null) return;
        ResetLocalizedViews();
        UpdateShell();
        if (Online) Navigate(section, true);
        else RenderAccess(siteDraft);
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
                case "securityChanged" when Online && Entry != "" && value.Str("entry") == Entry:
                    if (roomHistory.TakeChange(call, value) is { } change) SecurityChanged(change);
                    break;
                case "chat" when Online && Entry != "" && value.Str("entry") == Entry: AppendMessage(value!); break;
                case "cacheCleared" when Online && Entry != "" && value.Str("entry") == Entry: CacheCleared(); break;
                case "file" when Online && Entry != "" && value.Str("entry") == Entry: TransferUpdated(value!); break;
                case "left" when value.Str("entry") != "" &&
                    (value.Str("entry") == Entry || value.Str("entry") == joining?.Entry):
                    if (value.Str("entry") == Entry) EndCall();
                    else if (joining is { } ended) ClearAttempt(ended);
                    if (value.Str("reason") is { Length: > 0 } reason)
                        Notice(Error(reason), reason is "TRUST_REPORT_INVALID" or
                            "IDENTITY_CHANGED" or "IDENTITY_BLACKLISTED" or "AUTHORIZATION_STALE" ? InfoBarSeverity.Error : InfoBarSeverity.Warning);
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
        Welcome.Visibility = WelcomeScroller.Visibility = Visible(!Online);
        Surface.Visibility = Visible(Online);
        if (Nav.IsPaneVisible != Online)
        {
            // An open but hidden pane can intercept the first click on the sign-in form.
            Nav.IsPaneVisible = Online;
            Nav.PaneDisplayMode = Online ? NavigationViewPaneDisplayMode.Auto : NavigationViewPaneDisplayMode.LeftMinimal;
            Nav.IsPaneOpen = Online && Nav.DisplayMode == NavigationViewDisplayMode.Expanded;
            Owner.SetCaptionLeftInset(Online ? Nav.CompactPaneLength : 0);
            FitWelcome();
        }
        UpdateWorkspaceIdentity();
        AdminItem.Visibility = Visible(Online && me.Bool("admin"));
        UpdateAccountBadges();
        FitNavigation();
        if (!Online) { ServiceNotice.IsOpen = Invitation.IsOpen = false; return; }
        if (call != null) UpdateDock();
        UpdateNotices();
    }
    private void UpdateWorkspaceIdentity()
    {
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
            ServiceNotice.Message = T($"服务器正在维护，暂时无法加入房间或发送新附件。{timing}。", $"Maintenance pauses room entry and new uploads. {timing}.");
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
                "stage" => null, "admin" => AdminItem, "friends" => FriendsItem,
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
        if (call != null) UpdateInvitations();
        FitNavigation();
        if (changed) Reveal(Surface);
        UpdateActivityTimer();
        RefreshClock();
        UpdateDock();
    }
    private void Tick()
    {
        UpdateUnlockActivity();
        TryLaunchLogin();
        if (!Online) return;
        UpdateAccountBadges();
        if (call != null) TickCall();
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
        invitationAlerts.Reset();
        Dialogs.Dismiss(XamlRoot);
        Banner.IsOpen = Invitation.IsOpen = ServiceNotice.IsOpen = LinkNotice.IsOpen = false;
        LinkNotice.ActionButton = null;
        Banner.Message = ServiceNotice.Message = Invitation.Message = "";
        Invitation.ActionButton = null;
        section = "";
        choosingSite = false;
        state = me = lobby = directory = null;
        Surface.Content = Access.Content = null;
        WelcomeFooter.Visibility = Visibility.Collapsed;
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
