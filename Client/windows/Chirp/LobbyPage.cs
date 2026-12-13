using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private TextBox? roomQuery;
    private ListView? roomList;
    private Grid? lobbyPage;
    private Columns? roomColumns;
    private ContentControl? roomDetail;
    private TextBlock? roomCount;
    private string selectedRoom = "", lobbySignature = "";
    private string roomDetailStamp = "", roomDetailId = "";
    private RoomFilter roomFilter;
    private readonly WorkspaceList roomRows = new();
    private FrameworkElement? roomEmpty, noRooms;
    private Button? filterButton;
    private int roomUnread;
    private bool showingDetail, renderingRooms;
    private EntryAttempt? joining;
    private sealed class EntryAttempt(string target)
    {
        internal readonly string Id = Guid.NewGuid().ToString("N");
        internal readonly string Target = target;
        internal bool Cancelled, Reserving;
    }
    private sealed class Columns
    {
        private readonly FrameworkElement left, right;
        private readonly FrameworkElement? header;
        private readonly double minimum;
        private readonly GridLength first;
        private readonly ColumnDefinition lead = new(), tail = new();
        private bool showRight, hideWideDetail;
        internal readonly Grid Host = new();
        internal Button? Back { get; init; }
        internal bool Wide => Host.ActualWidth >= minimum;
        internal bool LeftVisible => left.Visibility == Visibility.Visible;
        internal bool RightVisible => right.Visibility == Visibility.Visible;
        internal Columns(FrameworkElement left, FrameworkElement right, double minimum, double fraction = .42, FrameworkElement? header = null)
        {
            this.minimum = minimum;
            this.header = header;
            this.left = left;
            this.right = right;
            first = new GridLength(fraction / (1 - fraction), GridUnitType.Star);
            Host.ColumnDefinitions.Add(lead);
            Host.ColumnDefinitions.Add(tail);
            if (header != null)
            {
                Host.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                Host.RowDefinitions.Add(new RowDefinition());
                Host.Children.Add(header);
                Grid.SetRow(left, 1);
            }
            Host.Children.Add(left);
            Grid.SetColumn(right, 1);
            Host.Children.Add(right);
            Host.SizeChanged += (_, _) => Fit(showRight, hideWideDetail);
            Fit(false);
        }
        internal void Fit(bool preferRight, bool collapseDetail = false)
        {
            showRight = preferRight;
            hideWideDetail = collapseDetail;
            var both = Wide && !collapseDetail;
            Host.ColumnSpacing = both ? 20 : 0;
            if (header != null)
            {
                // The right pane uses the full height on desktop. In a narrow
                // window the same header stays above either selected pane.
                Grid.SetColumnSpan(header, Wide ? 1 : 2);
                Grid.SetRow(right, Wide ? 0 : 1);
                Grid.SetRowSpan(right, Wide ? 2 : 1);
            }
            lead.MaxWidth = both ? 450 : double.PositiveInfinity;
            lead.Width = both ? first : showRight ? new GridLength(0) : new GridLength(1, GridUnitType.Star);
            tail.Width = both || showRight ? new GridLength(1, GridUnitType.Star) : new GridLength(0);
            left.Visibility = Visible(both || !showRight);
            right.Visibility = Visible(both || showRight);
            if (Back != null) Back.Visibility = Visible(!both && showRight);
        }
    }
    private static TextBox SearchBox(string prompt, string help)
    {
        var input = new TextBox
        {
            PlaceholderText = prompt, MaxLength = 180, IsSpellCheckEnabled = false, IsTextPredictionEnabled = false
        };
        Label(input, help);
        return input;
    }
    private static Grid SearchField(TextBox input)
    {
        input.Padding = new Thickness(38, 9, 8, 9);
        var icon = Glyph("\uE721", 16);
        icon.Style = Design("ChirpToolIcon");
        icon.HorizontalAlignment = HorizontalAlignment.Left;
        icon.VerticalAlignment = VerticalAlignment.Center;
        icon.Margin = new Thickness(13, 0, 0, 0);
        icon.IsHitTestVisible = false;
        var field = new Grid { Children = { input, icon } };
        input.RegisterPropertyChangedCallback(VisibilityProperty, (_, _) => field.Visibility = input.Visibility);
        return field;
    }
    private static Grid CanvasPage(Grid page)
    {
        page.RowSpacing = 20;
        page.Padding = new Thickness(26, 22, 26, 24);
        page.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Width < 660 || args.NewSize.Height < 550;
            var shortWindow = args.NewSize.Height < 390;
            page.RowSpacing = shortWindow ? 8 : compact ? 12 : 20;
            page.Padding = shortWindow ? new Thickness(12, 8, 12, 8) :
                compact ? new Thickness(16, 14, 16, 16) : new Thickness(26, 22, 26, 24);
        };
        return page;
    }
    private Grid RoomsView()
    {
        if (lobbyPage != null) { RefreshLobby(); return lobbyPage; }
        roomQuery = Identify(SearchBox(T("搜索房间或成员", "Search rooms or people"), T("搜索房间  Ctrl+F", "Find a room  Ctrl+F")), "RoomSearch");
        roomQuery.SizeChanged += (sender, args) => ((TextBox)sender).PlaceholderText =
            args.NewSize.Width < 234 * systemUI.TextScaleFactor ? T("搜索房间", "Find a room") : T("搜索房间或成员", "Search rooms or people");
        roomCount = Secondary("");
        roomList = Identify(ListBoxView(T("房间列表", "Room list")), "RoomDirectory");
        roomList.SelectionMode = ListViewSelectionMode.Single;
        roomList.IsItemClickEnabled = true;
        roomList.SelectionChanged += (_, _) =>
        {
            if (!renderingRooms && roomList.SelectedItem is FrameworkElement { Tag: string id })
            {
                if (selectedRoom != id) CancelRoomCheck();
                selectedRoom = id;
                ShowRoomDetail();
            }
        };
        roomList.ItemClick += (_, args) =>
        {
            if (args.ClickedItem is not FrameworkElement { Tag: string id }) return;
            InspectRoom(id);
        };
        roomQuery.TextChanged += (sender, _) =>
        {
            if (!ReferenceEquals(sender, roomQuery)) return;
            CancelRoomCheck();
            showingDetail = false;
            RefreshLobby();
        };
        // A restored or programmatically assigned search may precede the
        // TextBox's first layout. Keep the first visible result in sync too.
        roomQuery.Loaded += (sender, _) => { if (ReferenceEquals(sender, roomQuery)) RefreshLobby(); };
        roomDetail = new ContentControl { IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch, VerticalContentAlignment = VerticalAlignment.Stretch };
        filterButton = Identify(new Button { Content = Glyph("\uE71C"), Style = Design("ChirpTool") }, "RoomFilter");
        var menu = new MenuFlyout();
        foreach (var option in Enum.GetValues<RoomFilter>())
        {
            var choice = new RadioMenuFlyoutItem { Text = FilterTitle(option), IsChecked = option == roomFilter };
            choice.Click += (_, _) =>
            {
                if (roomFilter != option) CancelRoomCheck();
                roomFilter = option;
                showingDetail = false;
                RefreshLobby(true);
            };
            menu.Items.Add(choice);
        }
        filterButton.Flyout = menu;
        var clear = Identify(ActionButton(T("清除搜索与筛选", "Clear search and filters"), () =>
        {
            roomFilter = RoomFilter.All;
            ((RadioMenuFlyoutItem)menu.Items[0]).IsChecked = true;
            roomQuery.Text = "";
            RefreshLobby(true);
            roomQuery.Focus(FocusState.Keyboard);
            return Task.CompletedTask;
        }), "ClearRoomSearch");
        var empty = EmptyState(Gull.Search, T("没有匹配的房间", "No matching rooms"),
            T("试试其他房间名称、说明、编号或成员。", "Try a different room name, description, ID or member."), clear);
        roomEmpty = Identify(Scroll(empty), "EmptyRooms");
        noRooms = Identify(Scroll(EmptyState(Gull.Friends, T("暂时没有房间", "No rooms yet"),
            T("管理员创建房间后，会显示在这里。", "Rooms created by the administrator will appear here."))), "NoRooms");
        var content = new Grid();
        content.Children.Add(roomList);
        content.Children.Add(roomEmpty);
        content.Children.Add(noRooms);
        var master = Split(Stack(Line(SearchField(roomQuery), trailing: filterButton), roomCount), content);
        master.RowSpacing = 8;
        master.Padding = new Thickness(12, 16, 12, 12);
        roomCount.Margin = new Thickness(6, 2, 6, 0);
        var count = roomCount;
        master.SizeChanged += (_, args) =>
        {
            var shortList = args.NewSize.Height < 180 * systemUI.TextScaleFactor;
            count.Visibility = Visible(!shortList);
            master.Padding = shortList ? new Thickness(10, 8, 10, 8) : new Thickness(12, 16, 12, 12);
        };
        var directoryPanel = new Border { Style = Design("ChirpPanel"), Child = master };
        var back = Identify(Tool("\uE72B", T("返回房间列表", "Back to rooms"), () =>
        {
            CancelRoomCheck();
            showingDetail = false;
            roomColumns?.Fit(false);
            roomList?.Focus(FocusState.Keyboard);
            return Task.CompletedTask;
        }), "BackToRooms");
        roomColumns = new Columns(directoryPanel, roomDetail, 720, .39) { Back = back };
        var header = Line(Heading(T("房间", "Rooms"), 30), back,
            trailing: Row(Identify(Tool("\uE72C", T("刷新大厅", "Refresh lobby"), Refresh), "RefreshRooms"),
                Identify(Tool("\uE995", T("声音与麦克风", "Sound and microphone"), AudioOptions), "LobbyAudio")));
        lobbyPage = CanvasPage(Split(header, roomColumns.Host));
        lobbyPage.MaxWidth = 1440;
        RefreshLobby(true);
        return lobbyPage;
    }
    private string FilterTitle(RoomFilter filter) => filter switch
    {
        RoomFilter.InUse => T("有人或有候场", "Occupied or waiting"),
        RoomFilter.Available => T("有空位或已占位", "Space available or held"),
        RoomFilter.WithoutPassword => T("无需密码", "No password"),
        _ => T("全部房间", "All rooms")
    };
    private string RoomName(string id) => lobby.Rows("rooms").FirstOrDefault(x => x.Str("room") == id).Str("name") is { Length: > 0 } name ? name : id;
    private string Occupancy(JsonNode room)
    {
        long count = room.List("members").Count, pending = room.Num("waiting"), max = room.Num("capacity");
        return T($"{count} 人在房间 · {pending} 人候场 · 余 {Math.Max(0, max - count - pending)} 位",
            $"{count} in room · {pending} waiting · {Math.Max(0, max - count - pending)} free");
    }
    private void RefreshLobby(bool force = false)
    {
        if (roomList == null || roomQuery == null || roomCount == null || !Online) return;
        var rows = lobby.List("rooms");
        var signature = $"{rows.ToJsonString()}|{Entry}|{call.Bool("formal")}|{(lobby?["maintenance"]).Bool("active")}|{joining?.Target}|{exchange != null}|{UnreadCount}|{roomFilter}|{roomQuery.Text}";
        if (!force && signature == lobbySignature) return;
        lobbySignature = signature;
        roomUnread = UnreadCount;
        var results = RoomResult.Search(rows, roomQuery.Text, roomFilter, DisplayCulture);
        var chosen = RoomResult.Select(results, selectedRoom, call.Str("room"));
        if (selectedRoom != chosen)
        {
            CancelRoomCheck();
            selectedRoom = chosen;
            showingDetail = false;
        }
        renderingRooms = true;
        try
        {
            roomCount.Text = $"{FilterTitle(roomFilter)}   {results.Length}";
            Label(filterButton!, T("筛选房间", "Filter rooms") + " · " + FilterTitle(roomFilter));
            roomList.Visibility = Visible(results.Length != 0);
            roomEmpty!.Visibility = Visible(results.Length == 0 && rows.Count != 0);
            noRooms!.Visibility = Visible(rows.Count == 0);
            roomRows.Apply(roomList, results, r => r.Id, PresentRoom);
            if (!ReferenceEquals(roomList.SelectedItem, roomRows.Get(selectedRoom))) roomList.SelectedItem = roomRows.Get(selectedRoom);
        }
        finally { renderingRooms = false; }
        roomColumns?.Fit(showingDetail && results.Length > 0, results.Length == 0);
        ShowRoomDetail();
    }
    private void PresentRoom(RoomResult result, ListRow row)
    {
        var room = result.Room;
        var active = result.Id == call.Str("room");
        var capacity = result.Capacity;
        var names = string.Join(english ? ", " : "、", result.Members);
        var waiting = capacity.Waiting == 0 ? "" : T($"{capacity.Waiting} 人候场", $"{capacity.Waiting} waiting");
        var details = active ? (UnreadCount > 0 ? T($"{UnreadCount} 条未读", $"{UnreadCount} unread") :
            call.Bool("formal") ? T("当前通话", "Current call") : T("正在候场", "Waiting to enter")) :
            capacity.Occupied == 0 ? T("暂无成员", "No members") :
            string.Join(" · ", new[] { waiting, names }.Where(s => s.Length > 0));
        var status = active ? T("当前", "Here") : !capacity.CanRequest ? T("已满", "Full") : $"{capacity.Occupied}/{capacity.Total}";
        var stamp = $"{room.Str("name").Length}:{room.Str("name")}|{details}|{status}|{room.Bool("password")}|{capacity}";
        if (row.Stamp == stamp) return;
        row.Stamp = stamp;
        var title = Text(room.Str("name"), 15, "ChirpHeading");
        var subtitle = Secondary(details);
        title.MaxLines = subtitle.MaxLines = 1;
        title.TextTrimming = subtitle.TextTrimming = TextTrimming.CharacterEllipsis;
        var text = Stack(title, subtitle);
        text.Spacing = 4;
        var picture = Thumbnail(SceneFor(result.Id));
        var label = active ? (FrameworkElement)Pill(status, Tone.Mint) : Secondary(status);
        var indicator = room.Bool("password") ? Line(label, Glyph("\uE72E", 13)) : null;
        if (indicator != null) indicator.ColumnSpacing = 5;
        var card = Line(text, picture, indicator ?? label);
        card.Padding = new Thickness(7, 9, 7, 9);
        row.Host.Content = card;
        var access = room.Bool("password") ? T("需要密码", "Password required") : T("无需密码", "No password");
        Label(row.Host, $"{room.Str("name")} · {access}\n{details}\n{Occupancy(room)}");
    }
    private void InspectRoom(string id)
    {
        if (section != "rooms" || id.Length == 0) return;
        if (selectedRoom != id) CancelRoomCheck();
        selectedRoom = id;
        showingDetail = true;
        ShowRoomDetail();
        roomColumns?.Fit(true);
        DispatcherQueue.TryEnqueue(() =>
        {
            if (section == "rooms" && roomDetail is { IsLoaded: true } &&
                selectedRoom == id && roomColumns?.RightVisible == true)
                (Microsoft.UI.Xaml.Input.FocusManager.FindFirstFocusableElement(roomDetail) as UIElement)?.Focus(FocusState.Keyboard);
        });
    }

    private bool MayJoin(JsonNode room) =>
        !(lobby?["maintenance"]).Bool("active") && RoomCapacity.From(room).CanRequest
        && joining == null && exchange == null && (call == null || call.Bool("formal"));

    private async Task JoinSelected()
    {
        var room = lobby.Rows("rooms").FirstOrDefault(x => x.Str("room") == selectedRoom);
        if (room == null || section != "rooms") return;
        if (call.Str("room") == selectedRoom) Navigate("stage");
        else if (MayJoin(room)) await Join(room);
        else InspectRoom(selectedRoom);
    }
    private void ShowRoomDetail()
    {
        if (roomDetail == null) return;
        var room = lobby.Rows("rooms").FirstOrDefault(x => x.Str("room") == selectedRoom);
        if (room is null)
        {
            roomDetailStamp = roomDetailId = "";
            roomDetail.Content = Blank("\uE721", T("试试其他关键词", "Try another search"), T("可以按房名、说明或成员查找。", "Search by room name, description or member."));
            return;
        }
        var id = room.Str("room");
        var current = call.Str("room") == id;
        var maintenance = (lobby?["maintenance"]).Bool("active");
        var stamp = $"{room.ToJsonString()}|{Entry}|{call.Bool("formal")}|{maintenance}|{exchange != null}|{joining != null}";
        if (roomDetailStamp == stamp) return;
        bool same = roomDetailId == id;
        var focused = same ? FocusedItem(roomDetail) : "";
        var offset = same && roomDetail.Content is ScrollViewer previous ? previous.VerticalOffset : 0;
        roomDetailStamp = stamp;
        roomDetailId = id;
        var capacity = RoomCapacity.From(room);
        var members = room.Rows("members").ToArray();
        var tags = Row(CoverLabel(room.Bool("password") ? T("需要密码", "Password required") : T("无需密码", "No password")));
        if (room.Bool("default")) tags.Children.Add(CoverLabel(T("默认房间", "Default room")));
        if (room.Bool("hasPlace")) tags.Children.Add(CoverLabel(T("已有你的位置", "Your place is held")));
        var name = Text(room.Str("name"), room.Str("name").Length > 28 ? 21 : 28, "ChirpOnCover");
        name.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
        name.IsTextSelectionEnabled = true;
        AutomationProperties.SetHeadingLevel(name, Microsoft.UI.Xaml.Automation.Peers.AutomationHeadingLevel.Level2);
        var hero = Stack(name, tags);
        hero.VerticalAlignment = VerticalAlignment.Bottom;
        var cover = Cover(SceneFor(id), hero);
        cover.SizeChanged += (_, args) =>
        {
            var w = args.NewSize.Width;
            hero.Margin = new Thickness(0, 0, w * (w < 405 ? .28 : .36), 0);
        };
        var protectedRoom = room.Bool("password");
        var button = ActionButton(current ? T("返回通话", "Return to call") :
            protectedRoom ? T("输入房间密码", "Enter password") :
            call != null ? T("切换到此房间", "Switch to this room") : T("静音加入", "Join muted"),
            async () =>
            {
                if (selectedRoom != id || roomDetailStamp != stamp) return;
                if (current && call.Str("room") == id) Navigate("stage");
                else if (!current) await Join(room);
            }, true, current ? "\uE717" : protectedRoom ? "\uE72E" : "\uEC54");
        var canJoin = MayJoin(room);
        Identify(button, "JoinRoom");
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetAcceleratorKey(button, "Ctrl+Enter");
        button.IsEnabled = current || canJoin;
        var usage = Stack(Text(Occupancy(room), 14, "ChirpHeading"), SeatMeter(capacity));
        usage.Spacing = 4;
        usage.VerticalAlignment = VerticalAlignment.Center;
        var actions = Stack();
        if (room.Str("description") != "")
        {
            var description = Text(room.Str("description"), 15);
            description.IsTextSelectionEnabled = true;
            actions.Children.Add(description);
        }
        button.MinHeight = 44;
        actions.Children.Add(WithActions(usage, button, english ? 395 : 320));
        if (!current && !canJoin)
            actions.Children.Add(Secondary(maintenance ? T("维护期间暂停加入。", "Room entry is paused for maintenance.") :
                exchange != null ? T("请先结束正在进行的核验。", "Finish the current verification first.") :
                !capacity.CanRequest ? T("暂时没有空位。", "The room is full.") : joining != null ? T("正在检查入房条件。", "Checking room access.") :
                T("请先取消原房间的候场申请。", "Cancel the current room request first.")));
        else if (!current)
            actions.Children.Add(Secondary(T("加入时麦克风关闭。语音和消息采用端到端加密。", "Your mic starts muted. Voice and chat are end-to-end encrypted.")));
        var people = Stack(Heading(T("房间成员", "In the room"), 17));
        foreach (var p in members)
        {
            var isMe = CurrentUser == p.Str("account");
            people.Children.Add(Line(Caption(MemberName(p), Short(p.Str("account")), 15), Portrait(p, 40),
                isMe ? Pill(T("我", "You"), Tone.Mint) : Identify(Tool("\uE946", T($"查看{MemberName(p)}的账号", $"View account for {MemberName(p)}"),
                    () => Read(MemberName(p), CodeField(T("账号编号", "Account ID"), p.Str("account")))), "RoomMember_" + p.Str("entry"))));
        }
        if (members.Length == 0)
            people.Children.Add(Line(Caption(T("还没有正式成员", "Nobody in the room yet"),
                canJoin && !current && capacity.Waiting == 0 ? T("可以先加入，等朋友进来。", "Join now and wait for your friends.") : "", 14), Tile("\uE716")));
        else people.Children.Add(Secondary(T("昵称和头像由站点提供。请核对安全码确认身份。", "Names and pictures come from the site. Compare security codes to confirm identity.")));
        var interior = Stack(actions, Rule(), people);
        interior.Spacing = 18;
        interior.Padding = new Thickness(22, 18, 22, 22);
        var detail = Stack(cover, interior);
        detail.Spacing = 0;
        cover.CornerRadius = new CornerRadius(16, 16, 0, 0);
        var panel = new Border { Style = Design("ChirpPanel"), Child = detail };
        var host = Scroll(panel);
        host.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Height < 360;
            cover.MinHeight = Math.Max(compact ? 120 : 166, args.NewSize.Width / (compact ? 4.4 : 3.48));
            interior.Padding = compact ? new Thickness(16, 12, 16, 16) : new Thickness(22, 18, 22, 22);
        };
        if (offset > 0 || focused.Length != 0)
        {
            host.Loaded += Restore;
            void Restore(object sender, RoutedEventArgs args)
            {
                host.Loaded -= Restore;
                if (!ReferenceEquals(roomDetail?.Content, host) || roomDetailStamp != stamp) return;
                if (offset > 0) host.ChangeView(null, offset, null, true);
                if (section == "rooms" && roomColumns?.RightVisible == true) RestoreItem(host, focused);
            }
        }
        roomDetail.Content = host;
        if (!same && roomDetail.IsLoaded) Reveal(host, 6, 190);
    }

    private static Border CoverLabel(string label) =>
        new() { Style = Design("ChirpCoverTag"), Child = Text(label, 12, "ChirpOnCover") };

    private static Grid SeatMeter(RoomCapacity capacity)
    {
        var meter = new Grid { ColumnSpacing = 4, Margin = new Thickness(0, 7, 0, 0) };
        AutomationProperties.SetAccessibilityView(meter, Microsoft.UI.Xaml.Automation.Peers.AccessibilityView.Raw);
        for (int index = 0; index < Math.Min(10, capacity.Total); index++)
        {
            meter.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
            var segment = new Border { Style = Design(index < capacity.Joined ? "ChirpSeatMember" :
                index < capacity.Occupied ? "ChirpSeatWaiting" : "ChirpSeatFree") };
            Grid.SetColumn(segment, index);
            meter.Children.Add(segment);
        }
        return meter;
    }

    private async Task Join(JsonNode room)
    {
        if (!Online || !MayJoin(room)) return;
        var owner = sessionNumber;
        var target = room.Str("room");
        var previous = Entry;
        var attempt = joining = new EntryAttempt(target);
        var input = Identify(new PasswordBox { Header = T("房间密码", "Room password"), MaxLength = 256 }, "RoomPassword");
        string plan = "";
        try
        {
            if (room.Bool("password"))
            {
                var box = Dialogs.Box(XamlRoot, room.Str("name"), input, T("取消", "Cancel"), T("检查密码", "Check password"));
                box.IsPrimaryButtonEnabled = false;
                input.PasswordChanged += (_, _) => box.IsPrimaryButtonEnabled = input.Password.Length > 0;
                box.Opened += (_, _) => input.Focus(FocusState.Programmatic);
                if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
            }
            RequireSession(owner);
            if (!Checking()) return;
            EntryNotice.Message = T($"正在检查「{room.Str("name")}」", $"Checking {room.Str("name")}");
            EntryNotice.IsOpen = true;
            EntryNotice.ActionButton = ActionButton(T("取消", "Cancel"), CancelEntry);
            RefreshLobby();
            var result = await Rpc("preflight", new { room = target, name = room.Str("name"), password = input.Password, entry = previous, attempt = attempt.Id });
            input.Password = "";
            plan = result.Str("id");
            if (!Checking()) return;
            if (result.Bool("switching"))
            {
                var panel = Stack(Heading($"{RoomName(call.Str("room"))}  →  {room.Str("name")}", 18), Text(LeaveWarning()),
                    Secondary(T("确认后会再检查一次。检查通过再离开原房，之后申请新位置可能失败。", "Access will be checked again before leaving. A place in the new room cannot be guaranteed.")));
                if (!await Ask(T("离开并申请加入？", "Leave and request entry?"), panel, T("切换并静音加入", "Switch and join muted"), true)) return;
            }
            RequireSession(owner);
            if (!Checking()) return;
            attempt.Reserving = true;
            EntryNotice.Message = T("正在申请位置…", "Requesting a place…");
            var admitted = await Rpc("enter", new { id = plan, attempt = attempt.Id });
            plan = "";
            var id = admitted.Str("entry");
            if (attempt.Cancelled && id != "") await Rpc("leave", new { entry = id });
            else if (id == Entry) Navigate("stage");
        }
        catch (IOException e) when (attempt.Cancelled && e.Message != "ROOM_RELEASE_UNCONFIRMED") { }
        finally
        {
            input.Password = "";
            if (plan != "" && owner == sessionNumber) protocol?.Notify("cancelPlan", new { id = plan });
            if (joining == attempt)
            {
                joining = null;
                EntryNotice.IsOpen = false;
                EntryNotice.ActionButton = null;
                RefreshLobby();
            }
        }
        bool Checking() => !attempt.Cancelled && joining == attempt && owner == sessionNumber &&
            previous == Entry && section == "rooms" && selectedRoom == target;
    }
    // Bind the read-only check to its original selection. Once the reservation
    // has been sent, cancellation and the exact release receipt belong to Join.
    private void CancelRoomCheck()
    {
        if (joining is { Reserving: false, Cancelled: false }) _ = Run(CancelEntry, false);
    }
    private async Task CancelEntry()
    {
        if (joining is not { } attempt || attempt.Cancelled) return;
        attempt.Cancelled = true;
        EntryNotice.Message = T("正在取消…", "Cancelling…");
        await Rpc("cancelEnter", new { attempt = attempt.Id });
    }
    private string LeaveWarning() => T("离开会清空本次聊天、草稿和附件缓存，并停止传输。需要保留的文件请先另存。", "Leaving clears this chat, draft and attachment cache, and stops transfers. Save any files you want to keep first.");
    private async Task Leave()
    {
        var entry = Entry;
        if (entry == "") return;
        if (call.Bool("formal") && !await Ask(T("离开房间？", "Leave room?"), Text(LeaveWarning()), T("离开", "Leave"), danger: true)) return;
        if (Entry != entry) return;
        await CancelEntry();
        if (Entry != entry) return;
        MuteLocally();
        await Rpc("leave", new { entry });
    }
}
