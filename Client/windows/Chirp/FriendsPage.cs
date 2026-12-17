using System.Text;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private Grid? peoplePage;
    private TextBox? friendQuery;
    private ComboBox? contactCategory;
    private ListView? contacts;
    private TextBlock? contactCount;
    private Canvas? contactIllustration;
    private string contactsKey = "";
    private long validDirectoryUntil;

    private Grid FriendsView()
    {
        if (peoplePage != null) { RefreshContacts(); return peoplePage; }
        var searchHint = T("昵称、备注、平台、编号或指纹", "Name, label, platform, ID or fingerprint");
        friendQuery = Identify(SearchBox(searchHint, T("搜索联系人", "Find a contact")), "FriendsSearch");
        friendQuery.SizeChanged += (sender, args) => ((TextBox)sender).PlaceholderText =
            args.NewSize.Width < 185 * systemUI.TextScaleFactor ? T("搜索", "Search") :
            args.NewSize.Width < 305 * systemUI.TextScaleFactor
            ? T("搜索联系人", "Find a contact") : searchHint;
        var large = systemUI.TextScaleFactor > 1.5;
        contactCategory = Identify(Choice(T("查看", "Show"), [T("已核验设备", large ? "Verified" : "Verified devices"),
            T("成员目录", large ? "Members" : "Member directory"), T("黑名单", "Blacklist")], 0), "FriendsCategory");
        contactCategory.Header = null;
        Label(contactCategory, T("联系人类别", "Contact group"));
        contactCount = Secondary("");
        contacts = Identify(ListBoxView(T("好友与成员", "Friends and members")), "ContactDirectory");
        var refresh = Identify(Tool("\uE72C", T("刷新好友", "Refresh friends"), Refresh), "RefreshFriends");
        var manage = Identify(Tool("\uE8B7", T("管理未核验设备", "Manage unverified devices"), ManageTrust), "ManageTrust");
        var actions = Row(manage, refresh);
        actions.VerticalAlignment = VerticalAlignment.Center;
        var title = Stack(Heading(T("好友", "Friends"), 30), contactCount);
        title.Spacing = 5;
        title.VerticalAlignment = VerticalAlignment.Center;
        var illustration = contactIllustration = Illustration(Gull.Friends, 78);
        var label = Line(title, illustration);
        illustration.RegisterPropertyChangedCallback(VisibilityProperty, (_, _) => label.ColumnSpacing = illustration.Visibility == Visibility.Visible ? 12 : 0);
        var header = Line(label, trailing: actions);
        friendQuery.TextChanged += (_, _) => RefreshContacts(true);
        contactCategory.SelectionChanged += (_, _) =>
        {
            manage.Visibility = Visible(contactCategory.SelectedIndex == 0);
            RefreshContacts(true);
            if (contacts.IsLoaded) Reveal(contacts, 5, 165);
        };
        peoplePage = DirectoryPage(header, contactCategory, friendQuery, contacts, english ? 625 : 530);
        peoplePage.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Height < 470;
            illustration.Visibility = Visible(!compact && args.NewSize.Width >= 720 && directory.List("friends").Count != 0);
            contactCount.Visibility = Visible(!compact);
        };
        RefreshContacts(true);
        return peoplePage;
    }
    private void FriendsUpdated()
    {
        validDirectoryUntil = directory.Num("deadline");
        RefreshContacts();
    }
    private static bool Matches(JsonNode item, string term) => IdentityDirectory.Matches(item, term);

    private void RefreshContacts(bool force = false)
    {
        if (contacts is null || contactCategory == null || friendQuery == null || contactCount == null || !Online) return;
        var kind = contactCategory.SelectedIndex;
        if (contactIllustration != null && peoplePage is { ActualWidth: >= 720, ActualHeight: >= 470 })
            contactIllustration.Visibility = Visible(directory.List("friends").Count != 0);
        var rows = directory.List(kind switch { 1 => "members", 2 => "blacklist", _ => "friends" });
        var digest = $"{directory.Num("used")}|{kind}|{call == null}|{validDirectoryUntil > AudioService.Now}|{rows.ToJsonString()}";
        if (!force && contactsKey == digest) return;
        contactsKey = digest;
        var search = friendQuery.Text.Trim();
        var friends = kind == 0 ? IdentityDirectory.Friends(rows.OfType<JsonNode>(), search) : [];
        var deviceCount = friends.Sum(f => f.Devices.Length);
        var filtered = kind == 0 ? [] : rows.OfType<JsonNode>().Where(p => Matches(p, search))
            .OrderByDescending(p => p.Bool("authorized"))
            .ThenBy(MemberName, StringComparer.CurrentCultureIgnoreCase).ThenBy(p => p.Str("id"), StringComparer.Ordinal).ToArray();
        var expanded = contacts.Items.OfType<Expander>().Where(e => e.IsExpanded).Select(e => e.Tag).ToHashSet();
        contacts.Items.Clear();
        contactCount.Text = kind switch
        {
            1 => T($"{filtered.Length} 位成员 · 加入同一房间后可互相核验。", $"{filtered.Length} members · Join the same room to verify each other."),
            2 => T($"{filtered.Length} 台设备 · 由服务器提供，仅供查看", $"{filtered.Length} devices · Read-only list from the server"),
            _ => T($"{friends.Length} 位好友 · {deviceCount} 台设备 · 备注仅自己可见",
                $"{friends.Length} friends · {deviceCount} devices · Labels are private")
        };
        var used = directory.Num("used");
        var limit = directory.Num("limit");
        if (kind == 0 && limit > 0 && used >= limit)
        {
            var manage = ActionButton(T("管理未核验设备", "Manage unverified devices"), ManageTrust);
            contacts.Items.Add(Card(Text(T($"信任库已用 {used:N0} 字节，上限为 {limit:N0} 字节。",
                $"Trust storage uses {used:N0} bytes. The limit is {limit:N0} bytes.")), manage));
        }
        if (friends.Length == 0 && filtered.Length == 0)
        {
            var rooms = call == null ? Identify(ActionButton(T("查看房间", "Browse rooms"), () =>
            {
                Navigate("rooms");
                return Task.CompletedTask;
            }, glyph: "\uE80F"), "FriendsRooms") : null;
            var clear = ActionButton(T("清除搜索", "Clear search"), () =>
            {
                friendQuery.Text = "";
                friendQuery.Focus(FocusState.Keyboard);
                return Task.CompletedTask;
            });
            var empty = search.Length != 0 ? EmptyState(Gull.Search, T("没有匹配项", "No matches"),
                    T("试试其他昵称或编号。", "Try another name or ID."), clear) :
                kind == 0 ? EmptyState(Gull.Friends, T("还没有核验过的好友", "No verified friends yet"),
                    call == null ? T("加入同一房间，在对方的卡片上点「发起核验」。", "Join the same room and select Verify on your friend's card.") :
                        T("在房间里，点对方卡片上的「发起核验」。", "Select Verify on your friend's card in the room."), rooms) :
                kind == 1 ? EmptyState(Gull.Search, T("暂无成员", "No members yet"), T("成员加入后会显示在这里。", "Members will appear here when they join.")) :
                    EmptyState(Gull.Friends, T("黑名单为空", "The blacklist is empty"),
                        T("服务器没有列出被封禁或撤销的设备。", "The server lists no banned or revoked devices."));
            contacts.Items.Add(Card(empty));
            return;
        }
        if (kind == 0) PageItems(contacts, friends, f => FriendCard(f, expanded.Contains(f.Profile.Str("account"))));
        else PageItems(contacts, filtered, row => Contact(row, kind));
    }
    private void PageItems<TItem>(ListView list, TItem[] rows, Func<TItem, FrameworkElement> make)
    {
        int position = 0;
        // Bound avatar work and XAML creation for large site directories.
        void Append()
        {
            int end = Math.Min(rows.Length, position + 40);
            while (position < end) list.Items.Add(make(rows[position++]));
            if (position < rows.Length)
            {
                var more = new Button { Content = T("显示更多", "Show more"), Style = Design("ChirpButton"), HorizontalAlignment = HorizontalAlignment.Center };
                more.Click += (_, _) => { list.Items.Remove(more); Append(); };
                list.Items.Add(more);
            }
        }
        Append();
    }
    private FrameworkElement Contact(JsonNode row, int kind)
    {
        var who = MemberName(row);
        if (kind == 1)
            return Card(Line(Caption(who, Short(row.Str("account"), 16)), Portrait(row, 46)));
        var reason = DeviceStatus(row);
        var summary = Caption(who, T("设备编号 ", "Device ID ") + Short(row.Str("id"), 16));
        var blockedHeader = WithActions(summary, Pill(reason, Tone.Rose), english ? 228 : 192);
        blockedHeader.Padding = new Thickness(2, 12, 6, 12);
        return Identify(Disclosure(blockedHeader, DeviceFields(row),
            T($"查看 {who} 的设备和指纹，{reason}", $"Device and fingerprint for {who}, {reason}")), "BlockedDevice_" + row.Str("id"));
    }

    private Expander FriendCard(FriendAccount friend, bool expanded)
    {
        var row = friend.Profile;
        var account = row.Str("account");
        var who = row.Str("label");
        var name = row.Str("name");
        var count = friend.Devices.Length;
        var devices = T($"{count} 台设备", count == 1 ? "1 device" : $"{count} devices");
        var subtitle = name == "" || name == who ? Short(account, 16) : $"{name}  ·  {Short(account)}";
        var title = Caption(who, subtitle);
        var display = (TextBlock)title.Children[0];
        display.MaxLines = 2;
        display.TextTrimming = TextTrimming.CharacterEllipsis;
        ToolTipService.SetToolTip(display, who);
        var portrait = Portrait(row, 46);
        SetPortraitName(portrait, who);
        var header = Line(WithActions(title, Pill(devices), 210), portrait);
        header.Padding = new Thickness(2, 12, 6, 12);
        var details = Stack();
        var card = Identify(Disclosure(header, details, $"{who} · {devices}"), "FriendAccount_" + account);
        card.Tag = account;
        card.Expanding += (_, _) =>
        {
            if (details.Children.Count != 0) return;
            details.Children.Add(ActionButton(T("编辑备注", "Edit label"), () => EditFriend(row, false), glyph: "\uE70F"));
            foreach (var device in friend.Devices)
            {
                details.Children.Add(Rule());
                details.Children.Add(FriendDevice(device));
            }
        };
        card.IsExpanded = expanded;
        return card;
    }

    private FrameworkElement FriendDevice(JsonNode row)
    {
        var verified = row.Bool("authorized") && validDirectoryUntil > AudioService.Now;
        var fingerprint = T("指纹 ", "Fingerprint ") + Short(row.Str("fingerprint"));
        var status = verified ? T("授权有效", "Authorized") : T("授权不可用", "Unavailable");
        var identity = Stack(Row(PlatformBadge(row), Pill(status, verified ? Tone.Mint : Tone.Amber)), Secondary(fingerprint));
        identity.Spacing = 4;
        var info = Tool("\uE946", T("查看设备和指纹", "Device and fingerprint"),
            () => Read(row.Str("label"), DeviceIdentity(row)));
        var remove = DestructiveButton(T("移除信任", "Remove trust"), () => EditFriend(row, true), "\uE711");
        return Identify(WithActions(identity, Row(info, remove), english ? 420 : 355), "FriendDevice_" + row.Str("id"));
    }
    private FrameworkElement LabelGuide(TextBox input, JsonNode peer, bool inRoom = false)
    {
        var count = Secondary("");
        var nickname = peer.Str("name");
        Button? fill = null;
        if (!inRoom && DesktopText.ValidLabel(nickname))
        {
            fill = Identify(new Button { Content = T("填入对方昵称", "Use their nickname"), Style = Design("ChirpButton") }, "UseFriendNickname");
            fill.Click += (_, _) =>
            {
                if (!input.IsEnabled) return;
                input.Text = nickname;
            };
        }
        void Update()
        {
            var value = input.Text.Trim();
            int length = value.EnumerateRunes().Count();
            if (inRoom)
            {
                count.Text = length > 80 ? T("备注最多 80 个字符。", "Use up to 80 characters.") :
                    T("请换一个备注名。", "Choose a different name.");
                count.Visibility = Visible(value.Length > 0 && !DesktopText.ValidLabel(value));
            }
            else count.Text = (value.Length == 0 || DesktopText.ValidLabel(value) ? "" : T("请输入有效备注。", "Enter a valid label. ")) +
                    T($"{length} / 80 个字符", $"{length} / 80 characters");
            if (fill != null) fill.IsEnabled = input.IsEnabled && input.Text != nickname;
        }
        input.TextChanged += (_, _) => Update();
        input.IsEnabledChanged += (_, _) => Update();
        Update();
        if (inRoom)
        {
            var badge = Identify(PlatformBadge(peer), "VerificationPlatform");
            badge.VerticalAlignment = VerticalAlignment.Bottom;
            badge.Margin = new Thickness(0, 0, 0, 3);
            return Stack(WithActions(input, badge, 235), count);
        }
        return Line(count, trailing: fill);
    }

    private async Task EditFriend(JsonNode row, bool remove)
    {
        var previous = row.Str("label");
        string label = "";
        if (remove)
        {
            var panel = DeviceIdentity(row);
            panel.Children.Add(Text(T("仅在本机取消对这台设备的信任并隐藏私人备注。此操作不会同步到服务器或你的其他设备。同房时核验进度会更新，通话会继续。你可以在房内重新核验。",
                "This removes trust and hides the private label on this PC only. The change won’t sync to the server or your other devices. If you share a room, verification progress will update and the call will continue. You can verify again in the room.")));
            if (!await Ask(T("移除对此设备的信任？", "Remove trust in this device?"), panel, T("移除信任", "Remove trust"), danger: true)) return;
        }
        else
        {
            var input = Identify(new TextBox { Header = T("好友备注", "Friend label"), Text = previous, MaxLength = 160 }, "EditPrivateLabel");
            var box = Dialogs.Box(XamlRoot, T("编辑备注", "Edit label"),
                Stack(Line(Caption(MemberName(row), Short(row.Str("account"), 18)), Portrait(row, 42)), input, LabelGuide(input, row),
                    Secondary(T("同一好友的已核验设备共用这个备注，仅在你自己的设备之间加密同步。",
                        "This label applies to all verified devices for this friend and syncs privately across your devices."))),
                T("取消", "Cancel"), T("保存", "Save"));
            box.IsPrimaryButtonEnabled = false;
            input.TextChanged += (_, _) =>
            {
                var value = input.Text.Trim();
                box.IsPrimaryButtonEnabled = value != previous && DesktopText.ValidLabel(value);
            };
            if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
            label = input.Text.Trim();
            if (label == previous || !DesktopText.ValidLabel(label)) return;
        }
        var updated = await Rpc("friend", new
        {
            action = remove ? "remove" : "rename", account = row.Str("account"), device = row.Str("id"),
            fingerprint = row.Str("fingerprint"), previous, label
        });
        directory = SessionOrder.Latest(directory, updated);
        FriendsUpdated();
    }
}
