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
        private readonly FrameworkElement left, header;
        private readonly Grid right;
        private readonly Grid? controls, editor;
        private readonly double minimum;
        private readonly Func<double, double> leftWidth;
        private readonly ColumnDefinition lead = new(), tail = new();
        private bool showRight, hideWideDetail;
        internal readonly Grid Host = new() { Style = Design("ChirpRoomWorkspace") };
        internal Button? Back { get; init; }
        internal bool Wide => Host.ActualWidth >= minimum;
        internal bool LeftVisible => left.Visibility == Visibility.Visible;
        internal bool RightVisible => right.Visibility == Visibility.Visible;
        internal Columns(FrameworkElement header, FrameworkElement left, Grid right, double minimum,
            Func<double, double> leftWidth, (Grid Controls, Grid Editor)? callBar = null)
        {
            this.minimum = minimum;
            this.header = header;
            this.left = left;
            this.right = right;
            this.leftWidth = leftWidth;
            Host.ColumnDefinitions.Add(lead);
            Host.ColumnDefinitions.Add(tail);
            Host.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            Host.RowDefinitions.Add(new RowDefinition());
            Host.Children.Add(header);
            Grid.SetRow(left, 1);
            Host.Children.Add(left);
            if (callBar is { } bar)
            {
                (controls, editor) = bar;
                // The room has one edge across both panes. The editor and voice
                // controls share an Auto row even when a draft grows to several lines.
                var rule = Rule();
                Grid.SetRow(rule, 2);
                Grid.SetColumnSpan(rule, 2);
                Grid.SetColumn(editor, 1);
                Grid.SetRow(editor, 3);
                Host.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                Host.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                Host.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
                Host.Children.Add(rule);
                Host.Children.Add(controls);
                Host.Children.Add(editor);
            }
            else right.Style = Design("ChirpRoomPane");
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
            // The right pane uses the full height on desktop. In a narrow
            // window the same header stays above either selected pane.
            Grid.SetColumnSpan(header, Wide ? 1 : 2);
            Grid.SetRow(right, Wide ? 0 : 1);
            Grid.SetRowSpan(right, Wide ? 2 : 1);
            if (controls != null && editor != null)
            {
                // On a single pane the call actions stay below the visible editor.
                Grid.SetRow(controls, Wide ? 3 : 4);
                Grid.SetColumnSpan(controls, Wide ? 1 : 2);
                editor.Visibility = Visible(both || showRight);
                // Continue the chat background through the shared bottom row.
                right.Style = editor.Style = Design(both ? "ChirpWideChatPane" : "ChirpChatPane");
            }
            else right.BorderThickness = new Thickness(both ? 1 : 0, 0, 0, 0);
            var width = Host.ActualWidth - Host.BorderThickness.Left - Host.BorderThickness.Right;
            lead.Width = both ? new GridLength(leftWidth(width)) :
                showRight ? new GridLength(0) : new GridLength(1, GridUnitType.Star);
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
        roomQuery = Identify(SearchBox(T("搜索房间或成员", "Search rooms or people"), T("搜索房间", "Find a room")), "RoomSearch");
        roomQuery.Style = Design("ChirpRoomSearch");
        roomQuery.SizeChanged += (sender, args) => ((TextBox)sender).PlaceholderText =
            args.NewSize.Width < 234 * systemUI.TextScaleFactor ? T("搜索房间", "Find a room") : T("搜索房间或成员", "Search rooms or people");
        var count = roomCount = Secondary("");
        roomList = Identify(ListBoxView(T("房间列表", "Room list")), "RoomDirectory");
        roomList.ItemContainerStyle = Design("ChirpRoomItem");
        roomList.Resources["ListViewItemCornerRadius"] = new CornerRadius(8);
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
        var filter = filterButton = Identify(new Button { Content = Glyph("\uE71C"), Style = Design("ChirpTool") }, "RoomFilter");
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
        filter.Flyout = menu;
        var clear = Identify(ActionButton(T("清除搜索与筛选", "Clear search and filters"), () =>
        {
            roomFilter = RoomFilter.All;
            ((RadioMenuFlyoutItem)menu.Items[0]).IsChecked = true;
            roomQuery.Text = "";
            RefreshLobby(true);
            roomQuery.Focus(FocusState.Keyboard);
            return Task.CompletedTask;
        }), "ClearRoomSearch");
        static ScrollViewer Placeholder(StackPanel message)
        {
            message.VerticalAlignment = VerticalAlignment.Center;
            var host = Scroll(new Grid { Children = { message } });
            host.VerticalContentAlignment = VerticalAlignment.Stretch;
            return host;
        }
        roomEmpty = Identify(Placeholder(EmptyState(Gull.Search, T("没有匹配的房间", "No matching rooms"),
            T("试试其他房间名称、说明、编号或成员。", "Try a different room name, description, ID or member."), clear)), "EmptyRooms");
        noRooms = Identify(Placeholder(EmptyState(Gull.Friends, T("暂时没有房间", "No rooms yet"),
            T("管理员创建房间后，会显示在这里。", "Rooms created by the administrator will appear here."))), "NoRooms");
        var placeholder = new Grid { Children = { roomEmpty, noRooms } };
        var content = new Grid { Children = { roomList } };
        var search = SearchField(roomQuery);
        search.Margin = new Thickness(8, 0, 8, 0);
        var tools = ActionGrid(search, filter);
        tools.ColumnSpacing = 0;
        filter.Margin = new Thickness(0, 0, 2, 0);
        count.Margin = new Thickness(10, 0, 0, 0);
        Grid.SetRow(count, 1);
        tools.Children.Add(count);
        var master = Split(tools, content);
        master.RowSpacing = 2;
        master.Padding = new Thickness(10, 0, 10, 6);
        var back = Identify(Tool("\uE72B", T("返回房间列表", "Back to rooms"), () =>
        {
            CancelRoomCheck();
            showingDetail = false;
            roomColumns?.Fit(false);
            roomList?.Focus(FocusState.Keyboard);
            return Task.CompletedTask;
        }), "BackToRooms");
        back.Margin = new Thickness(0, 0, 8, 0);
        var header = Line(Heading(T("房间", "Rooms"), 26), back,
            trailing: Identify(Tool("\uE72C", T("刷新大厅", "Refresh lobby"), Refresh), "RefreshRooms"));
        // Share the header in single-pane mode. On desktop the cover starts
        // level with the directory, directly below the window caption.
        header.ColumnSpacing = 0;
        var detailPane = new Grid { Children = { roomDetail } };
        var columns = roomColumns = new Columns(header, master, detailPane, 720,
            width => Math.Min(width * .39, 344)) { Back = back };
        lobbyPage = columns.Host;
        lobbyPage.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Height < 520;
            header.Padding = compact ? new Thickness(20, 6, 12, 6) : new Thickness(20, 22, 12, 14);
            // Keep room rows reachable when notices and the return button share a short window.
            var inline = args.NewSize.Height < 280 * systemUI.TextScaleFactor;
            tools.RowSpacing = inline ? 0 : compact ? 2 : 8;
            Grid.SetColumnSpan(search, inline ? 1 : 2);
            Grid.SetRow(filter, inline ? 0 : 1);
            count.Visibility = Visible(!inline);
            // Keep the search box and filter stationary even at zero results.
            var target = columns.Wide ? detailPane : content;
            if (placeholder.Parent == target) return;
            if (placeholder.Parent is Grid parent) parent.Children.Remove(placeholder);
            target.Children.Add(placeholder);
        };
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
            roomCount.Text = $"{FilterTitle(roomFilter)}  ·  {results.Length}";
            Label(filterButton!, T("筛选房间", "Filter rooms") + " · " + FilterTitle(roomFilter));
            roomList.Visibility = Visible(results.Length != 0);
            roomEmpty!.Visibility = Visible(results.Length == 0 && rows.Count != 0);
            noRooms!.Visibility = Visible(rows.Count == 0);
            roomRows.Apply(roomList, results, r => r.Id, PresentRoom);
            if (!ReferenceEquals(roomList.SelectedItem, roomRows.Get(selectedRoom))) roomList.SelectedItem = roomRows.Get(selectedRoom);
        }
        finally { renderingRooms = false; }
        roomColumns?.Fit(showingDetail && results.Length > 0);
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
        text.Spacing = 2;
        var picture = Thumbnail(SceneFor(result.Id), 44);
        picture.CornerRadius = new CornerRadius(8);
        var label = active ? (FrameworkElement)Pill(status, Tone.Mint) : Secondary(status);
        var indicator = room.Bool("password") ? Line(label, RoomLock()) : null;
        if (indicator != null) indicator.ColumnSpacing = 5;
        var card = Line(text, picture, indicator ?? label);
        card.Padding = new Thickness(14, 11, 14, 11);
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

    private void ShowRoomDetail()
    {
        if (roomDetail == null) return;
        var room = lobby.Rows("rooms").FirstOrDefault(x => x.Str("room") == selectedRoom);
        if (room is null)
        {
            roomDetailStamp = roomDetailId = "";
            roomDetail.Content = null;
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
        var protectedRoom = room.Bool("password");
        var access = protectedRoom ? T("需要密码", "Password required") : T("无需密码", "No password");
        if (room.Bool("default")) access += T("  ·  默认房间", "  ·  Default room");
        if (room.Bool("hasPlace")) access += T("  ·  已有你的位置", "  ·  Your place is held");
        var name = Text(room.Str("name"), room.Str("name").Length > 28 ? 21 : 30, "ChirpOnCover");
        name.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
        name.IsTextSelectionEnabled = true;
        AutomationProperties.SetHeadingLevel(name, Microsoft.UI.Xaml.Automation.Peers.AutomationHeadingLevel.Level2);
        var hero = Stack(name, Text(access, 14, "ChirpOnCover"));
        hero.Spacing = 6;
        hero.VerticalAlignment = VerticalAlignment.Bottom;
        var cover = Cover(SceneFor(id), hero);
        cover.CornerRadius = new CornerRadius(0);
        cover.SizeChanged += (_, args) =>
        {
            var w = args.NewSize.Width;
            hero.Margin = new Thickness(0, 0, w * (w < 405 ? .28 : .36), 0);
        };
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
        button.IsEnabled = current || canJoin;
        var usage = Stack(Text(Occupancy(room)), SeatMeter(capacity));
        usage.HorizontalAlignment = HorizontalAlignment.Left;
        usage.Spacing = 8;
        usage.VerticalAlignment = VerticalAlignment.Center;
        var actions = Stack();
        if (room.Str("description") != "")
        {
            var description = Text(room.Str("description"), 15);
            description.IsTextSelectionEnabled = true;
            actions.Children.Add(description);
        }
        button.MinHeight = 42;
        button.CornerRadius = new CornerRadius(8);
        actions.Children.Add(WithActions(usage, button, english ? 395 : 320));
        if (!current && !canJoin)
            actions.Children.Add(Secondary(maintenance ? T("维护期间暂停加入。", "Room entry is paused for maintenance.") :
                exchange != null ? T("请先结束正在进行的核验。", "Finish the current verification first.") :
                !capacity.CanRequest ? T("暂时没有空位。", "The room is full.") : joining != null ? T("正在检查入房条件。", "Checking room access.") :
                T("请先取消原房间的候场申请。", "Cancel the current room request first.")));
        else if (!current)
            actions.Children.Add(Secondary(T("默认关闭麦克风加入", "Your mic starts muted.")));
        var summary = Stack(actions, Rule(), Heading(T("房间成员", "In the room"), 17));
        var interior = Split(summary, RoomMembers(members, canJoin && !current && capacity.Waiting == 0));
        var detail = Split(cover, interior);
        detail.RowSpacing = 0;
        var host = Scroll(detail);
        host.VerticalContentAlignment = VerticalAlignment.Stretch;
        host.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Height < 600;
            cover.MinHeight = compact ? Math.Clamp(args.NewSize.Width / 4, 112, 144) :
                Math.Clamp(args.NewSize.Width / 3.3, 160, args.NewSize.Height * .36);
            summary.Spacing = compact ? 12 : 20;
            actions.Spacing = compact ? 10 : 16;
            interior.Padding = compact ? new Thickness(24, 12, 24, 12) : new Thickness(24, 22, 24, 22);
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

    private static FontIcon RoomLock()
    {
        var icon = Glyph("\uE72E", 13);
        icon.Style = Design("ChirpQuietIcon");
        return icon;
    }

    private StackPanel RoomMembers(JsonNode[] members, bool canBeFirst)
    {
        if (members.Length == 0)
        {
            var art = new Viewbox { Child = Illustration(Gull.Friends, 112) };
            var hint = Secondary(canBeFirst
                ? T("房间里还没人，可以先加入等朋友。", "Nobody here yet. Join now and wait for friends.")
                : T("还没有正式成员", "Nobody in the room yet"), 14);
            hint.TextAlignment = TextAlignment.Center;
            var empty = Stack(art, hint);
            empty.VerticalAlignment = VerticalAlignment.Center;
            FitToViewport(empty, height =>
            {
                art.Visibility = Visible(height >= 480);
                art.Width = art.Height = height < 640 ? 72 : 112;
            });
            return empty;
        }
        var people = Stack();
        foreach (var p in members)
        {
            var isMe = CurrentUser == p.Str("account");
            people.Children.Add(Line(Caption(MemberName(p), Short(p.Str("account")), 15), Portrait(p, 40),
                isMe ? Pill(T("我", "You"), Tone.Mint) : Identify(Tool("\uE946", T($"查看{MemberName(p)}的账号", $"View account for {MemberName(p)}"),
                    () => Read(MemberName(p), CodeField(T("账号编号", "Account ID"), p.Str("account")))), "RoomMember_" + p.Str("entry"))));
        }
        people.Children.Add(Secondary(T("昵称和头像由服务器提供。请核对安全码确认身份。", "Names and pictures come from the server. Compare security codes to confirm identity.")));
        return people;
    }

    private static Border CoverLabel(string label) =>
        new() { Style = Design("ChirpCoverTag"), Child = Text(label, 12, "ChirpOnCover") };

    private static Grid SeatMeter(RoomCapacity capacity)
    {
        var meter = new Grid { ColumnSpacing = 4 };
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
    private async Task<bool> ConfirmLeave()
    {
        var question = Heading(T("您确认要离开房间吗？", "Do you want to leave this room?"), 18);
        question.TextAlignment = TextAlignment.Center;
        var box = Dialogs.Box(XamlRoot, "", question, T("取消", "Cancel"), T("离开房间", "Leave room"),
            defaultPrimary: false, minWidth: 296, danger: true, showMute: false);
        box.Resources["ContentDialogMinHeight"] = 0d;
        box.Resources["ContentDialogTitleMargin"] = new Thickness(0);
        box.Resources["ContentDialogPadding"] = new Thickness(20, 18, 20, 18);
        AutomationProperties.SetName(box, question.Text);
        return await Dialogs.Show(box) == ContentDialogResult.Primary;
    }
    private async Task Leave()
    {
        var entry = Entry;
        if (entry == "") return;
        if (call.Bool("formal") && !await ConfirmLeave()) return;
        if (Entry != entry) return;
        await CancelEntry();
        if (Entry != entry) return;
        MuteLocally();
        await Rpc("leave", new { entry });
    }
}
