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
    private StackPanel? waitingList;
    private TextBlock? stageName, stageStatus, compactRoom, seatsHeading, waitingSummary;
    private CallAction? micButton, listenButton, chatButton, leaveButton;
    private Expander? waitingRequests;
    private ProgressBar? waitingProgress;
    private ProgressRing? stageCountdown;
    private ToggleButton? seatsTab, chatTab;
    private ContentDialog? roomDialog;
    private readonly Dictionary<string, Seat> seats = new();
    private bool preferChat, hideWideChat;
    private long roomSnapshotAt;
    private bool HasPermit => call.Bool("ready") && Group != "" && call.Num("deadline") > AudioService.Now;
    private static string PanelTime(long milliseconds)
    {
        var seconds = Math.Max(0, (milliseconds + 999) / 1000);
        return $"{seconds / 60}:{seconds % 60:00}";
    }
    private string Phase(JsonNode? value) => value.Str("status") switch
    {
        "queued" when value.Bool("retrying") => T("等待重试", "Awaiting retry"),
        "queued" => T("排队进入", "Queued"),
        "verification" => T("需要核验", "Verification needed"),
        "checking" => T("正在核对成员", "Checking members"),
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
        "active" when mayCapture && !audio.Listen => T("麦克风已开，未收听", "Mic on, not listening"),
        "active" when call.Bool("exhausted") => T("等待换钥后发言", "Waiting for new voice keys"),
        "active" => T("通话中", "In call"),
        _ => T("正在申请位置", "Requesting a place")
    };
    private string CallStatus()
    {
        if (call == null) return "";
        var status = Phase(call);
        var count = call.List("peers").Count;
        if (call.Bool("formal")) status += T($" · {count} 人", $" · {count} in room");
        var requests = call.Rows("waiting").Count(w => w.Num("remaining") > AudioService.Now - roomSnapshotAt &&
            w.Rows("pairs").Any(p => p.Bool("verify")));
        if (requests > 0 && call.Bool("formal")) status += T($" · {requests} 待核验", $" · {requests} to verify");
        return status;
    }
    private void UpdateReturnCall()
    {
        if (!Online || call == null || section == "stage") return;
        var name = RoomName(call.Str("room"));
        var label = T("返回房间", "Return to room");
        ReturnLabel.Text = InlineCallHost.Children.Count != 0 ? $"{label}  ·  {name}" : label;
        ReturnRoom.Text = name;
        var count = UnreadCount;
        ReturnUnread.Visibility = Visible(count > 0 && ReturnDetails.Visibility == Visibility.Visible);
        ReturnUnread.Value = count;
        var unread = count == 0 ? "" : T($" · {count} 条未读", $" · {count} unread");
        Label(ReturnCall, $"{label} · {name}\n{CallStatus()}{unread}");
    }

    private void UpdateDock()
    {
        microphoneChanged?.Invoke();
        if (call == null || !Online) return;
        var count = UnreadCount;
        if (roomUnread != count) RefreshLobby();
        UpdateReturnCall();
        if (micButton == null || listenButton == null || chatButton == null || leaveButton == null) return;
        var muted = call.Bool("muted") || !mayCapture;
        var listen = call.Bool("listening");
        micButton.Update(muted ? T("开麦", "Unmute") : T("静音", "Mute"),
            !changingMicrophone && (!muted || CanPrepareMic), muted ? "\uEC54" : "\uE720");
        listenButton.Update(listen ? T("停止收听", "Deafen") : T("收听", "Listen"),
            !changingListening && !routeSuspended && !call.Bool("interrupted") && call.Bool("formal"), listen ? "\uE767" : "\uE74F");
        bool chatOn = section == "stage" && stageColumns?.RightVisible == true;
        var chatLabel = chatOn ? T("收起聊天", "Hide chat") : T("聊天", "Chat");
        chatButton.Update(count == 0 ? chatLabel : $"{chatLabel} ({count})", call.Bool("formal"));
        leaveButton.Update(call.Bool("formal") ? T("离开", "Leave") : T("取消申请", "Cancel"), true);
    }
    private void UpdateCall(JsonNode? value)
    {
        if (value == null || value.Str("entry") == "" || !Online) return;
        var first = call == null;
        if (!first && (value.Str("entry") != Entry || value.Num("leaseRevision") < call.Num("leaseRevision"))) return;
        call = value;
        roomSnapshotAt = Math.Min(value.Num("sampledAt"), AudioService.Now);
        if (first)
        {
            Volatile.Write(ref mayCapture, false);
            audio.CancelTest();
            audio.BeginEntry(Entry);
            UpdateShell();
            if (routeSuspended) protocol?.Notify("interrupt", new { entry = Entry, enabled = true });
            if (joining?.Cancelled != true) Navigate("stage");
        }
        audio.RetainPeers(value.Rows("peers").Select(row => row.Str("id")));
        ApplyAudio();
        ObserveAudio();
        UpdateDock();
        NotifyPresence();
        RefreshLobby();
        RefreshStage();
    }
    private void EndCall()
    {
        bool wasOnStage = section == "stage";
        if (roomDialog?.IsLoaded == true) roomDialog.Hide();
        roomDialog = null;
        call = null;
        microphoneChanged?.Invoke();
        readiness = new();
        ClearAudio();
        ClearTranscript();
        DropStage();
        preferChat = hideWideChat = false;
        if (Online && wasOnStage) Navigate("rooms");
        if (loaded && !closed) UpdateShell();
        RefreshLobby();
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
        waitingList = null;
        waitingSummary = null;
        waitingRequests = null;
        waitingProgress = null;
        stageCountdown = null;
        seatsTab = chatTab = null;
    }
    private void TickCall()
    {
        if (!MediaOpen && audio.HasInput && !audio.TestBusy) ApplyAudio();
        KeepRoomOutput();
        ObserveAudio();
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
            if (glyph != null) Icon.Glyph = glyph;
            Control.IsEnabled = enabled;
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
        micButton.Control.Click += async (_, _) => await Run(ToggleMic);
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
        stageStatus = Text(CallStatus(), 14, "ChirpOnCover");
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
        waitingList = Stack();
        waitingList.Spacing = 0;
        waitingSummary = Text("", 14, "ChirpAccent");
        AutomationProperties.SetLiveSetting(waitingSummary, AutomationLiveSetting.Polite);
        waitingRequests = Identify(new Expander
        {
            Header = waitingSummary,
            Content = waitingList,
            CornerRadius = new CornerRadius(0),
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch
        }, "WaitingRequests");
        waitingProgress = Identify(new ProgressBar { Minimum = 0, Maximum = 1 }, "WaitingProgress");
        AutomationProperties.SetName(waitingProgress, T("入房核验进度", "Verification progress"));
        seatList.Loaded += (_, _) => UpdateActivityTimer();
        seatList.Unloaded += (_, _) => UpdateActivityTimer();
        audioNotice = Identify(new InfoBar { IsClosable = false, Severity = InfoBarSeverity.Warning }, "AudioNotice");
        var notices = Stack(audioNotice, waitingRequests, waitingProgress);
        notices.Spacing = 0;
        var rows = Split(notices, seatList);
        rows.RowSpacing = 0;
        var roster = Scroll(rows);
        roster.SizeChanged += (_, args) =>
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
        compactRoom.Margin = new Thickness(16, 6, 16, 0);
        var header = Stack(cover, compactRoom);
        header.Spacing = 0;
        var controls = CallControls();
        var chatView = ChatView();
        static double MemberWidth(double width)
        {
            // Keep chat at 75% of its former width, including beyond the old roster cap.
            var previousChatWidth = width - Math.Min(width * .42, 450);
            return width - previousChatWidth * .75;
        }
        var layout = stageColumns = new Columns(toolbar, roster, chatView.Page, 760, MemberWidth, (controls, chatView.Editor));
        layout.Host.Style = Design("ChirpRoomPane");
        stagePage = Split(header, layout.Host);
        stagePage.Style = Design("ChirpRoomWorkspace");
        stagePage.RowSpacing = 0;
        stagePage.SizeChanged += (_, args) =>
        {
            if (layout != stageColumns) return;
            var height = args.NewSize.Height;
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
        var tiles = call.Bool("formal");
        const double gap = 12;
        var inset = host.ActualWidth < 420 ? 12 : 20;
        int capacity = tiles ? Math.Max(1, (int)((host.ActualWidth - 2 * inset + gap) / (148 * systemUI.TextScaleFactor + gap))) : 1;
        int rows = (count + capacity - 1) / capacity;
        // Balance the rows (four people at a three-column width form a 2×2 grid).
        int columns = (count + rows - 1) / rows;
        grid.MaxWidth = tiles ? columns * 244 + (columns - 1) * gap : double.PositiveInfinity;
        grid.Margin = tiles ? new Thickness(inset, 4, inset, 16) : new Thickness(0);
        grid.VerticalAlignment = tiles && rows == 1 ? VerticalAlignment.Center : VerticalAlignment.Top;
        grid.RowSpacing = grid.ColumnSpacing = tiles ? gap : 0;
        while (grid.RowDefinitions.Count > rows) grid.RowDefinitions.RemoveAt(grid.RowDefinitions.Count - 1);
        while (grid.RowDefinitions.Count < rows) grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        double minHeight = tiles ? Math.Clamp(Math.Floor((host.MinHeight - 20 + gap) / rows) - gap, 0, 182) : 0;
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

    private Grid SeatPortrait(JsonNode row, Border ring, double size = 46)
    {
        if (row.Bool("formal") && systemUI.AnimationsEnabled)
            ring.OpacityTransition = new ScalarTransition { Duration = TimeSpan.FromMilliseconds(120) };
        var face = row.Bool("confirmed") ? Portrait(row, size) : new PersonPicture { Width = size, Height = size };
        return new Grid { Width = size + 10, Height = size + 10, VerticalAlignment = VerticalAlignment.Center, Children = { face, ring } };
    }

    private void ShowActivity(Seat seat, bool refresh)
    {
        if (seat.Peer is not { } row) return;
        var speaking = MediaOpen && (row.Bool("self")
            ? mayCapture && !call.Bool("muted") && audio.Capturing(Group) && audio.Speaking
            : audio.PeerSpeaking(row.Str("id")));
        if (!refresh && seat.Speaking == speaking) return;
        seat.Speaking = speaking;
        seat.Ring.Opacity = speaking ? 1 : 0;
        var active = Design(speaking ? "ChirpVoiceActive" : "ChirpVoiceSeat");
        if (seat.Card.Style != active) seat.Card.Style = active;
        seat.Activity.Style = Design(speaking ? "ChirpMintText" : "ChirpSecondary");
        seat.Microphone.Glyph = speaking ? "\uE9D9" : !HasPermit || row["mic"] == null ? "\uE9CE" :
            row.Bool("mic") ? "\uE720" : "\uEC54";
        seat.Microphone.Style = Design(speaking ? "ChirpMintIcon" : "ChirpQuietIcon");
        var status = speaking ? T("正在说话", "Speaking") : !HasPermit || row["mic"] == null ?
            T("麦克风状态未知", "Mic unknown") : row.Bool("mic") ? T("麦克风已开", "Mic on") : T("已静音", "Muted");
        if (HasPermit && row["listening"] != null && !row.Bool("listening"))
            status += T(" · 未收听", " · Not listening");
        if (Delayed(row)) status += T(" · 接收延迟", " · Audio delayed");
        else if (!row.Bool("self") && audio.PeerVolume(row.Str("id")) == 0)
            status += T(" · 已在本机静音", " · Muted on this PC");
        if (seat.Activity.Text != status) seat.Activity.Text = status;
    }

    private static bool PairComplete(JsonNode row) => row.Str("memberResult") == "trusted" && row.Str("waitingResult") == "trusted";
    private string WaitingProgress(JsonNode request)
    {
        var rows = request.Rows("pairs").ToArray();
        var done = rows.Count(PairComplete);
        // Only the applicant sees every pair. Members see just their own result.
        var progress = !request.Bool("self") || rows.Length == 0 ? "" : T($"已完成 {done}/{rows.Length}  ·  ", $"{done}/{rows.Length} verified  ·  ");
        var reason = request.Str("status") switch
        {
            "queued" when request.Bool("retrying") =>
                T("上次密钥协商未完成，房间会自动重试。", "The last key exchange didn't finish. The room will retry automatically."),
            "preparing" when request.Bool("retrying") => T("正在重新协商本次通话的密钥。", "Retrying the key exchange for this call."),
            "queued" => T("核验完成，等待房间开始协商。", "Verified. Waiting for the room to start negotiation."),
            "preparing" => T("正在建立本次通话的密钥。", "Establishing keys for this call."),
            "checking" when rows.Length == 0 => T("等待首位成员加入。", "Waiting for the first member."),
            "checking" when rows.Any(p => p.Str("memberResult") == "unavailable" || p.Str("waitingResult") == "unavailable") =>
                T("设备授权暂不可用，正在等待更新。", "Device authorization is unavailable. Waiting for an update."),
            "checking" => T("等待成员回应。", "Waiting for members to respond."),
            _ => T("核验后会继续这次申请。", "This request continues after verification.")
        };
        return progress + reason;
    }
    private string PairProgress(JsonNode? pair, bool applicant)
    {
        if (pair == null) return T("正在确认设备状态", "Checking device status");
        if (PairComplete(pair)) return applicant ? T("双方已完成核验", "Both devices verified") :
            T("你已完成，等待其他成员", "You're done. Waiting for other members.");
        string mine = Trust(pair.Str(applicant ? "waitingResult" : "memberResult"));
        string other = Trust(pair.Str(applicant ? "memberResult" : "waitingResult"));
        return T($"本机 {mine}  ·  对方 {other}", $"This PC {mine}  ·  Other device {other}");
    }
    private sealed record Seat(Border Card, TextBlock Title, TextBlock Activity, TextBlock Detail, Button Device,
        StackPanel Actions, Border Ring, FontIcon Microphone, bool Member)
    {
        internal bool Speaking;
        internal string ActionsKey = "";
        internal JsonNode? Peer;
    }
    private void RefreshStage()
    {
        if (stagePage == null || seatList == null || seatsHeading == null || call == null || !Online ||
            waitingList == null || waitingRequests == null || waitingSummary == null || waitingProgress == null) return;
        var name = RoomName(call.Str("room"));
        if (stageName!.Text != name || ToolTipService.GetToolTip(stageName) == null)
        {
            stageName.Text = name;
            ToolTipService.SetToolTip(stageName, name);
        }
        stageStatus!.Text = CallStatus();
        RefreshRotation(AudioService.Now);
        compactRoom!.Text = $"{name}  ·  {stageStatus.Text}";
        ToolTipService.SetToolTip(compactRoom, compactRoom.Text);
        RefreshAudioNotice();
        if (audioNotice != null) audioNotice.Visibility = Visible(audioNotice.IsOpen);
        var waiting = call.Rows("waiting").Where(w => w.Num("remaining") > AudioService.Now - roomSnapshotAt).ToArray();
        int count = call.List("peers").Count;
        bool formal = call.Bool("formal");
        var own = waiting.FirstOrDefault(w => w.Bool("self"));
        var needsCheck = waiting.Count(w => w.Str("verification") != "");
        var incoming = waiting.Any(w => w.Str("verification") != "" &&
            lobby.Rows("invitations").Any(invite => IdentityDirectory.SameDevice(w, invite)));
        var summary = T($"候场 · {waiting.Length} 人", $"Waiting · {waiting.Length}");
        if (incoming) summary += T(" · 收到核验邀请", " · Invitation received");
        else if (needsCheck > 0) summary += T($" · {needsCheck} 台设备待核验", $" · {needsCheck} to verify");
        else if (waiting.Any(w => w.Str("status") == "verification"))
            summary += T(" · 等待其他成员核验", " · Waiting for other members");
        if (waitingSummary.Text != summary)
        {
            waitingSummary.Text = summary;
            AutomationProperties.SetName(waitingRequests, summary);
        }
        waitingRequests.Visibility = Visible(formal && waiting.Length != 0);
        if (!formal || waiting.Length == 0) waitingRequests.IsExpanded = false;
        var pairs = own.Rows("pairs").OrderByDescending(p => p.Bool("verify")).ToArray();
        waitingProgress.Visibility = Visible(own != null && pairs.Length != 0);
        waitingProgress.Maximum = Math.Max(1, pairs.Length);
        waitingProgress.Value = pairs.Count(PairComplete);
        seatsHeading.Text = formal ? T($"成员 · {count}", $"People · {count}") : T("入房进度", "Joining the room");
        var present = new HashSet<string>();
        int position = 0, waitingPosition = 0;
        bool seatsChanged = false;
        void Place(JsonNode row, string type, JsonNode? request = null)
        {
            var key = type + row.Str("id") + row.Str("avatar") + row.Str("name") + "|" + row.Str("label");
            var grouped = type == "waiting" && formal;
            Panel host = grouped ? waitingList : seatList;
            int index = grouped ? waitingPosition++ : position++;
            present.Add(key);
            if (!seats.TryGetValue(key, out var seat))
            {
                var title = Heading(MemberName(row), 16);
                var activity = Text("", 13, "ChirpAccent");
                var detail = Secondary("", request == null ? 12 : 13);
                var buttons = Stack();
                var ring = new Border { Style = Design("ChirpVoiceRing"), Opacity = 0, IsHitTestVisible = false };
                var mic = Glyph("\uEC54", 13);
                var device = Identify(Tool("\uE946", T("设备信息", "Device details"),
                    () => ReadInCall(T("设备信息", "Device details"), DeviceIdentity(seat!.Peer!))), "PeerDevice_" + row.Str("id"));
                var card = new Border { Style = Design(request == null ? "ChirpVoiceSeat" : "ChirpWaitingRow") };
                if (request == null)
                {
                    // The portrait opens identity details. Keep the per-person volume
                    // action independent of the name, which may be long or duplicated.
                    device.Style = Design("ChirpQuietButton");
                    device.HorizontalAlignment = HorizontalAlignment.Center;
                    device.Padding = new Thickness(0);
                    device.CornerRadius = new CornerRadius(36);
                    device.Content = SeatPortrait(row, ring, 58);
                    title.MaxLines = 1;
                    title.TextTrimming = TextTrimming.CharacterEllipsis;
                    title.TextAlignment = activity.TextAlignment = detail.TextAlignment = TextAlignment.Center;
                    var signal = Line(activity, mic);
                    signal.ColumnSpacing = 5;
                    signal.HorizontalAlignment = HorizontalAlignment.Center;
                    var body = Stack(device, title, signal, detail);
                    body.Spacing = 4;
                    body.Margin = new Thickness(10, 12, 10, 13);
                    body.VerticalAlignment = VerticalAlignment.Center;
                    buttons.HorizontalAlignment = HorizontalAlignment.Right;
                    buttons.VerticalAlignment = VerticalAlignment.Top;
                    buttons.Margin = new Thickness(4);
                    card.Child = new Grid { Children = { body, buttons } };
                }
                else
                {
                    var identity = Stack(title, activity);
                    identity.Spacing = 3;
                    var top = Line(identity, SeatPortrait(row, ring), device);
                    top.ColumnSpacing = 8;
                    var body = Stack(top, detail, buttons);
                    if (row.Bool("self"))
                    {
                        detail.Style = Design("ChirpAccent");
                        AutomationProperties.SetLiveSetting(detail, AutomationLiveSetting.Polite);
                        body.Children.Add(Secondary(T(
                            "候场时听不到房内声音。请通过可信渠道逐组核对安全码，完成后会自动静音加入。",
                            "Room audio is off while you wait. Compare the digits over a trusted channel. You will join muted after verification.")));
                    }
                    card.Child = body;
                }
                // An off-screen card may return in a different theme. Resolve
                // that background immediately, then animate voice changes.
                if (type == "member")
                {
                    card.Loaded += (sender, _) =>
                    {
                        if (systemUI.AnimationsEnabled)
                            ((Border)sender).BackgroundTransition = new BrushTransition { Duration = TimeSpan.FromMilliseconds(135) };
                    };
                    card.Unloaded += (sender, _) => ((Border)sender).BackgroundTransition = null;
                }
                seat = seats[key] = new Seat(card, title, activity, detail, device, buttons, ring, mic, type == "member");
            }
            if (index >= host.Children.Count || host.Children[index] != seat.Card)
            {
                if (seat.Card.Parent is Panel parent) parent.Children.Remove(seat.Card);
                host.Children.Insert(index, seat.Card);
                seatsChanged = true;
            }
            seat.Peer = row;
            bool self = row.Bool("self");
            bool negotiating = type == "waiting" && request.Str("status") is ("queued" or "preparing");
            seat.Title.Text = row.Bool("confirmed") ? MemberName(row) + (self ? T(" · 我", " · You") : "") :
                (negotiating ? T("候场设备", "Waiting device") :
                    row.Str("verification") != "" ? T("待核验设备", "Device to verify") : T("正在确认身份", "Confirming identity")) +
                "  ·  " + Short(row.Str("account"));
            bool waitingSelf = self && request != null;
            bool waitingPeer = request != null && !self;
            var pair = type == "check" ? row : request.Rows("pairs").FirstOrDefault();
            if (waitingSelf || waitingPeer)
            {
                var remaining = request.Num("remaining") - (AudioService.Now - roomSnapshotAt);
                var time = request.Bool("expiring") && type != "check"
                    ? T($"  ·  {PanelTime(remaining)} 后到期", $"  ·  Expires in {PanelTime(remaining)}") : "";
                bool complete = type == "check" && PairComplete(row);
                var state = complete ? T("已核验", "Verified") : Phase(request);
                seat.Card.Style = Design(complete || type == "check" ? "ChirpMemberRow" : "ChirpWaitingRow");
                seat.Activity.Style = Design(complete ? "ChirpMintText" : "ChirpAmberText");
                seat.Activity.Text = (type == "check" ? T("正式成员", "Member") : T("候场", "Waiting")) + "  ·  " + state + time;
                var detail = waitingSelf || negotiating ? WaitingProgress(request!) : PairProgress(pair, type == "check");
                if (waitingSelf && request.Bool("expiring")) detail += T(" 到期后可重新申请。", " You can reapply after expiry.");
                if (seat.Detail.Text != detail) seat.Detail.Text = detail;
            }
            else
            {
                ShowActivity(seat, true);
                var trusted = self || row.Str("trust") == "trusted";
                seat.Detail.Visibility = Visible(!trusted);
                var trust = self ? T("本机", "This PC") : Trust(row.Str("trust"));
                seat.Detail.Text = trust;
                var fp = row.Str("fingerprint");
                var listening = HasPermit && row.Bool("listening") ? T(" · 收听中", " · Listening") : "";
                var description = $"{seat.Title.Text} · {trust}{listening}" + (fp.Length > 0 ? $"\n{Short(fp)}" : "");
                var tooltip = T("设备信息", "Device details") + " · " + description;
                if (AutomationProperties.GetName(seat.Device) != tooltip)
                {
                    Label(seat.Device, tooltip);
                    ToolTipService.SetToolTip(seat.Title, description);
                }
            }
            var verify = waitingPeer && pair.Bool("verify") && row.Str("verification") != "" && exchange == null;
            var silence = waitingPeer && type != "check" && request.Str("status") == "verification";
            var quiet = reminders.Silenced(row.Str("id"));
            var actionsKey = $"{self}:{verify}:{silence}:{quiet}:{row.Str("fingerprint")}";
            if (seat.ActionsKey == actionsKey) return;
            seat.ActionsKey = actionsKey;
            seat.Actions.Children.Clear();
            var actions = Row();
            var id = row.Str("id");
            if (verify) actions.Children.Add(Identify(ActionButton(T("核验设备", "Verify device"), () => VerifyPerson(seat.Peer!), true), "CheckDevice_" + id));
            if (silence) actions.Children.Add(Identify(ActionButton(quiet ? T("恢复提醒", "Resume reminders") : T("关闭此提醒", "Silence request"), () =>
            {
                reminders.Silence(id, !quiet);
                NotifyPresence();
                RefreshStage();
                return Task.CompletedTask;
            }), "ToggleReminder_" + id));
            if (!self && request == null)
                actions.Children.Add(Identify(Tool("\uE767", T($"{MemberName(row)}的音量与接收", $"Volume and reception for {MemberName(row)}"),
                    () => PeerAudio(id)), "PeerAudio_" + id));
            if (request == null) seat.Device.IsEnabled = row.Str("fingerprint") != "";
            else seat.Device.Visibility = Visible(row.Str("fingerprint") != "");
            seat.Actions.Children.Add(actions);
            seat.Actions.Visibility = Visible(actions.Children.Count > 0);
        }
        foreach (var wait in waiting.OrderByDescending(w => w.Str("verification") != ""))
        {
            Place(wait, "waiting", wait);
            if (wait.Bool("self"))
                foreach (var p in pairs) Place(p, "check", wait);
        }
        if (formal)
            foreach (var p in call.Rows("peers")) Place(p, "member");
        foreach (var key in seats.Keys.Where(k => !present.Contains(k)).ToArray())
        {
            if (seats[key].Card.Parent is Panel parent) parent.Children.Remove(seats[key].Card);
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
        "trusted" => T("已核验", "Verified"), "missing" => T("待核验", "Needs verification"),
        "unavailable" => T("授权不可用", "Unavailable"), _ => T("等待回报", "Pending")
    };
    private Task ReadInCall(string title, FrameworkElement content, Action? update = null) =>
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
