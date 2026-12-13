using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.ApplicationModel.DataTransfer;
using Windows.System;

namespace Chirp;

public sealed partial class MainPage
{
    private bool accessBusy;
    private async Task AtAccess(Func<Task> action)
    {
        if (accessBusy || Online || locking || stopped) return;
        if (!state.Bool("locked")) DisarmLaunch();
        accessBusy = true;
        Access.IsEnabled = WelcomeSettings.IsEnabled = false;
        try { await action(); }
        finally
        {
            accessBusy = false;
            Access.IsEnabled = WelcomeSettings.IsEnabled = true;
            ResumeCallback();
        }
    }
    private Button AccessButton(string label, Func<Task> action, bool primary = false, string? glyph = null) =>
        ActionButton(label, () => AtAccess(action), primary, glyph);

    private static Button WideAccessButton(Button button, double height = 46)
    {
        button.HorizontalAlignment = HorizontalAlignment.Stretch;
        button.MinHeight = height;
        return button;
    }
    private static Grid AccessPair(Button first, Button second)
    {
        var actions = new Grid { ColumnSpacing = 12 };
        actions.ColumnDefinitions.Add(new ColumnDefinition());
        actions.ColumnDefinitions.Add(new ColumnDefinition());
        first.VerticalAlignment = second.VerticalAlignment = VerticalAlignment.Stretch;
        Grid.SetColumn(second, 1);
        actions.Children.Add(WideAccessButton(first));
        actions.Children.Add(WideAccessButton(second));
        return actions;
    }

    // Activation is untrusted input. Never connect, change accounts or start
    // authorization merely because a browser or another process sent a URI.
    internal void HandleCallback(string link)
    {
        DisarmLaunch();
        if (closed || stopped || locking || lockedByOS || prompting) return;
        // Keep the action bound to the exact code the user was notified about.
        if (pendingCallback != "") return;
        pendingCallback = link;
        ResumeCallback();
    }
    private void ResumeCallback()
    {
        if (!loaded || closed || stopped || locking || lockedByOS || accessBusy || state == null ||
            state.Bool("locked") || state.Bool("corrupt") || state.Bool("reconnecting") || state.Bool("expired") ||
            pendingCallback == "" || LinkNotice.IsOpen) return;
        var link = pendingCallback;
        var connect = link.StartsWith("chirp://connect?", StringComparison.Ordinal);
        LinkNotice.Message = connect ?
            (Online ? T("收到连接码。切换站点前请先退出登录。", "Site code received. Sign out first to switch sites.") : T("收到站点连接码", "Site code received")) :
            (Online ? T("收到设备核验链接", "Device verification link received") : T("收到核验链接。请先登录对应的站点。", "Verification link received. Sign in to its site first."));
        LinkNotice.ActionButton = connect != Online ? ActionButton(T("查看", "Review"), async () =>
        {
            if (link != pendingCallback) return;
            pendingCallback = "";
            LinkNotice.IsOpen = false;
            LinkNotice.ActionButton = null;
            if (link == "") return;
            if (connect) await AtAccess(() => InspectSite(link));
            else await InspectPeer(link);
        }) : null;
        if (LinkNotice.ActionButton is Button button) Identify(button, "ReviewLink");
        LinkNotice.IsOpen = true;
    }
    private static StackPanel AccessState(string glyph, Tone tone, string title, string hint, params UIElement[] actions)
    {
        var icon = Tile(glyph, tone);
        icon.CornerRadius = new CornerRadius(18);
        icon.Padding = new Thickness(17);
        ((FontIcon)icon.Child).FontSize = 27;
        var result = Stack(icon, Heading(title, 29), Secondary(hint, 15));
        result.Spacing = 16;
        foreach (var action in actions) result.Children.Add(action);
        return result;
    }

    private void RenderAccess()
    {
        if (Online || closed || stopped || state == null) return;
        FrameworkElement content;
        if (state.Bool("corrupt"))
            content = AccessState("\uE7BA", Tone.Amber, T("无法读取本机身份", "Can't read local identities"),
                T("身份库不可用。请先检查 Windows 用户和本机存储。清空会删除所有站点在本机的身份。", "Check your Windows sign-in and storage first. Clearing removes local identities for all sites."),
                WideAccessButton(AccessButton(T("重新读取", "Try again"), () => EndSession("lock"), true, "\uE72C")),
                WideAccessButton(DestructiveButton(T("清空本机所有账号", "Clear all local accounts"), () => AtAccess(EraseAll), "\uE74D")));
        else if (state.Bool("locked"))
            content = AccessState("\uE72E", Tone.Blue, T("欢迎回来", "Welcome back"),
                T("用 Windows Hello 解锁本机保存的身份。", "Unlock your saved identities with Windows Hello."),
                WideAccessButton(Identify(AccessButton(T("解锁", "Unlock"), () => WithHello("unlock"), true, "\uE785"), "Unlock")));
        else if (state.Bool("reconnecting") || state.Bool("expired"))
        {
            var expired = state.Bool("expired");
            var panel = AccessState(expired ? "\uE823" : "\uE895", expired ? Tone.Amber : Tone.Mint,
                expired ? T("需要再次验证", "Verification needed") : T("正在恢复登录", "Reconnecting"),
                expired ? T("上次登录已过期。仅当账号没有其他活动登录时恢复。", "The previous login expired. Resume only if there is no other active sign-in.") :
                    T("正在确认上次连接。通话已结束，登录后可重新加入。", "Checking your previous connection. Rejoin the room after signing in."));
            if (expired) panel.Children.Add(WideAccessButton(NeedsTime(AccessButton(T("用 Windows Hello 恢复", "Resume with Windows Hello"), () => WithHello("resumeIdle"), true, "\uE72E"))));
            else panel.Children.Add(new ProgressBar { IsIndeterminate = true });
            panel.Children.Add(WideAccessButton(AccessButton(T("返回账号选择", "Back to accounts"), async () => AcceptState(await Rpc("stopReconnect")), glyph: "\uE72B")));
            content = panel;
        }
        else content = state["site"] is { } site ? ChooseIdentity(site) : ChooseSite();
        Access.Content = content;
        Reveal(Access, 10, 280);
        WelcomeScroller.ChangeView(null, 0, null, true);
    }

    // The draft belongs to this particular form. Rebuilding its localized
    // controls can carry it over, but leaving the page or locking cannot.
    private TextBox? SiteCodeEditor => (Access.Content as StackPanel)?.Tag as TextBox;

    private FrameworkElement ChooseSite()
    {
        var input = new TextBox
        {
            Header = T("站点连接码", "Site code"), PlaceholderText = "chirp://connect?…",
            MinHeight = 46, Padding = new Thickness(14, 12, 8, 12),
            MaxLength = 4096, IsSpellCheckEnabled = false, IsTextPredictionEnabled = false, FlowDirection = FlowDirection.LeftToRight
        };
        Identify(input, "SiteCode");
        Task Submit() => InspectSite(input.Text.Trim());
        var connect = WideAccessButton(AccessButton(T("检查连接码", "Inspect code"), Submit, true, "\uE72A"), 48);
        Identify(connect, "InspectSite");
        connect.IsEnabled = false;
        var paste = Identify(AccessButton(T("粘贴", "Paste"), async () =>
        {
            var owner = sessionNumber;
            string code;
            try
            {
                var clipboard = Clipboard.GetContent();
                code = clipboard.Contains(StandardDataFormats.Text) ? (await clipboard.GetTextAsync()).Trim() : "";
            }
            catch (Exception e) when (e is System.Runtime.InteropServices.COMException or UnauthorizedAccessException or InvalidOperationException)
            {
                Notice(T("无法读取剪贴板。请稍后重试，或手动输入连接码。", "Can't read the clipboard. Try again or enter the site code manually."), InfoBarSeverity.Warning);
                return;
            }
            RequireSession(owner);
            // Only an explicit click reads the clipboard. Do not echo unrelated
            // text or send it to the protocol process for inspection.
            if (code.Length > 4096 || !code.StartsWith("chirp://connect?", StringComparison.Ordinal))
            {
                Notice(T("剪贴板里没有站点连接码，请先复制完整的连接码。", "Copy the complete site code before pasting."), InfoBarSeverity.Warning);
                return;
            }
            await InspectSite(code, input);
        }, glyph: "\uE77F"), "PasteSite");
        paste.VerticalAlignment = VerticalAlignment.Bottom;
        paste.MinHeight = 46;
        input.TextChanged += (_, _) =>
        {
            DisarmLaunch();
            connect.IsEnabled = !string.IsNullOrWhiteSpace(input.Text);
        };
        input.KeyDown += async (_, args) =>
        {
            if (args.Key != VirtualKey.Enter || !connect.IsEnabled) return;
            args.Handled = true;
            await Run(() => AtAccess(Submit));
        };
        var sites = state.Rows("sites").ToArray();
        var intro = Stack(Heading(T("连接站点", "Connect to a site"), 32),
            Secondary(T("向管理员索取连接码，首次连接请核对站点地址和根指纹。", "Ask the administrator for a site code. Check the address and root fingerprint together before connecting."), 15));
        intro.Spacing = 10;
        intro.Margin = new Thickness(0, 0, 0, 8);
        var body = Stack(intro);
        body.Tag = input;
        body.Spacing = 16;
        if (state?["lastLogin"] is { } last)
        {
            var resume = NeedsTime(AccessButton(T("继续登录", "Continue"), () => ContinueSaved(last, false), true));
            Identify(resume, "ContinueSaved");
            body.Children.Add(Card(Line(Caption(MemberName(last), last.Str("origin"), 17), Portrait(last), resume),
                Secondary(T("仅当此账号没有其他登录时继续。", "Continues only if there is no other sign-in."))));
        }
        if (sites.Length > 0)
        {
            body.Children.Add(Secondary(T("最近使用", "Recent site")));
            body.Children.Add(SiteChoice(sites[0]));
        }
        body.Children.Add(Line(input, trailing: paste));
        body.Children.Add(connect);
        var scan = Identify(AccessButton(T("扫码", "Scan"), async () =>
        {
            if (await CameraCode() is { } code) await InspectSite(code);
        }, glyph: "\uE722"), "ScanSite");
        var image = Identify(AccessButton(T("从图片导入", "Open image"), async () =>
        {
            if (await ImageCode() is { } code) await InspectSite(code);
        }, glyph: "\uEB9F"), "OpenSiteImage");
        body.Children.Add(Divider(T("或使用二维码", "Or use a QR code")));
        body.Children.Add(AccessPair(scan, image));
        if (sites.Length > 1)
        {
            var more = Stack();
            foreach (var site in sites.Skip(1)) more.Children.Add(SiteChoice(site));
            body.Children.Add(new Expander { Header = T("其他站点", "Other sites"), Content = more, HorizontalAlignment = HorizontalAlignment.Stretch });
        }
        return body;
    }
    private Border SiteChoice(JsonNode site) => Card(Line(Caption(site.Str("origin"), Short(site.Str("fingerprint"), 18), 15),
        Tile("\uE774"), AccessButton(T("连接", "Connect"), () => ConnectSite(site))));
    private StackPanel SiteIdentity(JsonNode site) => Stack(Line(Identify(Heading(site.Str("origin"), 17), "ReviewOrigin"), Tile("\uE774")),
        CodeField(T("站点编号", "Site ID"), site.Str("sid")), CodeField(T("根指纹", "Root fingerprint"), site.Str("fingerprint")));
    private async Task InspectSite(string link, TextBox? pastedInto = null)
    {
        var site = await Rpc("inspect", new { link }) ?? throw new IOException("INVALID_SERVER_CONFIGURATION");
        if (pastedInto != null) pastedInto.Text = link;
        var detail = SiteIdentity(site);
        detail.Children.Add(Secondary(site.Bool("known") ?
            T("与本机保存的站点记录一致。", "Matches the site saved on this PC.") :
            T("请向管理员逐字核对以上内容。确认后才会发出连接请求。", "Compare all details with the administrator. Connecting starts only after confirmation.")));
        if (await Ask(T("核对站点", "Check site details"), detail, T("连接", "Connect"), true)) await ConnectSite(site);
    }
    private async Task ConnectSite(JsonNode site)
    {
        Banner.IsOpen = false;
        AcceptState(await Rpc("connect", new { scope = site.Str("scope") }));
    }
    private StackPanel ChooseIdentity(JsonNode site)
    {
        var rows = state.Rows("accounts").ToArray();
        var siteActions = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 8, VerticalAlignment = VerticalAlignment.Center };
        siteActions.Children.Add(Tool("\uE946", T("站点信息", "Site details"), () => Read(T("已连接", "Connected"), SiteIdentity(site))));
        siteActions.Children.Add(Identify(AccessButton(T("切换站点", "Change site"), async () => AcceptState(await Rpc("disconnect")),
            glyph: "\uE72B"), "ChangeSite"));
        var heading = rows.Length == 0 && state?["pairAttempt"] == null ? T("添加账号", "Add an account") : T("选择账号", "Choose an account");
        var panel = Stack(Heading(heading, 30),
            WithActions(Secondary(site.Str("origin"), 14), siteActions, english ? 372 : 342));
        panel.Spacing = 14;
        var attempt = state?["pairAttempt"];
        if (attempt != null) panel.Children.Add(PairingReminder(attempt, rows));
        foreach (var row in rows.OrderByDescending(r => r.Bool("selected")))
        {
            var pending = row.Bool("pending");
            var kind = row.Str("kind");
            var caption = pending ? kind switch
            {
                "recover" => T("恢复申请", "Recovery"),
                "register" => T("注册申请", "Registration"),
                _ => T("待首次登录", "Ready to sign in")
            } : T("本机身份", "Saved identity");
            var actions = Row();
            var signIn = row.Bool("correctable") ? null :
                NeedsTime(AccessButton(T("登录", "Sign in"), () => Login(row), row.Bool("selected") || rows.Length == 1, "\uE8FB"));
            if (pending && signIn != null) actions.Children.Add(signIn);
            if (pending && kind is "recover" or "register")
            {
                actions.Children.Add(AccessButton(T("检查申请", "Check status"), () => CheckApplication(row, false)));
                actions.Children.Add(AccessButton(row.Bool("correctable") ? T("修改昵称", "Edit name") : T("重试申请", "Resubmit"),
                    () => CheckApplication(row, true), row.Bool("correctable")));
            }
            if (pending) actions.Children.Add(DestructiveButton(T("放弃", "Discard"), () => AtAccess(() => DiscardApplication(row))));
            var identity = Stack(Line(Caption(MemberName(row), $"{caption}  ·  {Short(row.Str("fingerprint"))}"), Portrait(row),
                Tool("\uE946", T("查看身份", "Show identity"), () => Read(caption, DeviceIdentity(row)))));
            if (row.Bool("selected")) identity.Children.Add(Pill(T("上次登录", "Last sign-in")));
            if (row.Bool("correctable")) identity.Children.Add(Text(T("请更换昵称。已校验的恢复文件仍然有效。", "Choose a new name. Your verified recovery file is still valid."), 14, "ChirpDanger"));
            if (!pending && signIn != null) identity.Children.Add(WideAccessButton(signIn, 46));
            if (actions.Children.Count > 0) identity.Children.Add(actions);
            panel.Children.Add(new Border { Style = Design("ChirpCard"), Child = identity });
        }
        if (state.Bool("pickup") && attempt != null)
        {
            panel.Children.Add(Card(Caption(T("继续设备配对", "Resume pairing"), T("领取并保存上次授权的设备证书。", "Collect the certificate for your previous authorization.")),
                Row(NeedsTime(AccessButton(T("领取证书", "Collect"), async () =>
                {
                    await LocalPresence();
                    AcceptState(await Rpc("pickup"));
                }, true)),
                    DestructiveButton(T("放弃领取", "Discard"), () => AtAccess(async () =>
                    {
                        if (await Ask(T("放弃领取？", "Discard pending certificate?"),
                            Text(T("之后需要重新配对。本机记录会删除，站点上的登记仍然保留。", "You'll need to pair again. The registration on the site remains.")),
                            T("放弃", "Discard"), danger: true))
                        {
                            await LocalPresence();
                            AcceptState(await Rpc("discardPickup", new { account = attempt.Str("account"), device = attempt.Str("device") }));
                        }
                    })))));
        }
        if (rows.Length != 0) panel.Children.Add(Divider(T("其他方式", "Other options")));
        if (rows.Length == 0) panel.Children.Add(Secondary(T("已有账号？在已登录的设备上打开「授权新设备」。", "Already have an account? Open Authorize new device on a signed-in device.")));
        panel.Children.Add(AccessPair(Identify(AccessButton(T("注册账号", "Register"), () => Enroll(false), rows.Length == 0, "\uE8FA"), "StartRegistration"),
            Identify(AccessButton(T("恢复账号", "Recover account"), () => Enroll(true), glyph: "\uE777"), "StartRecovery")));
        if (!state.Bool("pickup") && attempt == null)
            panel.Children.Add(WideAccessButton(Identify(NeedsTime(AccessButton(T("由已有设备授权本机", "Pair with an existing device"),
                () => StartVerification(new { action = "candidate" }), glyph: "\uED14")), "PairThisDevice")));
        return panel;
    }

    private Border PairingReminder(JsonNode attempt, JsonNode[] rows)
    {
        var account = attempt.Str("account");
        var device = attempt.Str("device");
        var saved = rows.SingleOrDefault(row => row.Str("account") == account && row.Str("id") == device &&
            row.Str("fingerprint") == attempt.Str("fingerprint"));
        var pickup = state.Bool("pickup");
        var description = saved != null ? T("已保存本机身份，可以继续登录。", "This identity is on this PC. You can sign in.") :
            pickup ? T("请在下方领取证书。", "Collect the certificate below.") :
            T("本机没有完整身份。旧设备可能已签发，请在旧设备的「个人设备」核对编号和指纹。若已登记，请先撤销这台设备再重新配对。",
              "The identity is incomplete. Check the device ID and fingerprint in My devices on the original device. If it was registered, revoke it before pairing again.");
        var body = Stack(Caption(T("最近的配对", "Recent pairing"), description),
            CodeField(T("账号编号", "Account ID"), account), CodeField(T("新设备编号", "New device ID"), device));
        var actions = Row();
        if (saved != null) actions.Children.Add(NeedsTime(AccessButton(T("登录这台设备", "Sign in on this device"), () => Login(saved), true)));
        if (!pickup) actions.Children.Add(AccessButton(T("移除提醒", "Dismiss reminder"), async () =>
        {
            if (await Ask(T("移除此配对提醒？", "Dismiss this pairing reminder?"),
                Stack(Mono(device), Text(T("只移除提醒。已保存的身份和站点上的设备登记都会保留。", "Saved identities and device registrations will stay in place."))),
                T("移除提醒", "Dismiss"), true))
                AcceptState(await Rpc("dismissPairing", new { account, device }));
        }));
        if (actions.Children.Count != 0) body.Children.Add(actions);
        return Identify(new Border { Style = Design("ChirpCard"), Child = body }, "PairingReminder");
    }

    private StackPanel DeviceIdentity(JsonNode row)
    {
        var panel = DeviceFields(row);
        panel.Children.Insert(0, Line(Heading(MemberName(row), 17), Portrait(row, 44)));
        return panel;
    }
    private StackPanel DeviceFields(JsonNode row)
    {
        var panel = Stack(CodeField(T("账号编号", "Account ID"), row.Str("account")));
        var id = row.Str("device") == "" ? row.Str("id") : row.Str("device");
        if (id.Length != 0) panel.Children.Add(CodeField(T("设备编号", "Device ID"), id));
        panel.Children.Add(CodeField(T("设备指纹", "Device fingerprint"), row.Str("fingerprint")));
        if (row.Str("request").Length != 0) panel.Children.Add(CodeField(T("申请编号", "Request ID"), row.Str("request")));
        return panel;
    }
    private async Task Login(JsonNode row)
    {
        var panel = DeviceIdentity(row);
        panel.Children.Add(Secondary(T("登录会结束此账号在其他设备上的活动登录。", "Signing in ends this account's active login on another device.")));
        var prior = state.Rows("accounts").FirstOrDefault(x => !x.Bool("pending") && x.Str("account") == row.Str("account"));
        if (row.Bool("pending") && prior != null) panel.Children.Add(Field(T("成功后替换此本机身份", "Local identity replaced on success"), prior.Str("fingerprint")));
        var restore = Switch(LaunchLabel, row.Bool("restore"));
        panel.Children.Add(restore);
        panel.Children.Add(Secondary(LaunchHint));
        if (!await Ask(T("登录这个账号？", "Sign in to this account?"), panel, T("登录", "Sign in"), true)) return;
        await LocalPresence();
        AcceptState(await Rpc("login", row.Selector(enabled: restore.IsOn)));
    }
    private async Task DiscardApplication(JsonNode row)
    {
        var panel = DeviceIdentity(row);
        panel.Children.Add(Text(T("这会删除暂存的本机私钥。站点上的申请和设备仍保留。", "This deletes the staged private key. The site keeps its application and device records.")));
        if (row.Str("kind") == "register")
            panel.Children.Add(Secondary(T("将先检查申请。待审批或已批准的首次注册必须保留原设备完成激活。", "Chirp will check the receipt first. A pending or approved registration needs its original device for activation.")));
        if (await Ask(T("放弃暂存身份？", "Discard staged identity?"), panel, T("放弃", "Discard"), danger: true))
        {
            await LocalPresence();
            AcceptState(await Rpc("discardPending", row.Selector()));
        }
    }
    private async Task CheckApplication(JsonNode row, bool retry)
    {
        var name = row.Str("name");
        if (retry)
        {
            var panel = DeviceIdentity(row);
            if (row.Bool("correctable"))
            {
                var input = Identify(new TextBox { Header = T("新昵称", "New display name"), Text = name, MaxLength = 160 }, "CorrectRegistrationName");
                panel.Children.Add(Secondary(T("站点没有接受原昵称。换一个昵称即可继续使用原申请编号、设备和已核对的备份。",
                    "The site declined this name. Choose a new one to keep your request ID, device and verified backup.")));
                panel.Children.Add(input);
                var box = Dialogs.Box(XamlRoot, T("修改昵称", "Edit name"), panel, T("取消", "Cancel"), T("重新提交", "Submit again"));
                box.IsPrimaryButtonEnabled = false;
                input.TextChanged += (_, _) => box.IsPrimaryButtonEnabled = input.Text.Trim() != name && DesktopText.ValidName(input.Text.Trim());
                if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
                var corrected = input.Text.Trim();
                if (corrected == name || !DesktopText.ValidName(corrected)) throw new IOException("INVALID_NAME");
                name = corrected;
            }
            else
            {
                panel.Children.Add(Secondary(T("先检查原申请。未送达时原样重试，已被管理员拒绝时以新编号重新申请。其他情况只显示回执。",
                    "Check the original request first. Retry a missing request unchanged, or use a new ID after an administrator declines it. Otherwise, just show the receipt.")));
                if (!await Ask(T("检查并重试", "Check and resubmit"), panel, T("继续", "Continue"))) return;
            }
            await LocalPresence();
        }
        JsonNode? receipt;
        try { receipt = await Rpc(retry ? "requestAgain" : "requestStatus", row.Selector(name)); }
        finally { if (retry) await ReloadAccess(); }
        if (receipt != null) await ShowReceipt(receipt);
    }
    private async Task ReloadAccess()
    {
        if (!Online && !closed && !locking && !stopped && !lockedByOS) AcceptState(await Rpc("state"));
    }
    private Task ShowReceipt(JsonNode receipt)
    {
        var status = receipt.Str("state") switch
        {
            "approved" => T("已批准，请回到账号列表登录以完成激活。", "Approved. Sign in from the account list to complete activation."),
            "rejected" => T("申请已被拒绝。请联系管理员后再重试。", "Rejected. Contact the administrator before resubmitting."),
            _ => T("等待审批。请通过独立渠道向管理员核对申请编号和完整指纹。", "Pending. Check the request ID and full fingerprint with the administrator through another channel.")
        };
        return Read(T("申请回执", "Application receipt"), Stack(Text(status), DeviceIdentity(receipt)));
    }
}
