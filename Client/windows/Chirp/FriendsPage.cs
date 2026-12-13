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
    private string roomVerificationKey = "";
    private long validDirectoryUntil;

    private Grid FriendsView()
    {
        if (peoplePage != null) { RefreshContacts(); return peoplePage; }
        friendQuery = Identify(SearchBox(T("昵称、备注、编号或指纹", "Name, label, ID or fingerprint"), T("搜索联系人  Ctrl+F", "Find a contact  Ctrl+F")), "FriendsSearch");
        friendQuery.SizeChanged += (sender, args) => ((TextBox)sender).PlaceholderText =
            args.NewSize.Width < 185 * systemUI.TextScaleFactor ? T("搜索", "Search") :
            args.NewSize.Width < 260 * systemUI.TextScaleFactor
            ? T("搜索联系人", "Find a contact") : T("昵称、备注、编号或指纹", "Name, label, ID or fingerprint");
        var large = systemUI.TextScaleFactor > 1.5;
        contactCategory = Identify(Choice(T("查看", "Show"), [T("已核验设备", large ? "Verified" : "Verified devices"),
            T("成员目录", large ? "Members" : "Member directory"), T("核验请求", "Requests")], 0), "FriendsCategory");
        contactCategory.Header = null;
        Label(contactCategory, T("联系人类别", "Contact group"));
        contactCount = Secondary("");
        contacts = Identify(ListBoxView(T("好友与成员", "Friends and members")), "ContactDirectory");
        var verifyText = T("核验好友", "Verify friend");
        var codeText = T("我的核验码", "My verification code");
        var verify = Identify(ActionButton(verifyText, () => ReceiveCode(false), true, "\uE8FA"), "VerifyFriend");
        var code = Identify(ActionButton(codeText, MyCode, glyph: "\uED14"), "ShowMyCode");
        var refresh = Identify(Tool("\uE72C", T("刷新好友", "Refresh friends"), Refresh), "RefreshFriends");
        var verifyLabel = verify.Content;
        var codeLabel = code.Content;
        var verifyIcon = Glyph("\uE8FA");
        var codeIcon = Glyph("\uED14");
        var actions = Row(verify, code, refresh);
        actions.VerticalAlignment = VerticalAlignment.Center;
        var title = Stack(Heading(T("好友", "Friends"), 30), contactCount);
        title.Spacing = 5;
        title.VerticalAlignment = VerticalAlignment.Center;
        var illustration = contactIllustration = Illustration(Gull.Friends, 78);
        var label = Line(title, illustration);
        illustration.RegisterPropertyChangedCallback(VisibilityProperty, (_, _) => label.ColumnSpacing = illustration.Visibility == Visibility.Visible ? 12 : 0);
        var header = ActionGrid(label, actions);
        friendQuery.TextChanged += (_, _) => RefreshContacts(true);
        contactCategory.SelectionChanged += (_, _) =>
        {
            RefreshContacts(true);
            if (contacts.IsLoaded) Reveal(contacts, 5, 165);
        };
        peoplePage = DirectoryPage(header, contactCategory, friendQuery, contacts, english ? 625 : 530);
        peoplePage.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Height < 470;
            // Leave space for the first result even with an invitation, a call
            // and enlarged text. Keep the same button instances and tab order.
            var width = (args.NewSize.Width - peoplePage.Padding.Left - peoplePage.Padding.Right) / systemUI.TextScaleFactor;
            var wrap = width < (english ? 745 : 640);
            var icons = wrap && (width < (english ? 376 : 312) || args.NewSize.Height < 335 * systemUI.TextScaleFactor);
            if (icons != (verify.Content is FontIcon))
            {
                verify.Content = icons ? verifyIcon : verifyLabel;
                code.Content = icons ? codeIcon : codeLabel;
                ToolTipService.SetToolTip(verify, icons ? verifyText : null);
                ToolTipService.SetToolTip(code, icons ? codeText : null);
            }
            ArrangeActions(header, label, actions, wrap && !icons);
            illustration.Visibility = Visible(!compact && args.NewSize.Width >= 720 && directory.List("friends").Count != 0);
            contactCount.Visibility = Visible(!compact);
        };
        RefreshContacts(true);
        return peoplePage;
    }
    private async Task MyCode()
    {
        var owner = sessionNumber;
        if (validDirectoryUntil <= AudioService.Now) await Refresh();
        string link = directory.Str("code");
        if (!link.StartsWith("chirp://verify?", StringComparison.Ordinal) || AudioService.Now >= validDirectoryUntil)
            throw new IOException("AUTHORIZATION_STALE");
        var image = await Dialogs.Qr(link);
        RequireSession(owner);
        Label(image, T("本机好友核验码", "This device's friend verification code"));
        await Read(T("我的核验码", "My verification code"), Stack(QrSurface(image),
            Secondary(T("让朋友扫描以核验这台设备。只向认识的人分享，换设备后需要重新核验。", "Share with people you know to verify this device. A new device needs a separate check.")),
            CodeField(T("本机设备指纹", "Device fingerprint"), me.Str("fingerprint")),
            Row(ActionButton(T("保存 PNG", "Save PNG"), () => SaveCode(link, false), glyph: "\uE74E"),
                ActionButton(T("复制链接", "Copy link"), () =>
                {
                    Copy(link);
                    Notice(T("链接已复制", "Link copied"), InfoBarSeverity.Success);
                    return Task.CompletedTask;
                }, glyph: "\uE8C8"))));
    }
    private void FriendsUpdated()
    {
        validDirectoryUntil = directory.Num("deadline");
        RefreshContacts();
    }
    private static bool Matches(JsonNode item, string term) =>
        new[] { "account", "id", "device", "name", "label", "fingerprint", "request" }.Any(k => item.Str(k).Contains(term, StringComparison.CurrentCultureIgnoreCase));

    private JsonNode[] RoomVerificationTargets() =>
        IdentityDirectory.RoomTargets(call, AudioService.Now - roomSnapshotAt).ToArray();

    private string RoomVerificationKey(JsonNode[] targets) =>
        (exchange == null ? "" : "busy|") + string.Join("|", targets.Select(p => p.Str("verification")));

    private void RefreshRoomVerifications()
    {
        if (contacts != null && roomVerificationKey != RoomVerificationKey(RoomVerificationTargets()))
            RefreshContacts();
    }

    private void RefreshContacts(bool force = false)
    {
        if (contacts is null || contactCategory == null || friendQuery == null || contactCount == null || !Online) return;
        var kind = contactCategory.SelectedIndex;
        if (contactIllustration != null && peoplePage is { ActualWidth: >= 720, ActualHeight: >= 470 })
            contactIllustration.Visibility = Visible(directory.List("friends").Count != 0);
        var rows = kind switch { 1 => directory.List("members"), 2 => lobby.List("invitations"), _ => directory.List("friends") };
        var targets = RoomVerificationTargets();
        roomVerificationKey = RoomVerificationKey(targets);
        var digest = $"{kind}|{validDirectoryUntil > AudioService.Now}|{roomVerificationKey}|{rows.ToJsonString()}";
        if (!force && contactsKey == digest) return;
        contactsKey = digest;
        var search = friendQuery.Text.Trim();
        var source = kind == 2 ? IdentityDirectory.Requests(lobby, targets) : rows.OfType<JsonNode>();
        var filtered = source.Where(p => Matches(p, search))
            .OrderByDescending(p => kind == 2 ? p.Bool("incoming") : p.Bool("authorized"))
            .ThenBy(MemberName, StringComparer.CurrentCultureIgnoreCase).ToArray();
        contacts.Items.Clear();
        contactCount.Text = kind switch
        {
            1 => T($"{filtered.Length} 位成员 · 昵称和头像仅供参考，请与本人核对安全码。", $"{filtered.Length} members · Names and pictures are hints. Compare the code with the person."),
            2 => T($"{filtered.Length} 条请求 · 只接受来自熟人的邀请", $"{filtered.Length} requests · Only accept invitations from people you know"),
            _ => T($"{filtered.Length} 台设备 · 备注仅自己可见", $"{filtered.Length} devices · Labels are private")
        };
        if (kind != 2 && targets.Length != 0)
        {
            var view = Identify(ActionButton(T("查看请求", "View requests"), () =>
            {
                friendQuery.Text = "";
                contactCategory.SelectedIndex = 2;
                return Task.CompletedTask;
            }), "ViewRoomRequests");
            contacts.Items.Add(Card(Line(Caption(T("当前房间待核验", "Room verification"),
                T($"还有 {targets.Length} 台设备需要核验。", $"{targets.Length} devices need verification.")), Tile("\uE72E"), view)));
        }
        if (filtered.Length == 0)
        {
            var directoryButton = ActionButton(T("查看成员目录", "Browse members"), () =>
            {
                contactCategory.SelectedIndex = 1;
                return Task.CompletedTask;
            }, glyph: "\uE716");
            var clear = ActionButton(T("清除搜索", "Clear search"), () =>
            {
                friendQuery.Text = "";
                friendQuery.Focus(FocusState.Keyboard);
                return Task.CompletedTask;
            });
            var empty = search.Length != 0 ? EmptyState(Gull.Search, T("没有匹配项", "No matches"),
                    T("试试其他昵称或编号。", "Try another name or ID."), clear) :
                kind == 0 ? EmptyState(Gull.Friends, T("还没有核验过的好友", "No verified friends yet"),
                    T("从成员目录发送邀请，或扫描朋友的核验码。进入同一房间前，需要互相核验设备。", "Invite from the directory or scan a friend's code. You need mutual device verification to share a room."), directoryButton) :
                kind == 1 ? EmptyState(Gull.Search, T("暂无成员", "No members yet"), T("成员加入后会显示在这里。", "Members will appear here when they join.")) :
                    EmptyState(Gull.Mail, T("暂无核验请求", "No requests yet"), T("收到的邀请和房间核验请求会显示在这里。", "Invitations and room requests will appear here."));
            contacts.Items.Add(Card(empty));
            return;
        }
        PageItems(contacts, filtered, row => Contact(row, kind));
    }
    private void PageItems(ListView list, JsonNode[] rows, Func<JsonNode, FrameworkElement> make)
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
        string who = MemberName(row);
        if (kind == 1)
            return Card(Line(WithActions(Caption(who, Short(row.Str("account"), 16)),
                ActionButton(T("邀请核验", "Verify"), () => VerifyPerson(row, true), glyph: "\uE8FA"), 214), Portrait(row, 46)));
        if (kind == 2)
        {
            bool incoming = row.Bool("incoming");
            var action = incoming ? ActionButton(T("查看邀请", "Review invite"), () => ReviewInvitation(row)) :
                ActionButton(T("发起核验", "Verify"), () => VerifyPerson(row));
            action.IsEnabled = exchange == null;
            var context = row.Str("verification") == "" ? T("好友邀请", "Invitation") : T("当前房间", "Current room");
            var detail = context + "  ·  " + T("指纹 ", "Fingerprint ") + Short(row.Str("fingerprint"));
            return Card(Line(WithActions(Caption(who, detail), action, english ? 285 : 238), Tile(incoming ? "\uE715" : "\uE72E", incoming ? Tone.Iris : Tone.Blue)));
        }
        var verified = row.Bool("authorized") && validDirectoryUntil > AudioService.Now;
        var name = row.Str("name");
        var fingerprint = T("指纹 ", "Fingerprint ") + Short(row.Str("fingerprint"));
        var title = Caption(who, name == "" || name == who ? fingerprint : $"{name}  ·  {fingerprint}");
        var status = verified ? T("授权有效", "Authorized") : T("授权不可用", "Unavailable");
        var display = (TextBlock)title.Children[0];
        display.MaxLines = 2;
        display.TextTrimming = TextTrimming.CharacterEllipsis;
        ToolTipService.SetToolTip(display, who);
        var badge = Pill(status, verified ? Tone.Mint : Tone.Amber);
        var header = Line(WithActions(title, badge, english ? 228 : 192), Portrait(row, 46));
        header.Padding = new Thickness(2, 12, 6, 12);
        var actions = Row(ActionButton(T("编辑备注", "Edit label"), () => EditFriend(row, false), glyph: "\uE70F"));
        if (verified) actions.Children.Add(ActionButton(T("再次核验", "Verify again"), () => VerifyPerson(row), glyph: "\uE73E"));
        actions.Children.Add(DestructiveButton(T("移除信任", "Remove trust"), () => EditFriend(row, true), "\uE711"));
        var details = DeviceFields(row);
        details.Children.Insert(0, actions);
        return Disclosure(header, details, T($"查看 {who} 的设备和指纹，{status}", $"Device and fingerprint for {who}, {status}"));
    }
    private FrameworkElement LabelGuide(TextBox input, string nickname)
    {
        var count = Secondary("");
        Button? fill = null;
        if (DesktopText.ValidLabel(nickname))
        {
            fill = Identify(new Button { Content = T("填入对方昵称", "Use their nickname"), Style = Design("ChirpButton") }, "UseFriendNickname");
            fill.Click += (_, _) =>
            {
                if (input.IsEnabled) input.Text = nickname;
            };
        }
        void Update()
        {
            var value = input.Text.Trim();
            int bytes = System.Text.Encoding.UTF8.GetByteCount(value);
            count.Text = (value.Length == 0 || DesktopText.ValidLabel(value) ? "" : T("请输入有效备注。", "Enter a valid label. ")) +
                T($"{bytes} / 64 字节", $"{bytes} / 64 bytes");
            if (fill != null) fill.IsEnabled = input.IsEnabled && input.Text != nickname;
        }
        input.TextChanged += (_, _) => Update();
        input.IsEnabledChanged += (_, _) => Update();
        Update();
        return Line(count, trailing: fill);
    }

    private async Task EditFriend(JsonNode row, bool remove)
    {
        var previous = row.Str("label");
        string label = "";
        if (remove)
        {
            var panel = DeviceIdentity(row);
            panel.Children.Add(Text(T("移除后再同房需要重新核验。如果正在同房，本次通话可能会结束。不会封禁对方账号。",
                "You will need to verify again. If you're in the same room your current call may end. This does not ban the account.")));
            if (!await Ask(T("移除对此设备的信任？", "Remove trust in this device?"), panel, T("移除信任", "Remove trust"), danger: true)) return;
        }
        else
        {
            var input = Identify(new TextBox { Header = T("私人备注", "Private label"), Text = previous, MaxLength = 64 }, "EditPrivateLabel");
            var box = Dialogs.Box(XamlRoot, T("编辑备注", "Edit label"),
                Stack(Line(Caption(MemberName(row), Short(row.Str("fingerprint"), 18)), Portrait(row, 42)), input, LabelGuide(input, row.Str("name")),
                    Secondary(T("备注仅在自己的设备之间加密同步。", "Labels sync privately across your devices."))),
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
