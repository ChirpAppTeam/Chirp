using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;

namespace Chirp;

public sealed partial class MainPage
{
    private Grid? stagePage;
    private Columns? stageColumns;
    private Grid? seatList;
    private TextBlock? stageName, stageStatus, compactRoom, seatsHeading;
    private CallAction? micButton, listenButton, chatButton, leaveButton;
    private JoiningPanel? joiningPanel;
    private ProgressRing? stageCountdown;
    private ToggleButton? seatsTab, chatTab;
    private ContentDialog? roomDialog;
    private readonly Dictionary<string, Seat> seats = new();
    private bool preferChat, hideWideChat;
    private long roomSnapshotAt;
    private bool HasPermit => RoomSecurity.Permitted(CurrentCall, AudioService.Now);
    private static string PanelTime(long milliseconds)
    {
        var seconds = Math.Max(0, (milliseconds + 999) / 1000);
        return $"{seconds / 60}:{seconds % 60:00}";
    }
    private string Phase(JsonNode? value) => value.Str("status") switch
    {
        "queued" when value.Bool("retrying") => T("等待重试", "Awaiting retry"),
        "queued" => T("排队进入", "Queued"),
        "checking" => T("正在检查通信资格", "Checking access"),
        "preparing" => T("正在建立群组密钥", "Establishing group keys"),
        "waitingPermit" when routeSuspended || call.Bool("interrupted") => T("声音已暂停", "Audio interrupted"),
        "waitingPermit" when readiness.Recovering => T("正在恢复语音", "Restoring audio"),
        "waitingPermit" when RotationPresentation.Switching(call, AudioService.Now) =>
            T("正在换钥", "Switching keys"),
        "waitingPermit" => T("等待内容许可", "Waiting for permission"),
        "active" when !HasPermit => T("许可暂停", "Permission paused"),
        "active" when routeSuspended || call.Bool("interrupted") => T("声音已暂停", "Audio interrupted"),
        "active" when readiness.Delayed => T("语音连接较慢", "Audio delayed"),
        "active" when !MediaOpen || !readiness.Started => T("连接语音中", "Connecting audio"),
        "active" when MicLive && !audio.Listen => T("麦克风已开，未收听", "Mic on, not listening"),
        "active" when call.Bool("exhausted") => T("等待换钥后发言", "Waiting for new voice keys"),
        "active" => T("通话中", "In call"),
        _ => T("正在申请位置", "Requesting a place")
    };
    private string CallStatus()
    {
        var view = CurrentCall;
        if (view == null) return "";
        if (!view.Bool("formal")) return T("正在候场", "Waiting to join");
        var status = !readiness.Started && !routeSuspended && !view.Bool("interrupted") &&
            view.Str("status") is "preparing" or "waitingPermit" ? T("正在连接语音…", "Connecting audio…") : Phase(view);
        if (CanMute && !MicLive) status += MicPendingText;
        var count = view.List("peers").Count;
        status += T($" · {count} 人", $" · {count} in room");
        var elapsed = AudioService.Now - view.Num("sampledAt");
        var preparing = view.Rows("waiting").Where(w => !w.Bool("self") && w.Num("remaining") > elapsed).ToArray();
        if (preparing.Length > 0)
        {
            status += T($" · {preparing.Length} 人正在加入", $" · {preparing.Length} joining");
            if (preparing.Any(w => w.Bool("retrying"))) status += T("（重试中）", " (retrying)");
        }
        return status;
    }

    private void UpdateDock()
    {
        RefreshVerificationControls();
        Owner.UpdateTrayStatus();
        if (call == null || !Online) return;
        var count = UnreadCount;
        if (roomUnread != count) RefreshLobby();
        if (micButton == null || listenButton == null || chatButton == null || leaveButton == null) return;
        var listen = audio.Listen && CurrentCall.Bool("listening");
        micButton.Update(MicAction, CanMute || CanOpenMic, MicLive ? "\uE720" : "\uEC54");
        listenButton.Update(listen ? T("停止收听", "Deafen") : T("收听", "Listen"),
            !changingListening && !routeSuspended && !call.Bool("interrupted") && call.Bool("formal"), listen ? "\uE767" : "\uE74F");
        bool chatOn = section == "stage" && stageColumns?.RightVisible == true;
        var chatLabel = chatOn ? T("收起聊天", "Hide chat") : T("聊天", "Chat");
        chatButton.Update(count == 0 ? chatLabel : $"{chatLabel} ({count})", call.Bool("formal"));
        leaveButton.Update(T("离开", "Leave"), true);
    }
    private void UpdateCall(JsonNode? value)
    {
        if (value == null || value.Str("entry") == "" || !Online) return;
        if (joining is { Reserving: true, Cancelled: false } attempt && attempt.Login == sessionNumber &&
            value.Str("room") == attempt.Target && value.Str("entry") != attempt.Previous)
        {
            if (attempt.Receipt is { } receipt && !receipt.Matches(sessionNumber, value)) return;
            if (value.Str("entry") == attempt.Snapshot.Str("entry") &&
                value.Num("leaseRevision") < attempt.Snapshot.Num("leaseRevision")) return;
            attempt.Snapshot = value;
            if (value.Bool("interrupted")) RevokeEntryMic();
            FinishEntry(attempt);
            return;
        }
        if (callMic == null || !callMic.Matches(sessionNumber, value)) return;
        var first = call == null;
        if (first)
        {
            Volatile.Write(ref mayCapture, false);
            audio.CancelTest();
            audio.BeginEntry(value.Str("entry"));
        }
        // Also covers snapshots read before the enter receipt was dispatched.
        // Never reapply an older projection over the reader's current lease.
        if (!routeSuspended && !audio.Renew(value, dispatched: true))
        {
            ApplyAudio();
            if (first || CurrentCall == call) return;
        }
        value = audio.Latest(value)!;
        if (!first && call?["security"].Str("session") != value["security"].Str("session"))
        {
            StopCues();
            presence.Reset();
            audio.KeepAlerts(0);
        }
        call = value;
        RefreshSecurity();
        audio.KeepAlerts(securityView.Level is "solo" or "unsafe" ? 0 : value["security"].Num("rosterRevision"));
        roomSnapshotAt = Math.Min(value.Num("sampledAt"), AudioService.Now);
        if (first)
        {
            UpdateShell();
            if (routeSuspended) protocol?.Notify("interrupt", new { entry = Entry, enabled = true });
            Navigate("stage");
        }
        ApplyAudio();
        ObserveAudio();
        TryJoinMic();
        UpdateDock();
        NotifyPresence();
        UpdateInvitations();
        RefreshLobby();
        RefreshStage();
    }
    private void EndCall()
    {
        callMic = null;
        ClearAudio();
        bool wasOnStage = section == "stage";
        if (roomDialog?.IsLoaded == true) roomDialog.Hide();
        roomDialog = null;
        call = null;
        RefreshContacts();
        RefreshSecurity();
        RefreshVerificationControls();
        Owner.UpdateTrayStatus();
        UpdateInvitations();
        readiness = new();
        ClearTranscript();
        DropStage();
        preferChat = hideWideChat = false;
        if (Online && wasOnStage) Navigate("rooms");
        if (loaded && !closed) UpdateShell();
        RefreshLobby();
        if (Online && joining != null) FinishEntry(joining);
    }
    private void DropStage()
    {
        activityClock.Stop();
        seats.Clear();
        stagePage = null;
        stageColumns = null;
        stageName = stageStatus = compactRoom = seatsHeading = null;
        micButton = listenButton = chatButton = leaveButton = null;
        audioNotice = null;
        audioAction = "";
        seatList = null;
        announcement = null;
        joiningPanel = null;
        stageCountdown = null;
        seatsTab = chatTab = null;
    }
    private void TickCall()
    {
        RefreshSecurity();
        if (CanMute || audio.HasInput && !audio.TestBusy) ApplyAudio();
        KeepRoomOutput();
        ObserveAudio();
        TryJoinMic();
        NotifyPresence();
        RefreshStage();
        if (UnreadCount > 0 && ChatVisible) CheckRead();
        UpdateDock();
    }
    private void ToggleChat()
    {
        if (call == null || !call.Bool("formal")) return;
        if (section != "stage" || stageColumns?.RightVisible != true) { ShowChat(); return; }
        hideWideChat = stageColumns.Wide;
        SelectCallTab(false);
        chatButton?.Control.Focus(FocusState.Keyboard);
    }
    private void ShowChat()
    {
        if (call == null || !call.Bool("formal")) return;
        hideWideChat = false;
        preferChat = true;
        Navigate("stage");
        SelectCallTab(true);
        DispatcherQueue.TryEnqueue(() => { if (ChatVisible) composer?.Focus(FocusState.Keyboard); });
    }
    private void SelectCallTab(bool chat)
    {
        if (stageColumns == null || chatTab == null || seatsTab == null) return;
        var previous = stageColumns.RightVisible;
        preferChat = chat && call.Bool("formal");
        if (preferChat) hideWideChat = false;
        stageColumns.Fit(preferChat, hideWideChat || !call.Bool("formal"));
        if (previous != stageColumns.RightVisible && stageColumns.Host.IsLoaded && section == "stage")
            Reveal(stageColumns.Host, 5, 170);
        seatsTab.IsChecked = !preferChat;
        chatTab.IsChecked = preferChat;
        chatTab.IsEnabled = call.Bool("formal");
        if (preferChat) CheckRead();
        UpdateActivityTimer();
        UpdateDock();
    }
    private sealed record CallAction(Button Control, FontIcon Icon, TextBlock Caption)
    {
        internal void Update(string caption, bool enabled, string? glyph = null)
        {
            if (glyph != null && Icon.Glyph != glyph) Icon.Glyph = glyph;
            if (Control.IsEnabled != enabled) Control.IsEnabled = enabled;
            if (Caption.Text == caption) return;
            Caption.Text = caption;
            Label(Control, caption);
        }
    }

    private Grid CallControls()
    {
        var bar = Identify(new Grid { MaxWidth = 480, ColumnSpacing = 16, VerticalAlignment = VerticalAlignment.Center }, "CallBar");
        var group = new Grid { Style = Design("ChirpCallGroup") };
        bar.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(3.4, GridUnitType.Star) });
        bar.ColumnDefinitions.Add(new ColumnDefinition());
        bar.Children.Add(group);
        static CallAction Add(string id, string glyph, string style = "ChirpCallAction")
        {
            var icon = Glyph(glyph, 17);
            var caption = new TextBlock { VerticalAlignment = VerticalAlignment.Center, TextTrimming = TextTrimming.CharacterEllipsis };
            var pair = Line(caption, icon);
            pair.ColumnSpacing = 7;
            var button = Identify(new Button { Content = pair, Style = Design(style) }, id);
            return new CallAction(button, icon, caption);
        }
        micButton = Add("MicButton", "\uEC54", "ChirpMicAction");
        listenButton = Add("ListenButton", "\uE767");
        chatButton = Add("ChatButton", "\uE8BD");
        leaveButton = Add("LeaveButton", "\uE778", "ChirpLeaveCall");
        var actions = new[] { micButton, listenButton, chatButton, leaveButton };
        foreach (var action in actions[..3])
        {
            int index = group.ColumnDefinitions.Count;
            group.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(index == 0 ? .82 : 1, GridUnitType.Star) });
            Grid.SetColumn(action.Control, index);
            group.Children.Add(action.Control);
            if (index == 0) continue;
            var edge = Rule();
            edge.Height = 18;
            edge.Width = 1;
            edge.HorizontalAlignment = HorizontalAlignment.Left;
            edge.IsHitTestVisible = false;
            Grid.SetColumn(edge, index);
            group.Children.Add(edge);
        }
        Grid.SetColumn(leaveButton.Control, 1);
        bar.Children.Add(leaveButton.Control);
        var boundMic = callMic;
        micButton.Control.Click += async (_, _) => { if (boundMic == callMic) await Run(ToggleMic); };
        listenButton.Control.Click += async (_, _) => await Run(ToggleListening);
        chatButton.Control.Click += (_, _) => ToggleChat();
        leaveButton.Control.Click += async (_, _) => await Run(Leave);
        bar.SizeChanged += (_, args) =>
        {
            var showLabels = args.NewSize.Width >= (english ? 408 : 382) * systemUI.TextScaleFactor;
            foreach (var action in actions)
            {
                action.Caption.Visibility = Visible(showLabels);
                ((Grid)action.Control.Content).ColumnSpacing = showLabels ? 7 : 0;
            }
        };
        return bar;
    }

    private Grid StageView()
    {
        if (stagePage != null) { RefreshStage(); return stagePage; }
        stageName = Heading(RoomName(call.Str("room")), 26);
        stageName.MaxLines = 2;
        stageName.TextTrimming = TextTrimming.CharacterEllipsis;
        stageName.Style = Design("ChirpOnCover");
        stageName.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
        stageStatus = Identify(Text(CallStatus(), 14, "ChirpOnCover"), "CallStatus");
        var heading = Stack(stageName, stageStatus);
        heading.Spacing = 6;
        heading.VerticalAlignment = VerticalAlignment.Center;
        var cover = Cover(SceneFor(call.Str("room")), heading, 116, room: true);
        cover.CornerRadius = new CornerRadius(0);
        cover.SizeChanged += (_, args) =>
        {
            var width = args.NewSize.Width;
            heading.Margin = new Thickness(0, 0, width * (width < 405 ? .28 : .36), 0);
        };
        stageCountdown = RotationRing(20);
        AutomationProperties.SetAccessibilityView(stageCountdown, AccessibilityView.Raw);
        var keys = Identify(Tool(stageCountdown, T("房间与换钥", "Room and keys"), RoundDetails), "StageKeys");
        seatsTab = Identify(new ToggleButton { Content = T("成员", "People"), IsChecked = !preferChat }, "ShowPeople");
        chatTab = Identify(new ToggleButton { Content = T("聊天", "Chat"), IsChecked = preferChat }, "ShowChat");
        seatsTab.Click += (_, _) => SelectCallTab(false);
        chatTab.Click += (_, _) => SelectCallTab(true);
        var tabs = new Grid { ColumnSpacing = 8 };
        tabs.ColumnDefinitions.Add(new ColumnDefinition());
        tabs.ColumnDefinitions.Add(new ColumnDefinition());
        Grid.SetColumn(chatTab, 1);
        foreach (var tab in new[] { seatsTab, chatTab })
        {
            tab.HorizontalAlignment = HorizontalAlignment.Stretch;
            tab.MinHeight = 36;
            tab.CornerRadius = new CornerRadius(4);
            tabs.Children.Add(tab);
        }
        seatsHeading = Heading(T("成员", "People"), 18);
        seatList = new Grid();
        seatList.Loaded += (_, _) => UpdateActivityTimer();
        seatList.Unloaded += (_, _) => UpdateActivityTimer();
        audioNotice = Identify(new InfoBar { IsClosable = false, Severity = InfoBarSeverity.Warning }, "AudioNotice");
        var rows = Split(audioNotice, seatList);
        rows.RowSpacing = 0;
        var people = Scroll(rows);
        people.SizeChanged += (_, args) =>
        {
            rows.MinHeight = args.NewSize.Height;
            ArrangeSeats();
        };
        rows.SizeChanged += (_, args) =>
        {
            if (args.NewSize.Width != args.PreviousSize.Width) ArrangeSeats();
        };
        var toolbar = Line(new Grid { Children = { seatsHeading, tabs } }, trailing: keys);
        compactRoom = Heading("", 16);
        compactRoom.MaxLines = 1;
        compactRoom.TextTrimming = TextTrimming.CharacterEllipsis;
        compactRoom.Margin = new Thickness(16, 6, 16, 6);
        announcement = BuildSecurityStrip();
        var header = Stack(cover, compactRoom, announcement.Bar);
        header.Spacing = 0;
        var controls = CallControls();
        var chatView = ChatView();
        static double MemberWidth(double width)
        {
            // Keep chat at 75% of its former width, including beyond the old roster cap.
            var previousChatWidth = width - Math.Min(width * .42, 450);
            return width - previousChatWidth * .75;
        }
        var layout = stageColumns = new Columns(toolbar, people, chatView.Page, 760, MemberWidth, (controls, chatView.Editor));
        layout.Host.Style = Design("ChirpRoomPane");
        stagePage = Split(header, layout.Host);
        stagePage.Style = Design("ChirpRoomWorkspace");
        stagePage.RowSpacing = 0;
        stagePage.SizeChanged += (_, args) =>
        {
            if (layout != stageColumns) return;
            var height = args.NewSize.Height;
            RenderSecurity();
            cover.Visibility = Visible(height >= 494);
            cover.MinHeight = Math.Clamp(height * .17, 100, 148);
            compactRoom.Visibility = Visible(height < 494);
            controls.Margin = height < 390 ? new Thickness(10, 4, 10, 4) : new Thickness(16, 14, 16, 14);
        };
        layout.Host.SizeChanged += (_, _) =>
        {
            if (layout != stageColumns) return;
            tabs.Visibility = Visible(!layout.Wide);
            seatsHeading.Visibility = Visible(layout.Wide);
            toolbar.Padding = !layout.Wide && layout.Host.ActualHeight < 420 ?
                new Thickness(16, 6, 12, 6) : new Thickness(20, 10, 12, 10);
            UpdateActivityTimer();
            UpdateDock();
            if (layout.RightVisible) CheckRead();
        };
        SelectCallTab(preferChat);
        RefreshStage();
        return stagePage;
    }
    // Smooth the small countdown and poll decoded audio while the stage is
    // visible. Room snapshots arrive about once a second and can miss a word.
    private readonly DispatcherTimer activityClock = new() { Interval = TimeSpan.FromMilliseconds(100) };
    private void UpdateActivityTimer()
    {
        bool visible = !closed && section == "stage" && Owner.IsForeground &&
            seatList?.IsLoaded == true && stageColumns?.LeftVisible == true && call.Bool("formal") && !locking && !lockedByOS;
        if (!visible) activityClock.Stop();
        else if (!activityClock.IsEnabled) activityClock.Start();
    }

    private void ArrangeSeats()
    {
        if (seatList is not { Parent: Grid host } grid) return;
        int count = grid.Children.Count;
        if (count == 0 || host.ActualWidth <= 0) return;
        const double gap = 12;
        var inset = host.ActualWidth < 420 ? 12 : 20;
        int capacity = Math.Max(1, (int)((host.ActualWidth - 2 * inset + gap) / (148 * systemUI.TextScaleFactor + gap)));
        int rows = (count + capacity - 1) / capacity;
        // Balance the rows (four people at a three-column width form a 2×2 grid).
        int columns = (count + rows - 1) / rows;
        grid.MaxWidth = columns * 244 + (columns - 1) * gap;
        grid.Margin = new Thickness(inset, 4, inset, 16);
        grid.VerticalAlignment = rows == 1 ? VerticalAlignment.Center : VerticalAlignment.Top;
        grid.RowSpacing = grid.ColumnSpacing = gap;
        while (grid.RowDefinitions.Count > rows) grid.RowDefinitions.RemoveAt(grid.RowDefinitions.Count - 1);
        while (grid.RowDefinitions.Count < rows) grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        double minHeight = Math.Clamp(Math.Floor((host.MinHeight - 20 + gap) / rows) - gap, 0, 182);
        foreach (var row in grid.RowDefinitions) row.MinHeight = minHeight;
        // Two tracks per seat allow a short last row to be centered by half a seat.
        while (grid.ColumnDefinitions.Count > 2 * columns) grid.ColumnDefinitions.RemoveAt(grid.ColumnDefinitions.Count - 1);
        while (grid.ColumnDefinitions.Count < 2 * columns) grid.ColumnDefinitions.Add(new ColumnDefinition());
        for (int i = 0; i < count; i++)
        {
            var item = (Border)grid.Children[i];
            var row = i / columns;
            int offset = row == rows - 1 ? columns * rows - count : 0;
            Grid.SetRow(item, row);
            Grid.SetColumn(item, 2 * (i % columns) + offset);
            Grid.SetColumnSpan(item, 2);
        }
    }

    private Grid SeatPortrait(JsonNode row, Border ring, double size)
    {
        if (row.Bool("formal") && systemUI.AnimationsEnabled)
            ring.OpacityTransition = new ScalarTransition { Duration = TimeSpan.FromMilliseconds(120) };
        var face = row.Bool("confirmed") ? Portrait(row, size) : new PersonPicture { Width = size, Height = size };
        return new Grid { Width = size + 10, Height = size + 10, VerticalAlignment = VerticalAlignment.Center, Children = { face, ring } };
    }

    private sealed record Seat(Border Card, TextBlock Title, Button Info, Border Ring, FontIcon Microphone, FontIcon Speaker)
    {
        internal (bool Speaking, bool? Mic, bool? Listening, bool Pending)? Shown;
        internal JsonNode? Peer;
    }

    private Seat BuildSeat(JsonNode row)
    {
        var id = row.Str("id");
        var ring = new Border { Style = Design("ChirpVoiceRing"), Opacity = 0, IsHitTestVisible = false };
        var title = Heading("", 16);
        title.MaxLines = 1;
        title.TextTrimming = TextTrimming.CharacterEllipsis;
        title.TextAlignment = TextAlignment.Center;
        var mic = Identify(Glyph("", 16), "PeerMic_" + id);
        var speaker = Identify(Glyph("", 16), "PeerListening_" + id);
        var status = new StackPanel
        {
            Orientation = Orientation.Horizontal, HorizontalAlignment = HorizontalAlignment.Center,
            Spacing = 14, Children = { mic, speaker }
        };
        var body = Stack(SeatPortrait(row, ring, 58), title, status);
        body.Spacing = 7;
        body.Margin = new Thickness(10, 12, 10, 16);
        body.VerticalAlignment = VerticalAlignment.Center;
        var info = Identify(MemberInfoButton(id, MemberName(row)), "PeerDevice_" + id);
        info.HorizontalAlignment = HorizontalAlignment.Right;
        info.VerticalAlignment = VerticalAlignment.Top;
        info.Margin = new Thickness(4);
        var platform = Identify(PlatformBadge(row, compact: true), "PeerPlatform_" + id);
        platform.Visibility = Visible(row.Bool("confirmed"));
        platform.VerticalAlignment = VerticalAlignment.Top;
        platform.Margin = new Thickness(7);
        var card = Identify(new Border
        {
            Style = Design("ChirpVoiceSeat"), ContextFlyout = info.ContextFlyout,
            Child = new Grid { Children = { body, platform, info } }
        }, "PeerSeat_" + id);
        // Resolve theme changes before animating the next speaking transition.
        card.Loaded += (_, _) =>
        {
            if (systemUI.AnimationsEnabled)
                card.BackgroundTransition = new BrushTransition { Duration = TimeSpan.FromMilliseconds(135) };
        };
        card.Unloaded += (_, _) => card.BackgroundTransition = null;
        return new Seat(card, title, info, ring, mic, speaker);
    }

    // A tick can overtake a queued room notification. Use one installed
    // snapshot for the entire sweep, including expiry with no activity change.
    private void ActivityTick()
    {
        var view = CurrentCall;
        var now = AudioService.Now;
        if (view == null || !Online) return;
        if (roomDialog == null) RefreshRotation(now);
        if (view != displayedSecurity || now >= nextEvidence)
        {
            RefreshSecurity();
            RenderSecurity();
            UpdateDock();
            if (stageStatus != null) stageStatus.Text = CallStatus();
        }
        foreach (var seat in seats.Values) ShowActivity(seat, view, now, false);
    }

    private void ShowActivity(Seat seat, JsonNode? view, long now, bool refresh)
    {
        if (seat.Peer is not { } previous) return;
        var id = previous.Str("id");
        var row = view.Rows("peers").FirstOrDefault(p => p.Str("id") == id);
        var self = previous.Bool("self");
        bool live = self && MicLive;
        var speaking = !routeSuspended && RoomSecurity.MediaOpen(view, now) &&
            (self ? live && audio.Speaking : audio.PeerSpeaking(id));
        var (mic, listening) = self ? ((bool?)live, (bool?)(audio.Listen && view.Bool("listening"))) :
            RoomSecurity.Controls(view, row, now);
        var shown = (speaking, mic, listening, self && !live && CanMute);
        if (!refresh && seat.Shown == shown) return;
        seat.Shown = shown;
        if (seat.Ring.Opacity != (speaking ? 1 : 0)) seat.Ring.Opacity = speaking ? 1 : 0;
        var active = Design(speaking ? "ChirpVoiceActive" : "ChirpVoiceSeat");
        if (seat.Card.Style != active) seat.Card.Style = active;
        var micText = self && !live && CanMute
            ? callMic?.On == true ? T("发送暂停", "Sending paused") : T("等待开麦", "Waiting to unmute")
            : mic switch
            {
                true => T("麦克风已开", "Mic on"), false => T("麦克风已关", "Mic off"),
                null => T("麦克风状态未知", "Mic status unknown")
            };
        var listenText = listening switch
        {
            true => T("收听中", "Listening"), false => T("未收听", "Not listening"),
            null => T("收听状态未知", "Listening status unknown")
        };
        UpdateStatusIcon(seat.Microphone, mic, "\uE720", "\uEC54", micText, speaking);
        UpdateStatusIcon(seat.Speaker, listening, "\uE767", "\uE74F", listenText);
        var status = micText + " · " + listenText;
        if (speaking) status += T(" · 正在说话", " · Speaking");
        if (!self && audio.PeerVolume(row.Str("id")) == 0) status += T(" · 已在本机静音", " · Muted on this PC");
        if (AutomationProperties.GetHelpText(seat.Info) != status) AutomationProperties.SetHelpText(seat.Info, status);
    }

    private static void UpdateStatusIcon(FontIcon icon, bool? on, string enabled, string disabled, string label, bool speaking = false)
    {
        var glyph = on switch { true => enabled, false => disabled, null => "\uE9CE" };
        if (icon.Glyph != glyph) icon.Glyph = glyph;
        var style = Design(speaking ? "ChirpMintIcon" : on == true ? "ChirpToolIcon" : "ChirpQuietIcon");
        if (icon.Style != style) icon.Style = style;
        if (AutomationProperties.GetName(icon) != label) Label(icon, label);
    }
    private void RefreshStage()
    {
        if (stagePage == null || stageColumns == null || seatList == null || seatsHeading == null || call == null || !Online) return;
        if (displayedSecurity != CurrentCall || AudioService.Now >= nextEvidence) RefreshSecurity();
        RenderSecurity();
        var name = RoomName(call.Str("room"));
        if (stageName!.Text != name || ToolTipService.GetToolTip(stageName) == null)
        {
            stageName.Text = name;
            ToolTipService.SetToolTip(stageName, name);
        }
        bool formal = call.Bool("formal");
        stageStatus!.Visibility = Visible(formal);
        stageStatus.Text = formal ? CallStatus() : "";
        compactRoom!.Text = formal ? $"{name}  ·  {stageStatus.Text}" : name;
        ToolTipService.SetToolTip(compactRoom, compactRoom.Text);
        if (!formal)
        {
            if (joiningPanel == null)
            {
                joiningPanel = BuildJoiningPanel();
                Grid.SetRow(joiningPanel.View, 1);
                stagePage.Children.Remove(stageColumns.Host);
                stagePage.Children.Add(joiningPanel.View);
            }
            RefreshJoiningPanel(joiningPanel);
            return;
        }
        if (joiningPanel != null)
        {
            stagePage.Children.Remove(joiningPanel.View);
            joiningPanel = null;
            stagePage.Children.Add(stageColumns.Host);
            UpdateInvitations();
        }
        RefreshRotation(AudioService.Now);
        RefreshAudioNotice();
        if (audioNotice != null) audioNotice.Visibility = Visible(audioNotice.IsOpen);
        var view = CurrentCall!;
        long now = AudioService.Now;
        int count = view.List("peers").Count;
        seatsHeading.Text = T($"成员 · {count}", $"People · {count}");
        var present = new HashSet<string>();
        int position = 0;
        bool seatsChanged = false;
        foreach (var row in view.Rows("peers"))
        {
            var id = row.Str("id");
            var self = row.Bool("self");
            var key = $"{id}|{row.Bool("confirmed")}|{row.Str("platform")}|{row.Str("avatar")}|{row.Str("name")}|{IdentityDirectory.PrivateLabel(row)}";
            int index = position++;
            present.Add(key);
            if (!seats.TryGetValue(key, out var seat)) seat = seats[key] = BuildSeat(row);
            if (index >= seatList.Children.Count || seatList.Children[index] != seat.Card)
            {
                // The grid keeps its children while the Friends page is open,
                // even when a card has no visual parent.
                seatList.Children.Remove(seat.Card);
                seatList.Children.Insert(index, seat.Card);
                seatsChanged = true;
            }
            seat.Peer = row;
            seat.Title.Text = row.Bool("confirmed") ? MemberName(row) + (self ? T(" · 我", " · You") : "") :
                T("正在确认身份", "Confirming identity");
            ShowActivity(seat, view, now, true);
        }
        foreach (var key in seats.Keys.Where(k => !present.Contains(k)).ToArray())
        {
            seatList.Children.Remove(seats[key].Card);
            seats.Remove(key);
            seatsChanged = true;
        }
        if (seatsChanged) ArrangeSeats();
        chatTab!.Content = UnreadCount == 0 ? T("聊天", "Chat") : T($"聊天 ({UnreadCount})", $"Chat ({UnreadCount})");
        if (chatTab.IsEnabled != call.Bool("formal")) SelectCallTab(preferChat);
        UpdateActivityTimer();
        UpdateComposer();
    }
    private string Trust(string result) => result switch
    {
        "verified" => T("本机已核验", "Verified here"), "seen" => T("未核验", "Unverified"),
        "newDevice" => T("新设备 · 未核验", "New device · Unverified"),
        "blocked" => T("身份已阻止", "Identity blocked"),
        "unavailable" => T("授权不可用", "Unavailable"), _ => T("等待回报", "Pending")
    };
    private Task ReadInCall(string title, FrameworkElement content, Action update) =>
        InCallDialog(title, content, "", update);

    private async Task<bool> InCallDialog(string title, FrameworkElement content, string action,
        Action? update = null, Func<bool>? canConfirm = null, Func<bool>? current = null, bool danger = false, string? dismiss = null)
    {
        if (Entry == "" || roomDialog != null) return false;
        var entry = Entry;
        var owner = sessionNumber;
        var box = roomDialog = Dialogs.Box(XamlRoot, title, content,
            dismiss ?? (action == "" ? T("关闭", "Close") : T("取消", "Cancel")), action, false, danger: danger);
        bool Current() => entry == Entry && roomDialog == box && owner == sessionNumber && (current == null || current());
        bool Enabled() => Current() && (canConfirm == null || canConfirm());
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
        void RefreshDialog()
        {
            if (!Current())
            {
                timer.Stop();
                if (box.IsLoaded) box.Hide();
                return;
            }
            update?.Invoke();
            if (action != "") box.IsPrimaryButtonEnabled = Enabled();
        }
        box.Opened += (_, _) => RefreshDialog();
        box.PrimaryButtonClick += (_, args) => { if (!Enabled()) args.Cancel = true; };
        try
        {
            if (!Current()) return false;
            if (update != null || current != null || canConfirm != null)
            {
                RefreshDialog();
                timer.Tick += (_, _) => RefreshDialog();
                timer.Start();
            }
            var result = await Dialogs.Show(box);
            RequireEntry(entry, owner);
            if (!Current()) throw new IOException("RECIPIENTS_CHANGED");
            return result == ContentDialogResult.Primary && Enabled();
        }
        finally { timer.Stop(); if (roomDialog == box) roomDialog = null; }
    }
}
