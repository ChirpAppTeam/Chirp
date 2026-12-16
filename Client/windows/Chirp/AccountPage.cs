using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private ScrollViewer? accountPage;
    private ContentControl? summaryHost, devicesHost;
    private JsonNode? personalDevices;
    private string profileStamp = "";
    private int deviceRequest;
    private bool deviceLoadFailed;

    private ScrollViewer ProfileView()
    {
        if (accountPage != null)
        {
            RefreshProfile();
            _ = Run(LoadDevices, false);
            return accountPage;
        }
        summaryHost = new ContentControl { IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        devicesHost = new ContentControl { IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch };
        accountPage = Article(Line(Heading(T("我的账号", "My account"), 30),
                trailing: Identify(QuietButton(T("退出登录", "Sign out"), ConfirmLogout, "\uE8A7"), "SignOut")),
            summaryHost,
            Line(Caption(T("个人设备", "My devices"), T("展开核对完整指纹，或撤销其他设备的登录权限。", "Expand to check full fingerprints or revoke another device."), 19),
                trailing: Identify(Tool("\uE72C", T("刷新设备列表", "Refresh devices"), LoadDevices), "RefreshDevices")),
            devicesHost,
            Card(AboutChirpSection()));
        RefreshProfile();
        _ = Run(LoadDevices, false);
        return accountPage;
    }
    private Grid ProfileCover(FrameworkElement avatar, TextBlock name, TextBlock hint, bool admin, bool preview)
    {
        var face = new Border { Child = avatar, Style = Design("ChirpPortraitFrame") };
        name.Style = hint.Style = Design("ChirpOnCover");
        name.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
        name.MaxLines = 2;
        name.TextTrimming = hint.TextTrimming = TextTrimming.CharacterEllipsis;
        hint.MaxLines = 2;
        if (!preview) ToolTipService.SetToolTip(hint, hint.Text);
        var identity = Stack(name, hint);
        if (admin) identity.Children.Insert(0, CoverLabel(T("管理员", "Admin")));
        identity.Spacing = 6;
        identity.VerticalAlignment = VerticalAlignment.Center;
        var headline = Line(identity, face);
        headline.ColumnSpacing = 19;
        var cover = Cover(Coast.Tide, headline, preview ? 134 : 168, profile: true);
        if (!preview) cover.CornerRadius = new CornerRadius(16, 16, 0, 0);
        var root = new Grid { Children = { cover } };
        root.SizeChanged += (_, args) =>
        {
            var width = args.NewSize.Width;
            headline.Margin = new Thickness(0, 0, width * (width < 480 ? .12 : .38), 0);
            cover.MinHeight = Math.Max(preview ? 134 : 168, width / 4.3);
        };
        return root;
    }

    private void RefreshProfile()
    {
        if (accountPage == null || summaryHost == null || !Online || me == null) return;
        var profile = lobby?["profile"] ?? me;
        var attempt = state?["pairAttempt"];
        var stamp = profile.ToJsonString() + me.List("reviews").ToJsonString() + attempt.Str("device");
        if (stamp == profileStamp) return;
        profileStamp = stamp;
        var actions = Row(
            Identify(NeedsTime(ActionButton(T("授权新设备", "Authorize new device"), () => ReceiveCode(true), true, "\uE8CC")), "AuthorizeDevice"),
            Identify(ActionButton(T("编辑头像与昵称", "Edit photo and name"), EditProfile, glyph: "\uE70F"), "EditProfile"),
            Identify(ActionButton(T("我的核验码", "My verification code"), MyCode, glyph: "\uED14"), "AccountVerificationCode"));
        actions.Margin = new Thickness(18, 16, 18, 16);
        var identity = DeviceFields(me);
        if (state?["site"] is { } site) identity.Children.Add(SiteIdentity(site));
        var title = T("本机身份与服务器信息", "Identity and server details");
        var header = Line(Caption(title, Short(CurrentUser, 16), 16), Tile("\uE72E", Tone.Iris));
        var credentials = Identify(RecordDetails(title, header, identity, false), "AccountDetails");
        var name = Heading(MemberName(profile), 28);
        ToolTipService.SetToolTip(name, name.Text);
        var info = Stack(ProfileCover(Portrait(profile, 78), name, Text((state?["site"]).Str("origin"), 14),
            me.Bool("admin"), false), actions);
        info.Spacing = 0;
        var summary = Stack(new Border { Style = Design("ChirpPanel"), Child = info }, credentials);
        // A different successful sign-in never confirms the last pairing attempt.
        summaryHost.Content = attempt == null ? summary : Stack(summary, Identify(new InfoBar
        {
            IsOpen = true, IsClosable = false, Severity = InfoBarSeverity.Warning,
            Title = T("上次配对仍待核对", "Previous pairing still needs review"),
            Message = T("请与下方本机编号核对。如果不同，请退出登录，在账号选择页检查这次配对。",
                "Compare this ID with This PC below. If they differ, sign out and review the pairing on the account selection screen."),
            Content = CodeField(T("最近配对的设备编号", "Last paired device ID"), attempt.Str("device"))
        }, "ReviewLastPairing"));
        RenderDevices();
    }
    private void ApplyProfile(JsonNode? profile)
    {
        if (profile is null || me == null || lobby == null || profile.Str("account") != CurrentUser ||
            profile.Num("revision") < (lobby["profile"]).Num("revision")) return;
        lobby["profile"] = profile.DeepClone();
        me["name"] = profile.Str("name");
        UpdateWorkspaceIdentity();
        RefreshProfile();
    }
    private async Task LoadDevices()
    {
        if (!Online) return;
        int request = ++deviceRequest;
        JsonNode? result;
        try { result = await Rpc("devices"); }
        catch (IOException) when (Online && request == deviceRequest)
        {
            deviceLoadFailed = true;
            RenderDevices();
            throw;
        }
        if (!Online || request != deviceRequest) return;
        deviceLoadFailed = false;
        personalDevices = result;
        me = result?["me"] ?? me;
        RefreshProfile();
        RenderDevices();
    }
    private string DeviceStatus(JsonNode row) =>
        row.Bool("banned") ? T("账号已封禁", "Account banned") :
        row.Bool("revoked") ? T("设备已撤权", "Device revoked") :
        row.Bool("self") ? T("本机", "This PC") : T("已登记", "Registered");

    private static Expander RecordDetails(string name, Grid header, FrameworkElement content, bool expanded)
    {
        header.Margin = new Thickness(0, 12, 0, 12);
        var item = Disclosure(header, content, name);
        item.IsExpanded = expanded;
        return item;
    }

    private Button DismissDeviceReview(string fingerprint) =>
        ActionButton(T("仅移除本机提醒", "Dismiss reminder"), async () =>
        {
            if (!await Ask(T("已核对签发结果？", "Finished checking?"),
                Stack(Mono(fingerprint), Secondary(T("请先在新设备上核对。移除提醒会保留这台设备的登录权限。",
                    "Check the new device first. Dismissing the reminder leaves its sign-in permissions unchanged."))),
                T("移除提醒", "Dismiss"), true)) return;
            me = await Rpc("review", new { fingerprint });
            RefreshProfile();
        });

    private void RenderDevices()
    {
        if (devicesHost == null || !Online) return;
        UpdateAccountBadges();
        var list = Stack();
        var reviews = me.Rows("reviews").Select(item => item.ToString()).Where(fp => fp != "").ToHashSet(StringComparer.Ordinal);
        JsonNode[] devices = deviceLoadFailed ? [] : personalDevices.Rows("items").ToArray();
        if (reviews.Count > 0)
        {
            list.Children.Add(new InfoBar
            {
                IsOpen = true, IsClosable = false, Severity = InfoBarSeverity.Warning,
                Title = T($"{reviews.Count} 台新设备待核对", $"{reviews.Count} devices to review"),
                Message = T("先核对新机编号并尝试登录。请勿仅因配对超时撤销设备。确认无法继续后，再核对完整指纹并撤销。",
                    "Check the device ID and try signing in first. If pairing timed out, verify the full fingerprint and confirm the device can't continue before revoking it.")
            });
            var known = devices.Select(row => row.Str("fingerprint")).ToHashSet(StringComparer.Ordinal);
            foreach (var fingerprint in reviews.Except(known))
                list.Children.Add(Card(Secondary(T("登记结果待核对，请刷新列表查找此指纹。", "Refresh the list to check whether this fingerprint was registered.")),
                    CodeField(T("设备指纹", "Device fingerprint"), fingerprint), DismissDeviceReview(fingerprint)));
        }
        if (deviceLoadFailed)
            list.Children.Add(Card(Secondary(T("刷新失败，请再次获取设备列表后再操作。", "Could not refresh devices. Reload the list before making changes.")),
                ActionButton(T("重新获取", "Retry"), LoadDevices, glyph: "\uE72C")));
        else if (personalDevices == null) list.Children.Add(Secondary(T("正在获取设备列表…", "Getting devices…")));
        else foreach (var row in devices.OrderBy(r => IdentityDirectory.ReviewPriority(r, reviews)))
        {
            var fingerprint = row.Str("fingerprint");
            var review = reviews.Contains(fingerprint);
            var details = Stack(CodeField(T("设备编号", "Device ID"), row.Str("id")), CodeField(T("设备指纹", "Device fingerprint"), fingerprint));
            if (review) details.Children.Add(DismissDeviceReview(fingerprint));
            if (!row.Bool("self") && !row.Bool("revoked") && !row.Bool("banned"))
                details.Children.Add(DestructiveButton(T("永久撤销设备", "Revoke device"), () => Revoke(row), "\uE711"));
            var id = Short(row.Str("id"));
            var summary = T($"编号 {id}  ·  指纹 {Short(fingerprint)}", $"ID {id}  ·  Fingerprint {Short(fingerprint)}");
            var tone = row.Bool("revoked") || row.Bool("banned") ? Tone.Rose : review ? Tone.Amber : row.Bool("self") ? Tone.Mint : Tone.Blue;
            var status = DeviceStatus(row);
            var reminder = T("待核对", "Review");
            list.Children.Add(RecordDetails($"{status}  {summary}" + (review ? "  " + reminder : ""),
                Line(Caption(status, summary), Tile(row.Bool("self") ? "\uE7F8" : "\uE8CC", tone), review ? Pill(reminder, Tone.Amber) : null), details, review));
        }
        devicesHost.Content = list;
    }
    private async Task Revoke(JsonNode row)
    {
        int owner = sessionNumber;
        int request = deviceRequest;
        if (!await Ask(T("永久撤销这台设备？", "Permanently revoke this device?"),
            Stack(Secondary((state?["site"]).Str("origin")), DeviceIdentity(row),
                Text(T("这台设备将失去登录权限，无法撤销此操作。请另外检查它授权过的其他设备。", "This device will lose access permanently. Check its child devices separately."))),
            T("永久撤销", "Revoke permanently"), danger: true)) return;
        await LocalPresence();
        RequireSession(owner);
        if (deviceLoadFailed || request != deviceRequest || row.Str("account") != CurrentUser || row.Bool("self"))
            throw new IOException("IDENTITY_CHANGED");
        await Rpc("revoke", new { device = row.Str("id"), fingerprint = row.Str("fingerprint") });
        Notice(T("设备已撤销", "Device revoked"), InfoBarSeverity.Success);
        await LoadDevices();
    }
}
