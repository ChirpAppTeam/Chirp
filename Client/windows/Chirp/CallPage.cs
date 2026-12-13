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
    private StackPanel? seatList, waitingList;
    private TextBlock? stageName, stageStatus, seatsHeading, waitingSummary;
    private Expander? waitingRequests;
    private ProgressBar? waitingProgress;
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
    private string Phase(string value) => value switch
    {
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
        var status = Phase(call.Str("status"));
        var count = call.List("peers").Count;
        if (call.Bool("formal")) status += T($" · {count} 人", $" · {count} in room");
        var requests = call.Rows("waiting").Count(w => w.Num("remaining") > AudioService.Now - roomSnapshotAt &&
            w.Rows("pairs").Any(p => p.Bool("verify")));
        if (requests > 0 && call.Bool("formal")) status += T($" · {requests} 待核验", $" · {requests} to verify");
        return status;
    }
    private void UpdateDockSummary()
    {
        if (call == null || !Online) return;
        DockTitle.Text = RoomName(call.Str("room"));
        var summary = CallStatus();
        var compact = DockSubtitle.ActualWidth < (english ? 150 : 87) * systemUI.TextScaleFactor;
        DockSubtitle.Text = compact ? Phase(call.Str("status")) : summary;
        Label(ReturnCall, T("返回通话  Ctrl+2", "Return to call  Ctrl+2") + "\n" + DockTitle.Text + " · " + summary);
    }
    private void UpdateDock()
    {
        microphoneChanged?.Invoke();
        if (call == null || !Online) return;
        var muted = call.Bool("muted") || !mayCapture;
        var listen = call.Bool("listening");
        UpdateDockSummary();
        MicButton.Label = muted ? T("开麦", "Unmute") : T("静音", "Mute");
        ((FontIcon)MicButton.Icon).Glyph = muted ? "\uEC54" : "\uE720";
        MicButton.IsEnabled = !changingMicrophone && (!muted || CanPrepareMic);
        Label(MicButton, MicButton.Label + "  Ctrl+Shift+M");
        ListenButton.Label = listen ? T("停止收听", "Deafen") : T("收听", "Listen");
        ListenButton.IsEnabled = !changingListening && !routeSuspended && !call.Bool("interrupted") && call.Bool("formal");
        ((FontIcon)ListenButton.Icon).Glyph = listen ? "\uE767" : "\uE74F";
        Label(ListenButton, ListenButton.Label + "  Ctrl+Shift+D");
        var count = UnreadCount;
        if (roomUnread != count) RefreshLobby();
        bool chatOn = section == "stage" && stageColumns?.RightVisible == true;
        ChatButton.Label = (chatOn ? T("收起聊天", "Hide chat") : T("聊天", "Chat")) + (count == 0 ? "" : $" ({count})");
        Label(ChatButton, ChatButton.Label + "  Ctrl+Shift+B");
        ChatButton.IsEnabled = call.Bool("formal");
        LeaveButton.Label = call.Bool("formal") ? T("离开", "Leave") : T("取消申请", "Cancel");
        Label(LeaveButton, LeaveButton.Label + "  Ctrl+Shift+L");
        RoundButton.IsEnabled = true;
        if (count == 0) StageItem.InfoBadge = null;
        else if (StageItem.InfoBadge is { } badge) badge.Value = count;
        else StageItem.InfoBadge = new InfoBadge { Value = count };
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
        StageItem.InfoBadge = null;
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
        stageName = stageStatus = seatsHeading = null;
        audioNotice = null;
        audioAction = "";
        seatList = waitingList = null;
        waitingSummary = null;
        waitingRequests = null;
        waitingProgress = null;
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
        ChatButton.Focus(FocusState.Keyboard);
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
        heading.VerticalAlignment = VerticalAlignment.Bottom;
        var cover = Cover(SceneFor(call.Str("room")), heading, 128);
        cover.SizeChanged += (_, args) =>
        {
            var width = args.NewSize.Width;
            heading.Margin = new Thickness(0, 0, width * (width < 405 ? .28 : .36), 0);
        };
        var actions = Row(Identify(Tool("\uE72E", T("房间与换钥", "Room and keys"), RoundDetails), "StageKeys"),
            Identify(Tool("\uE713", T("声音设置", "Audio settings"), AudioOptions), "StageAudio"));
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
            tab.MinHeight = 38;
            tabs.Children.Add(tab);
        }
        seatsHeading = Heading(T("成员", "People"), 17);
        seatList = Stack();
        waitingList = Stack();
        waitingSummary = Text("", 14, "ChirpAccent");
        AutomationProperties.SetLiveSetting(waitingSummary, AutomationLiveSetting.Polite);
        waitingRequests = Identify(new Expander
        {
            Header = waitingSummary,
            Content = waitingList,
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch
        }, "WaitingRequests");
        waitingProgress = Identify(new ProgressBar { Minimum = 0, Maximum = 1 }, "WaitingProgress");
        AutomationProperties.SetName(waitingProgress, T("入房核验进度", "Verification progress"));
        seatList.Loaded += (_, _) => UpdateActivityTimer();
        seatList.Unloaded += (_, _) => UpdateActivityTimer();
        audioNotice = Identify(new InfoBar { IsClosable = false, Severity = InfoBarSeverity.Warning }, "AudioNotice");
        var roster = Scroll(Stack(audioNotice, waitingRequests, waitingProgress, seatList));
        roster.MaxWidth = 780;
        var toolbar = Line(new Grid { Children = { seatsHeading, tabs } }, trailing: actions);
        var header = Stack(cover, toolbar);
        header.MaxWidth = roster.MaxWidth;
        header.Margin = new Thickness(0, 0, 0, 8);
        var chatPanel = new Border { Style = Design("ChirpPanel"), Child = ChatView() };
        var layout = stageColumns = new Columns(roster, chatPanel, 760, header: header);
        void FitCover()
        {
            var height = layout.Host.ActualHeight;
            cover.Visibility = Visible(height >= 494);
            cover.MinHeight = Math.Max(height < 560 ? 104 : 128, Math.Min(cover.ActualWidth / 4.15, height * .3));
        }
        cover.SizeChanged += (_, _) => FitCover();
        layout.Host.SizeChanged += (_, _) =>
        {
            if (layout != stageColumns) return;
            tabs.Visibility = Visible(!layout.Wide);
            seatsHeading.Visibility = Visible(layout.Wide);
            // The dock keeps the room title and status in short windows.
            FitCover();
            UpdateActivityTimer();
            UpdateDock();
            if (layout.RightVisible) CheckRead();
        };
        var page = stagePage = CanvasPage(new Grid { Children = { layout.Host } });
        SelectCallTab(preferChat);
        RefreshStage();
        return stagePage;
    }
    // Poll authenticated, decoded audio while the stage is visible. Room
    // snapshots arrive only about once a second and can miss a short word.
    private readonly DispatcherTimer activityClock = new() { Interval = TimeSpan.FromMilliseconds(100) };
    private void UpdateActivityTimer()
    {
        bool visible = !closed && section == "stage" && Owner.IsForeground &&
            seatList?.IsLoaded == true && stageColumns?.LeftVisible == true && call.Bool("formal") && !locking && !lockedByOS;
        if (!visible) activityClock.Stop();
        else if (!activityClock.IsEnabled) activityClock.Start();
    }

    private Grid SeatPortrait(JsonNode row, Border ring)
    {
        if (row.Bool("formal") && systemUI.AnimationsEnabled)
            ring.OpacityTransition = new ScalarTransition { Duration = TimeSpan.FromMilliseconds(120) };
        var face = row.Bool("confirmed") ? Portrait(row, 46) : new PersonPicture { Width = 46, Height = 46 };
        return new Grid { Width = 56, Height = 56, VerticalAlignment = VerticalAlignment.Center, Children = { face, ring } };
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
        var active = speaking ? "ChirpVoiceActive" : "ChirpCard";
        if (seat.Card.Style != Design(active)) seat.Card.Style = Design(active);
        seat.Activity.Style = Design(speaking ? "ChirpMintText" : "ChirpSecondary");
        seat.Microphone.Glyph = speaking ? "\uE9D9" : !HasPermit || row["mic"] == null ? "\uE9CE" :
            row.Bool("mic") ? "\uE720" : "\uEC54";
        seat.Microphone.Style = Design(speaking ? "ChirpMintIcon" : "ChirpToolIcon");
        var status = speaking ? T("语音活动", "Voice activity") : !HasPermit || row["mic"] == null ?
            T("麦克风状态未知", "Mic unknown") : row.Bool("mic") ? T("麦克风已开", "Mic on") : T("已静音", "Muted");
        if (HasPermit && row["listening"] != null)
            status += row.Bool("listening") ? T("  ·  收听中", "  ·  Listening") : T("  ·  未收听", "  ·  Not listening");
        if (Delayed(row)) status += T("  ·  接收延迟", "  ·  Audio delayed");
        else if (!row.Bool("self") && audio.PeerVolume(row.Str("id")) == 0)
            status += T("  ·  已在本机静音", "  ·  Muted on this PC");
        if (seat.Activity.Text != status) seat.Activity.Text = status;
    }

    private static bool PairComplete(JsonNode row) => row.Str("memberResult") == "trusted" && row.Str("waitingResult") == "trusted";
    private string WaitingProgress(JsonNode request)
    {
        var rows = request.Rows("pairs").ToArray();
        var done = rows.Count(PairComplete);
        var progress = rows.Length == 0 ? "" : T($"已完成 {done}/{rows.Length}  ·  ", $"{done}/{rows.Length} verified  ·  ");
        var reason = request.Str("status") switch
        {
            "queued" or "preparing" when request.Bool("retrying") =>
                T("上次密钥协商未完成，房间会自动重试。", "The last key exchange didn't finish. The room will retry automatically."),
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
        void Place(JsonNode row, string type, JsonNode? request = null)
        {
            var key = type + row.Str("id") + row.Str("avatar") + row.Str("name") + "|" + row.Str("label");
            var grouped = type == "waiting" && formal;
            var host = grouped ? waitingList : seatList;
            int index = grouped ? waitingPosition++ : position++;
            present.Add(key);
            if (!seats.TryGetValue(key, out var seat))
            {
                var title = Heading(MemberName(row), 16);
                var activity = Text("", 13, "ChirpAccent");
                var detail = Secondary("");
                var buttons = Stack();
                var ring = new Border { Style = Design("ChirpVoiceRing"), Opacity = 0, IsHitTestVisible = false };
                var mic = Glyph("\uEC54", 13);
                var signal = Line(activity, request == null ? mic : null);
                signal.ColumnSpacing = 6;
                var identity = request == null ? Stack(title, signal, detail) : Stack(title, signal);
                identity.Spacing = 5;
                var device = Identify(Tool("\uE946", T("设备信息", "Device details"),
                    () => ReadInCall(T("设备信息", "Device details"), DeviceIdentity(seat!.Peer!))), "PeerDevice_" + row.Str("id"));
                var tools = new StackPanel { Orientation = Orientation.Horizontal, VerticalAlignment = VerticalAlignment.Center };
                if (request == null) tools.Children.Add(buttons);
                tools.Children.Add(device);
                var top = Line(identity, SeatPortrait(row, ring), tools);
                top.ColumnSpacing = 8;
                var body = request == null ? Stack(top) : Stack(top, detail, buttons);
                var card = new Border
                {
                    Style = Design(request == null ? "ChirpCard" : "ChirpWaiting"), Child = body,
                    Padding = new Thickness(14, 16, 10, 16)
                };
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
                if (request != null && row.Bool("self"))
                {
                    detail.Style = Design("ChirpAccent");
                    AutomationProperties.SetLiveSetting(detail, AutomationLiveSetting.Polite);
                    body.Children.Add(Secondary(T(
                        "候场时听不到房内声音。请通过可信渠道逐组核对安全码，完成后会自动静音加入。",
                        "Room audio is off while you wait. Compare the digits over a trusted channel. You will join muted after verification.")));
                }
                seat = seats[key] = new Seat(card, title, activity, detail, device, buttons, ring, mic, type == "member");
            }
            if (index >= host.Children.Count || host.Children[index] != seat.Card)
            {
                if (seat.Card.Parent is Panel parent) parent.Children.Remove(seat.Card);
                host.Children.Insert(index, seat.Card);
            }
            seat.Peer = row;
            bool self = row.Bool("self");
            seat.Title.Text = row.Bool("confirmed") ? MemberName(row) + (self ? T(" · 我", " · You") : "") :
                (row.Str("verification") != "" ? T("待核验设备", "Device to verify") : T("正在确认身份", "Confirming identity")) +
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
                var state = complete ? T("已核验", "Verified") : Phase(request.Str("status"));
                seat.Card.Style = Design(complete ? "ChirpCard" : "ChirpWaiting");
                seat.Activity.Style = Design(complete ? "ChirpMintText" : "ChirpAmberText");
                seat.Activity.Text = (type == "check" ? T("正式成员", "Member") : T("候场", "Waiting")) + "  ·  " + state + time;
                var detail = waitingSelf ? WaitingProgress(request!) : PairProgress(pair, type == "check");
                if (waitingSelf && request.Bool("expiring")) detail += T(" 到期后可重新申请。", " You can reapply after expiry.");
                if (seat.Detail.Text != detail) seat.Detail.Text = detail;
            }
            else
            {
                ShowActivity(seat, true);
                var fp = row.Str("fingerprint");
                seat.Detail.Text = (self ? T("本机", "This PC") : Trust(row.Str("trust"))) + (fp.Length > 0 ? "  ·  " + Short(fp) : "");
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
            seat.Device.Visibility = Visible(row.Str("fingerprint") != "");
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
        }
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
