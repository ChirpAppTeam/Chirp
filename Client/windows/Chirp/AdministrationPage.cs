using System.Text;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private JsonNode? administration;
    private Grid? adminPage;
    private TextBox? adminQuery;
    private ListView? adminList;
    private ComboBox? adminCategory;
    private readonly Dictionary<string, (JsonNode Room, ContentControl Host)> adminRosters = new();
    private readonly HashSet<string> expandedAdminRows = new();
    private long shownMaintenanceRevision = -1;
    private int adminRefresh;
    private bool adminWriting, adminLoading, adminLoadFailed;

    private Grid AdministrationView()
    {
        if (adminPage != null)
        {
            if (!adminWriting && !adminLoading) _ = Run(ReloadAdministration);
            return adminPage;
        }
        var selector = adminCategory = Choice(T("管理类别", "Category"),
            [T("注册与审批", "Applications"), T("房间管理", "Rooms"), T("成员与设备", systemUI.TextScaleFactor > 1.5 ? "Devices" : "People & devices"), T("维护窗口", "Maintenance")], 0);
        Identify(selector, "AdminCategory");
        selector.Header = null;
        Label(selector, T("管理类别", "Category"));
        var query = adminQuery = Identify(SearchBox(T("昵称、编号或指纹", "Name, ID or fingerprint"), T("搜索管理列表", "Filter records")), "AdminSearch");
        var title = Heading(T("空间管理", "Administration"), 30);
        var site = (state?["site"]).Str("origin");
        var origin = Secondary(site);
        origin.MaxLines = 1;
        origin.TextTrimming = TextTrimming.CharacterEllipsis;
        ToolTipService.SetToolTip(origin, site);
        origin.SizeChanged += (_, args) => origin.Text = args.NewSize.Width < 195 * systemUI.TextScaleFactor &&
            site.StartsWith("https://", StringComparison.OrdinalIgnoreCase) ? site[8..] : site;
        var identity = Stack(title, origin);
        identity.Spacing = 4;
        var header = Line(identity, Tile("\uEA18", Tone.Iris),
            trailing: Identify(Tool("\uE72C", T("刷新管理数据", "Refresh administration"), ReloadAdministration), "RefreshAdministration"));
        var list = adminList = Identify(ListBoxView(T("服务器管理", "Server administration")), "AdminRecords");
        long expires = me.Num("expiry");
        if (DesktopText.CertificateDue(me.Bool("admin"), expires, UnixNow))
            list.Header = new InfoBar
            {
                IsOpen = true, IsClosable = false, Severity = InfoBarSeverity.Warning, Margin = new Thickness(4, 0, 4, 10),
                Message = T($"服务器在线证书将于 {CertificateTime(expires)} 到期。请提前安排停机轮换。",
                    $"The online certificate expires at {CertificateTime(expires)}. Schedule downtime for rotation in advance.")
            };
        void UpdateHint() => query.PlaceholderText = query.ActualWidth < 265 * systemUI.TextScaleFactor
            ? T("搜索", "Search") : selector.SelectedIndex == 1 ? T("房间名称、说明或编号", "Room name, description or ID") :
                T("昵称、编号或指纹", "Name, ID or fingerprint");
        query.SizeChanged += (_, _) => UpdateHint();
        selector.SelectionChanged += (_, _) =>
        {
            UpdateHint();
            if (query.Text.Length != 0) query.Text = "";
            else RenderAdmin();
            if (adminList is { IsLoaded: true }) Reveal(adminList, 5, 165);
        };
        query.TextChanged += (_, _) => RenderAdmin();
        RenderAdmin();
        adminPage = DirectoryPage(header, selector, list, english ? 820 : 690, query);
        adminPage.SizeChanged += (_, args) =>
        {
            if (english) title.Text = args.NewSize.Width < 345 * systemUI.TextScaleFactor ? "Admin" : "Administration";
        };
        _ = Run(ReloadAdministration);
        return adminPage;
    }
    private async Task ReloadAdministration()
    {
        if (!me.Bool("admin") || !Online) return;
        var request = ++adminRefresh;
        adminLoading = true;
        try
        {
            var next = await Rpc("admin");
            if (request != adminRefresh || !Online) return;
            adminLoadFailed = false;
            administration = next;
            RenderAdmin();
        }
        catch (IOException) when (Online && request == adminRefresh)
        {
            // Outdated applications and identifiers cannot be acted on
            // after an unsuccessful refresh or an ambiguous write.
            adminLoadFailed = true;
            administration = null;
            RenderAdmin();
            throw;
        }
        finally
        {
            if (request == adminRefresh) adminLoading = false;
        }
    }
    private void RenderAdmin()
    {
        if (!Online || !me.Bool("admin") || adminCategory == null || adminQuery == null || adminList == null) return;
        var list = adminList;
        var data = administration;
        adminRosters.Clear();
        list.Items.Clear();
        var kind = adminCategory.SelectedIndex;
        adminQuery.Visibility = Visible(kind != 3);
        if (data == null)
        {
            if (adminLoadFailed)
                list.Items.Add(Card(Secondary(T("管理数据有待核实。请重新获取后再操作。", "Reload the latest records before making changes.")),
                    ActionButton(T("重新获取", "Retry"), ReloadAdministration, glyph: "\uE72C")));
            else list.Items.Add(Secondary(T("等待最新管理数据…", "Waiting for administration data…")));
            return;
        }
        var term = adminQuery.Text.Trim();
        bool Matches(JsonNode item) => IdentityDirectory.Matches(item, term);
        JsonNode[] rows;
        switch (kind)
        {
            case 0:
                var open = data.Bool("registration");
                var registration = new AdminChange("registration", Open: !open);
                var change = Identify(ActionButton(AdminTitle(registration), () => ChangeAdmin(registration,
                    Text(T("已提交的申请仍可审批，恢复和设备配对不受影响。", "Existing applications, recovery and pairing are unaffected.")))),
                    "ChangeRegistration");
                var stateLabel = Line(Caption(T("新账号注册", "New registration"), open ? T("已开放", "Open") : T("已关闭", "Closed")),
                    Tile("\uE8FA", open ? Tone.Mint : Tone.Amber));
                list.Items.Add(Card(WithActions(stateLabel, change, english ? 430 : 320)));
                rows = data.Rows("requests").Where(r => r.Str("state") == "pending" && Matches(r)).ToArray();
                list.Items.Add(Caption(T($"待审批  {rows.Length}", $"Pending  {rows.Length}"),
                    rows.Length == 0 ? "" : T("批准前，请通过独立渠道和申请人核对申请编号和完整指纹。",
                        "Check the request ID and full fingerprint with the applicant through a separate channel before approval."), 18));
                PageItems(list, rows, ApplicationCard);
                break;
            case 1:
                rows = data.Rows("rooms").Where(r => Matches(r) || r.Str("room").Contains(term, StringComparison.OrdinalIgnoreCase) ||
                    r.Str("description").Contains(term, StringComparison.CurrentCultureIgnoreCase)).ToArray();
                list.Items.Add(Line(Heading(T($"{rows.Length} 个房间", $"{rows.Length} rooms"), 18),
                    trailing: Identify(ActionButton(T("创建房间", "Create room"), () => NameRoom(null), true, "\uE710"), "CreateRoom")));
                PageItems(list, rows, AdminRoom);
                break;
            case 2:
                rows = data.Rows("members").Where(Matches).ToArray();
                list.Items.Add(Line(Text(T($"{rows.Length} 台设备。封禁不可撤销。", $"{rows.Length} devices. Bans are permanent."), 14, "ChirpDanger"),
                    Glyph("\uE7BA", 15)));
                PageItems(list, rows, AdminDevice);
                break;
            default:
                var maintenance = AdminMaintenance();
                shownMaintenanceRevision = maintenance.Num("revision");
                list.Items.Add(MaintenancePanel(maintenance));
                var expiry = data.Num("expiry");
                var due = DesktopText.CertificateDue(true, expiry, UnixNow);
                list.Items.Add(Card(Line(Caption(T("服务器在线证书", "Online certificate"),
                    T($"有效至 {CertificateTime(expiry)}", $"Valid until {CertificateTime(expiry)}"), 17),
                    Tile("\uE72E", due ? Tone.Amber : Tone.Mint)),
                    Secondary(due ? T("请尽快与服务器维护者安排续期。", "Arrange renewal with the server operator soon.") :
                        T("证书由服务器维护者续期。", "The server operator manages renewal."))));
                return;
        }
        if (rows.Length == 0)
        {
            var empty = term != "" ? EmptyState(Gull.Search, T("没有匹配项", "No matches"),
                    T("试试其他名称或编号。", "Try a different name or ID.")) :
                kind == 0 ? EmptyState(Gull.Mail, T("没有待审批的申请", "No pending applications"),
                    T("新注册和恢复账号的申请会显示在这里。", "Registration and recovery requests will appear here.")) :
                kind == 1 ? EmptyState(Gull.Friends, T("还没有房间", "No rooms yet"),
                    T("创建第一个房间，邀请大家来聊天。", "Create a room to start talking.")) :
                    EmptyState(Gull.Search, T("没有已登记的设备", "No registered devices"), "");
            list.Items.Add(Card(empty));
        }
    }
    private JsonNode? AdminMaintenance()
    {
        var live = lobby?["maintenance"];
        var previous = administration?["maintenance"];
        return live.Num("revision") > previous.Num("revision") ? live : previous;
    }
    private void AdminLobbyUpdated()
    {
        if (adminPage == null || administration == null || !Online || !me.Bool("admin")) return;
        // Room membership is live. Update only that section of an expanded
        // card so that editing and search survive unrelated lobby events.
        if (adminCategory?.SelectedIndex == 1)
            foreach (var (room, host) in adminRosters.Values) UpdateAdminMembers(room, host);
        if (adminCategory?.SelectedIndex == 3 && shownMaintenanceRevision != AdminMaintenance().Num("revision"))
            RenderAdmin();
    }
    private Expander AdminDetails(string key, string name, Grid header, FrameworkElement content)
    {
        var item = RecordDetails(name, header, content, expandedAdminRows.Contains(key));
        item.Expanding += (_, _) => expandedAdminRows.Add(key);
        item.Collapsed += (_, _) => expandedAdminRows.Remove(key);
        return item;
    }
    private FrameworkElement ApplicationCard(JsonNode row)
    {
        var kind = row.Str("kind") == "recover" ? T("账号恢复", "Recovery") : T("新注册", "Registration");
        var id = row.Str("request");
        var fingerprint = row.Str("fingerprint");
        Task Decide(string action)
        {
            var details = DeviceFields(row);
            details.Children.Insert(0, Line(Heading(MemberName(row), 17), Portrait(row, 44), Pill(kind)));
            details.Children.Insert(1, Text(action == "reject"
                ? T("拒绝后，申请人需要重新提交申请。", "After rejection, the applicant must submit a new request.")
                : T("请先通过独立渠道向申请人核对申请编号和完整指纹。", "Check the request ID and full fingerprint with the applicant through a separate channel.")));
            if (action == "approve" && row.Str("kind") == "recover")
                details.Children.Insert(2, Text(T("批准恢复会增加新设备，原设备仍可用。", "Recovery adds a device and leaves existing ones registered.")));
            return ChangeAdmin(new AdminChange(action, Request: id, Fingerprint: fingerprint), details);
        }
        var detail = kind + "  ·  " + Short(id);
        return AdminDetails("request-" + id, $"{MemberName(row)}  {detail}", Line(WithActions(Caption(MemberName(row), detail),
                Pill(T("待审批", "Pending"), Tone.Amber), 204), Portrait(row, 44)),
            Stack(CodeField(T("申请编号", "Request ID"), id), CodeField(T("设备指纹", "Device fingerprint"), fingerprint),
                Row(ActionButton(T("批准申请", "Approve"), () => Decide("approve"), true, "\uE73E"),
                    DestructiveButton(T("拒绝申请", "Reject"), () => Decide("reject"), "\uE711"))));
    }
    private FrameworkElement AdminDevice(JsonNode row)
    {
        var account = row.Str("account");
        var isMine = account == CurrentUser;
        var buttons = Row(ActionButton(T("重置昵称", "Reset name"), () =>
            ChangeAdmin(new AdminChange("reset-name", Account: account), Stack(DeviceIdentity(row),
                Text(T("服务器会为该账号随机分配一个由 8 位字母或数字组成的昵称。成员之后可以自行更改。", "The server will assign a random eight-character alphanumeric name. The member can change it later."))))));
        if (!row.Bool("revoked") && !row.Bool("banned"))
            buttons.Children.Add(DestructiveButton(T("封禁设备", "Ban device"), () =>
                ChangeAdmin(new AdminChange("ban-device", Account: account, Device: row.Str("id")), Stack(DeviceIdentity(row),
                    Text(row.Bool("self") ? T("正在使用这台设备。封禁后将退出登录并永久失去此设备的权限。", "This is your current device. Banning it permanently removes its access and signs you out.") :
                        T("这台设备将永久失去登录权限，其他设备不受影响。", "This device permanently loses login access. Other devices keep theirs."))))));
        if (!row.Bool("banned"))
            buttons.Children.Add(DestructiveButton(T("封禁账号", "Ban account"), () =>
                ChangeAdmin(new AdminChange("ban-account", Account: account), Stack(Heading(MemberName(row), 17),
                    CodeField(T("账号编号", "Account ID"), account),
                    Text(isMine ? T("这是你的账号。所有设备将永久失去登录权限，不能恢复此账号。", "This is your account. All devices permanently lose access. Recovery will be unavailable.") :
                        T("所有设备将永久失去登录权限，此账号不能再恢复。", "All devices permanently lose access. Account recovery will be unavailable."))))));
        var label = DeviceStatus(row) + (isMine && !row.Bool("self") ? T(" · 我的账号", " · My account") : "");
        var detail = T("指纹 ", "Fingerprint ") + Short(row.Str("fingerprint"));
        var tone = row.Bool("revoked") || row.Bool("banned") ? Tone.Rose : isMine ? Tone.Iris : Tone.Mint;
        return AdminDetails("device-" + row.Str("id"), $"{MemberName(row)}  {detail}  {label}",
            Line(WithActions(Caption(MemberName(row), detail), Pill(label, tone), english ? 260 : 202), Portrait(row, 44)),
            Stack(DeviceFields(row), buttons));
    }
    private StackPanel RoomTarget(JsonNode room) => Stack(Heading(room.Str("name"), 17),
        CodeField(T("房间编号", "Room ID"), room.Str("room")));
    private FrameworkElement AdminRoom(JsonNode room)
    {
        var id = room.Str("room");
        var panel = Stack(CodeField(T("房间编号", "Room ID"), id));
        if (room.Str("description") != "") panel.Children.Add(Text(room.Str("description")));
        var edit = Row(ActionButton(T("改名", "Rename"), () => NameRoom(room), glyph: "\uE70F"), ActionButton(T("编辑说明", "Description"), async () =>
        {
            var input = Identify(new TextBox
            {
                Text = room.Str("description"), Header = T("房间说明，最多 280 个字符", "Room description, up to 280 characters"),
                AcceptsReturn = true, TextWrapping = TextWrapping.Wrap, MaxLength = 560, MinHeight = 110
            }, "RoomDescription");
            var count = Secondary("");
            var box = Dialogs.Box(XamlRoot, room.Str("name"),
                Stack(input, count, Secondary(T("留空将恢复默认房间说明。", "Leave blank to restore the default description."))),
                T("取消", "Cancel"), T("继续", "Continue"), false);
            void Validate()
            {
                var text = DesktopText.WireText(input.Text).Trim();
                var length = text.EnumerateRunes().Count();
                var valid = length <= 280 && !text.EnumerateRunes().Any(r => r.Value != '\n' && Rune.IsControl(r));
                count.Text = valid ? $"{length} / 280" : Error("INVALID_ROOM_DESCRIPTION");
                box.IsPrimaryButtonEnabled = valid && text != room.Str("description");
            }
            input.TextChanged += (_, _) => Validate();
            Validate();
            if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
            var next = DesktopText.WireText(input.Text).Trim();
            if (next == room.Str("description")) return;
            if (next.EnumerateRunes().Count() > 280 || next.EnumerateRunes().Any(r => r.Value != '\n' && Rune.IsControl(r)))
                throw new IOException("INVALID_ROOM_DESCRIPTION");
            await ChangeAdmin(new AdminChange("room/description", Room: id, Description: next),
                Stack(RoomTarget(room), Field(T("新说明", "New description"), next == "" ? T("恢复默认房间说明", "Restore the default room description") : next)));
        }, glyph: "\uE8A5"), ActionButton(T("设置密码", "Set password"), () => SetRoomPassword(room), glyph: "\uE72E"));
        if (room.Bool("password"))
            edit.Children.Add(ActionButton(T("清除密码", "Clear password"), () => ChangeAdmin(new AdminChange("room/clear-password", Room: id),
                Stack(RoomTarget(room), Text(T("当前候场会被取消，新申请将不再需要密码。", "Pending entries are cancelled. New applicants won't need a password."))))));
        if (!room.Bool("default"))
            edit.Children.Add(DestructiveButton(T("删除房间", "Delete room"), () => ChangeAdmin(new AdminChange("room/delete", Room: id),
                Stack(RoomTarget(room), Text(T("房间将永久删除，所有成员离房，全部候场取消。", "Permanently remove this room and end all calls and pending entries in it."))))));
        panel.Children.Add(edit);
        panel.Children.Add(Rule());
        panel.Children.Add(Heading(T("房间成员", "Admitted members"), 16));
        var members = new ContentControl { IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        panel.Children.Add(members);
        adminRosters[id] = (room, members);
        UpdateAdminMembers(room, members);
        var detail = room.Bool("default") ? T("默认房间", "Default room") : T($"房间编号 {Short(id, 18)}", $"Room ID {Short(id, 18)}");
        var access = room.Bool("password") ? T("有密码", "Protected") : T("无密码", "Open");
        return AdminDetails("room-" + id, $"{room.Str("name")}  {detail}  {access}",
            Line(WithActions(Caption(room.Str("name"), detail), Pill(access, room.Bool("password") ? Tone.Iris : Tone.Mint), 205),
                Thumbnail(SceneFor(id))), panel);
    }
    private void UpdateAdminMembers(JsonNode room, ContentControl host)
    {
        var id = room.Str("room");
        var live = lobby.Rows("rooms").FirstOrDefault(r => r.Str("room") == id);
        var stamp = live == null ? "-" : live.List("members").ToJsonString();
        if (host.Tag as string == stamp) return;
        host.Tag = stamp;
        var panel = Stack();
        foreach (var person in live.Rows("members"))
        {
            var entry = person.Str("entry");
            panel.Children.Add(Line(Caption(MemberName(person), Short(entry), 14), Portrait(person, 32),
                DestructiveButton(T("移出", "Remove"), () => ChangeAdmin(new AdminChange("room/kick", Room: id, Entry: entry),
                    Stack(RoomTarget(room), Heading(MemberName(person), 16), CodeField(T("本次入房编号", "Admission ID"), entry),
                        Text(T("只会结束这次通话。对方仍可重新申请。", "Ends this admission only. The member can apply again.")))))));
        }
        if (live == null) panel.Children.Add(Secondary(T("房间已变更，请刷新。", "The room has changed. Refresh the list.")));
        else if (live.List("members").Count == 0) panel.Children.Add(Secondary(T("暂无成员", "No members")));
        host.Content = panel;
    }
    private async Task NameRoom(JsonNode? room)
    {
        var create = room == null;
        var input = Identify(new TextBox { Header = T("房间名称", "Room name"), Text = room.Str("name"), MaxLength = 160 }, "AdminRoomName");
        var hint = Secondary(T("使用 1～80 个字符。", "Use 1–80 characters."));
        var box = Dialogs.Box(XamlRoot, create ? T("创建房间", "Create room") : T("重命名", "Rename"),
            Stack(input, hint), T("取消", "Cancel"), T("继续", "Continue"));
        box.IsPrimaryButtonEnabled = false;
        input.TextChanged += (_, _) =>
        {
            var name = input.Text.Trim();
            var valid = DesktopText.ValidRoomName(name);
            hint.Text = valid ? $"{name.EnumerateRunes().Count()} / 80" : Error("INVALID_NAME");
            box.IsPrimaryButtonEnabled = valid && name != room.Str("name");
        };
        if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
        var value = input.Text.Trim();
        if (value == room.Str("name")) return;
        if (!DesktopText.ValidRoomName(value)) throw new IOException("INVALID_NAME");
        var details = create ? Stack(Text(T("新房间没有密码，创建后立即可见。", "The new room is immediately visible and has no password."))) : RoomTarget(room!);
        details.Children.Add(Field(T("新名称", "New name"), value));
        await ChangeAdmin(new AdminChange(create ? "room/create" : "room/rename", Room: room.Str("room"), Name: value), details);
    }
    private async Task SetRoomPassword(JsonNode room)
    {
        var first = Identify(new PasswordBox { Header = T("房间密码", "Room password"), MaxLength = 256 }, "AdminRoomPassword");
        var repeat = Identify(new PasswordBox { Header = T("确认密码", "Repeat password"), MaxLength = 256 }, "AdminRepeatPassword");
        try
        {
            var warning = Text("", 13, "ChirpDanger");
            var box = Dialogs.Box(XamlRoot, T("设置密码", "Set room password"), Stack(RoomTarget(room), first, repeat, warning,
                Secondary(T("使用 8～128 个字符，空格也算。下一步会将密码发送到服务器进行确认，请勿复用恢复密码。", "Use 8–128 characters, including spaces. The next step sends the password to the server for confirmation. Never reuse your recovery password."))),
                T("取消", "Cancel"), T("继续", "Continue"), false);
            bool ValidPassword() => first.Password == repeat.Password && first.Password.EnumerateRunes().Count() is >= 8 and <= 128 &&
                !first.Password.EnumerateRunes().Any(Rune.IsControl);
            void Validate()
            {
                box.IsPrimaryButtonEnabled = ValidPassword();
                warning.Text = Error("INVALID_ROOM_PASSWORD");
                warning.Visibility = Visible(!box.IsPrimaryButtonEnabled && repeat.Password.Length != 0);
            }
            first.PasswordChanged += (_, _) => Validate();
            repeat.PasswordChanged += (_, _) => Validate();
            Validate();
            if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
            if (!ValidPassword()) throw new IOException("INVALID_ROOM_PASSWORD");
            string password = first.Password;
            first.Password = repeat.Password = "";
            await ChangeAdmin(new AdminChange("room/password", Room: room.Str("room"), Password: password), Stack(RoomTarget(room),
                Text(T("设置后将取消当前候场。新申请需要输入密码。", "This cancels pending entries and requires a password for new requests."))));
        }
        finally { first.Password = repeat.Password = ""; }
    }
    private FrameworkElement MaintenancePanel(JsonNode? window)
    {
        var active = window.Bool("active");
        var revision = window.Num("revision");
        var duration = new NumberBox
        {
            Header = T("预计时长（分钟）", "Expected minutes"), Minimum = 1, Maximum = 1440, Value = 30,
            MaxWidth = 228, HorizontalAlignment = HorizontalAlignment.Left,
            SmallChange = 5, LargeChange = 30, SpinButtonPlacementMode = NumberBoxSpinButtonPlacementMode.Compact
        };
        Identify(duration, "MaintenanceDuration");
        string note = active ? T("结束后将允许新入房与新附件预留。", "Ending maintenance allows room entry and new file reservations.") :
            T("维护会取消候场，暂停新入房和新附件预留。到时仍需手动结束。", "Maintenance cancels waiting entries and pauses new entries and uploads. End it manually, even after the target time.");
        var status = active ? T("维护中", "Maintenance active") : T("未开启维护", "Maintenance is off");
        var header = Line(Caption(status, note, 19), Tile("\uE90F", active ? Tone.Amber : Tone.Blue));
        FrameworkElement time = active ? Text($"{LocalTime(window.Num("start"))}  →  {LocalTime(window.Num("end"))}") : duration;
        var action = Identify(ActionButton(active ? T("结束维护", "End maintenance") : T("开始维护", "Start maintenance"), () =>
        {
            var minutes = active ? 0 : duration.Value;
            if (!double.IsFinite(minutes) || Math.Truncate(minutes) != minutes || !active && minutes is < 1 or > 1440)
                throw new IOException("INVALID_MAINTENANCE");
            var details = Stack(Text(note));
            if (!active) details.Children.Insert(0, Heading(T($"{minutes} 分钟", $"{minutes} minutes"), 18));
            return ChangeAdmin(new AdminChange("maintenance", Revision: revision, Minutes: (int)minutes), details);
        }, true, "\uE823"), "ToggleMaintenance");
        action.VerticalAlignment = VerticalAlignment.Bottom;
        return Card(header, Rule(), WithActions(time, action, 410));
    }
    private string AdminTitle(AdminChange form) => form.Action switch
    {
        "approve" => T("批准申请", "Approve application"), "reject" => T("拒绝申请", "Reject application"),
        "registration" => form.Open ? T("开放新注册", "Open registration") : T("关闭新注册", "Close registration"),
        "reset-name" => T("重置昵称", "Reset name"), "ban-device" => T("永久封禁设备", "Ban device permanently"),
        "ban-account" => T("永久封禁账号", "Ban account permanently"), "room/kick" => T("移出房间", "Remove from room"),
        "room/create" => T("创建房间", "Create room"), "room/rename" => T("保存名称", "Save room name"),
        "room/description" => T("保存说明", "Save description"), "room/password" => T("设置密码", "Set password"),
        "room/clear-password" => T("清除密码", "Clear password"), "room/delete" => T("删除房间", "Delete room"),
        "maintenance" => form.Minutes == 0 ? T("结束维护", "End maintenance") : T("开始维护", "Start maintenance"),
        _ => throw new IOException("INVALID")
    };

    private async Task ChangeAdmin(AdminChange form, FrameworkElement details)
    {
        if (adminWriting || !Online || !me.Bool("admin")) return;
        if (adminLoading || administration == null) throw new IOException("ADMIN_REFRESH_REQUIRED");
        adminWriting = true;
        int owner = sessionNumber;
        string id = "";
        var clock = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(250) };
        try
        {
            string action = AdminTitle(form);
            var prepared = await Rpc("challenge", new { form });
            id = prepared.Str("id");
            if (id == "" || prepared.Str("action") != form.Action) throw new IOException("CONFIRMATION_EXPIRED");
            long expiry = prepared.Num("deadline");
            var remaining = Secondary("");
            var panel = Stack(Secondary((state?["site"]).Str("origin")), details);
            var danger = form.Action is "ban-device" or "ban-account" or "room/delete" or "room/kick" or "reject" or "room/clear-password";
            var box = Dialogs.Box(XamlRoot, action, panel, T("取消", "Cancel"), action, false, danger: danger);
            TimedTitle(box, action, remaining);
            void Update()
            {
                var left = Math.Max(0, (expiry - AudioService.Now + 999) / 1000);
                var time = PanelTime(left * 1000);
                remaining.Text = left > 0 ? T($"确认剩余 {time}", $"Confirm within {time}") : Error("CONFIRMATION_EXPIRED");
                remaining.Style = Design(left <= 10 ? "ChirpDanger" : "ChirpSecondary");
                box.IsPrimaryButtonEnabled = left > 0;
            }
            Update();
            clock.Tick += (_, _) => Update();
            clock.Start();
            if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
            clock.Stop();
            RequireSession(owner);
            if (form.Action is "ban-device" or "ban-account" or "approve" or "room/delete") await LocalPresence();
            RequireSession(owner);
            if (expiry <= AudioService.Now) throw new IOException("CONFIRMATION_EXPIRED");
            if (form.Action == "maintenance" && form.Revision != AdminMaintenance().Num("revision") ||
                form.Action == "room/kick" && !lobby.Rows("rooms").Any(r => r.Str("room") == form.Room &&
                    r.Rows("members").Any(m => m.Str("entry") == form.Entry)))
                throw new IOException("ADMIN_REFRESH_REQUIRED");
            var ticket = id;
            id = "";
            try { await Rpc("commit", new { id = ticket }); }
            catch (IOException e) when (e.Message == "ADMIN_RESULT_UNCERTAIN" || e is not ProtocolException { Transient: false })
            {
                RequireSession(owner);
                adminRefresh++;
                adminLoading = false;
                adminLoadFailed = true;
                administration = null;
                RenderAdmin();
                throw new IOException("ADMIN_RESULT_UNCERTAIN", e);
            }
            Notice(T("管理操作已完成", "Change applied"), InfoBarSeverity.Success);
            try { await ReloadAdministration(); }
            catch (IOException) { Notice(T("更改已生效，请刷新列表。", "Change applied. Refresh the list."), InfoBarSeverity.Warning); }
        }
        finally
        {
            clock.Stop();
            if (id != "" && owner == sessionNumber) protocol?.Notify("cancelChallenge", new { id });
            if (owner == sessionNumber) adminWriting = false;
        }
    }
}
