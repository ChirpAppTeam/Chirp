using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Windows.System;

namespace Chirp;

public sealed partial class MainPage
{
    private bool accessBusy;
    private bool choosingSite;
    private readonly ApplicationReceipts applicationReceipts = new();
    private async Task AtAccess(Func<Task> action)
    {
        if (accessBusy || Online || locking || stopped) return;
        if (!state.Bool("locked")) DisarmLaunch();
        accessBusy = true;
        Access.IsEnabled = SiteQrMenu.IsEnabled = WelcomeSettings.IsEnabled = false;
        try { await action(); }
        finally
        {
            accessBusy = false;
            Access.IsEnabled = SiteQrMenu.IsEnabled = WelcomeSettings.IsEnabled = true;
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
            (Online ? T("收到连接码。切换服务器前请先退出登录。", "Server connection code received. Sign out first to switch servers.") : T("收到服务器连接码", "Server connection code received")) :
            (Online ? T("收到设备配对链接", "Device pairing link received") : T("收到配对链接。请先登录对应的服务器。", "Pairing link received. Sign in to the corresponding server first."));
        var action = connect ? T("填入连接码", "Fill in code") : T("查看", "Review");
        if (connect && !Online && state["site"] != null)
            LinkNotice.Message = T("收到新的服务器连接码。填入后将返回连接页。", "New server connection code received. Filling it in takes you back to the connection page.");
        LinkNotice.ActionButton = connect != Online ? ActionButton(action, async () =>
        {
            if (link != pendingCallback || accessBusy) return;
            pendingCallback = "";
            LinkNotice.IsOpen = false;
            LinkNotice.ActionButton = null;
            if (link == "") return;
            if (connect) await AtAccess(() => ImportSiteCode(link));
            else await InspectPairingCode(link);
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

    private void RenderAccess(string siteDraft = "")
    {
        if (Online || closed || stopped || state == null) return;
        FrameworkElement content;
        var showFooter = true;
        if (state.Bool("corrupt"))
            content = AccessState("\uE7BA", Tone.Amber, T("无法读取本机身份", "Can't read local identities"),
                T("身份库不可用。请先检查 Windows 用户和本机存储。清空会删除所有服务器的本机身份。", "Check your Windows sign-in and storage first. Clearing removes local identities for all servers."),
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
        else if (state["site"] is { } site)
        {
            content = ChooseIdentity(site);
            showFooter = false;
        }
        else if (!choosingSite && state["lastLogin"] is { } last)
        {
            content = SavedLogin(last);
            showFooter = false;
        }
        else content = ChooseSite(siteDraft);
        Access.Content = content;
        SiteQrMenu.Visibility = WelcomeDivider.Visibility = Visible(SiteCodeEditor != null);
        WelcomeFooter.Visibility = Visible(showFooter);
        Reveal(Access, 10, 280);
        WelcomeScroller.ChangeView(null, 0, null, true);
    }

    private Task ShowSiteChooser(bool show) => AtAccess(() =>
    {
        choosingSite = show;
        Banner.IsOpen = false;
        RenderAccess();
        return Task.CompletedTask;
    });

    private StackPanel SavedLogin(JsonNode last)
    {
        var portrait = Portrait(last, 88);
        portrait.HorizontalAlignment = HorizontalAlignment.Center;
        var name = Heading(MemberName(last), 26);
        var origin = Secondary(last.Str("origin"), 14);
        name.TextAlignment = origin.TextAlignment = TextAlignment.Center;
        var identity = Stack(name, origin);
        identity.Spacing = 4;

        var resume = NeedsTime(AccessButton(T("使用上次的本机身份登录", "Sign in with your saved identity"),
            () => ContinueSaved(last, false), true));
        Identify(resume, "ContinueSaved");
        var change = QuietButton(T("切换服务器或账号", "Switch server or account"), () => ShowSiteChooser(true));
        Identify(change, "SwitchSiteOrAccount");
        change.HorizontalAlignment = HorizontalAlignment.Center;
        var actions = Stack(WideAccessButton(resume, 48), change);
        actions.Margin = new Thickness(0, 12, 0, 0);

        var panel = Stack(portrait, identity, actions);
        panel.Spacing = 16;
        panel.MaxWidth = 320;
        return panel;
    }

    // The draft belongs to this particular form. Rebuilding its localized
    // controls can carry it over, but leaving the page or locking cannot.
    private TextBox? SiteCodeEditor => (Access.Content as StackPanel)?.Tag as TextBox;

    private FrameworkElement ChooseSite(string draft)
    {
        var input = new TextBox
        {
            Header = T("服务器连接码", "Server connection code"), PlaceholderText = "chirp://connect?…",
            MinHeight = 46, Padding = new Thickness(14, 12, 8, 12),
            MaxLength = 4096, Text = draft, SelectionStart = draft.Length,
            IsSpellCheckEnabled = false, IsTextPredictionEnabled = false, FlowDirection = FlowDirection.LeftToRight
        };
        Identify(input, "SiteCode");
        var sites = state.Rows("sites").ToArray();
        FrameworkElement title = Heading(T("连接服务器", "Connect to a server"), 32);
        if (state?["lastLogin"] != null)
        {
            var back = Tool("\uE72B", T("返回上次登录", "Back to saved sign-in"), () => ShowSiteChooser(false));
            title = Line(title, Identify(back, "BackToSavedLogin"));
        }
        var intro = Stack(title,
            Secondary(T("输入管理员提供的连接码，检查通过后将自动连接。", "Enter the code from your administrator. Chirp will check it and connect automatically."), 15));
        intro.Spacing = 10;
        intro.Margin = new Thickness(0, 0, 0, 8);
        var body = Stack(intro);
        body.Tag = input;
        body.Spacing = 16;
        if (sites.Length > 0)
        {
            body.Children.Add(Secondary(T("最近使用", "Recent server")));
            body.Children.Add(SiteChoice(sites[0]));
        }
        body.Children.Add(input);
        body.Children.Add(SiteCodeButton(input));
        if (sites.Length > 1)
        {
            var more = Stack();
            foreach (var site in sites.Skip(1)) more.Children.Add(SiteChoice(site));
            body.Children.Add(new Expander { Header = T("其他服务器", "Other servers"), Content = more, HorizontalAlignment = HorizontalAlignment.Stretch });
        }
        return body;
    }

    private Button SiteCodeButton(TextBox input)
    {
        static Grid ButtonContent(string text, FrameworkElement icon)
        {
            var row = Line(new TextBlock { Text = text, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center }, icon);
            row.ColumnSpacing = 8;
            row.HorizontalAlignment = HorizontalAlignment.Center;
            return row;
        }
        var label = T("检查连接码", "Check code");
        var connecting = T("正在连接…", "Connecting…");
        var ring = new ProgressRing { Width = 20, Height = 20, IsActive = false };
        var caption = ButtonContent(label, Glyph("\uE72A"));
        var loading = ButtonContent(connecting, ring);
        var check = Glyph("\uE73E", 23);
        check.Style = Design("ChirpToolIcon");
        var content = new Grid { Children = { caption, loading, check } };
        var button = WideAccessButton(new Button { Style = Design("ChirpPrimary"), Content = content }, 48);
        Identify(button, "InspectSite");
        AutomationProperties.SetLiveSetting(button, AutomationLiveSetting.Polite);
        void ShowStep(UIElement step, string name)
        {
            foreach (var item in content.Children) item.Opacity = item == step ? 1 : 0;
            AutomationProperties.SetName(button, name);
        }
        ShowStep(caption, label);

        async Task CheckAndConnect()
        {
            var fade = systemUI.AnimationsEnabled ? new ScalarTransition { Duration = TimeSpan.FromMilliseconds(140) } : null;
            foreach (var item in content.Children) item.OpacityTransition = fade;
            ring.Visibility = Visible(fade != null);
            ring.IsActive = fade != null;
            ShowStep(loading, connecting);
            try
            {
                await ConnectSiteCode(input.Text.Trim(), fade, () => ShowStep(check, T("已连接", "Connected")));
            }
            finally
            {
                ring.IsActive = false;
                if (input == SiteCodeEditor) ShowStep(caption, label);
            }
        }

        async Task Submit()
        {
            if (input != SiteCodeEditor || !button.IsEnabled || accessBusy) return;
            await Run(() => AtAccess(CheckAndConnect), progress: false);
            if (input == SiteCodeEditor && Owner.AtFront()) input.Focus(FocusState.Programmatic);
        }
        button.Click += async (_, _) => await Submit();
        // Restoring text before the editor is loaded may not raise TextChanged.
        button.IsEnabled = !string.IsNullOrWhiteSpace(input.Text);
        input.TextChanged += (_, _) =>
        {
            DisarmLaunch();
            button.IsEnabled = !string.IsNullOrWhiteSpace(input.Text);
        };
        input.KeyDown += async (_, args) =>
        {
            if (args.Key != VirtualKey.Enter || !button.IsEnabled) return;
            args.Handled = true;
            await Submit();
        };
        return button;
    }

    private async Task ConnectSiteCode(string link, ScalarTransition? fade, Action showCheck)
    {
        var owner = sessionNumber;
        Banner.IsOpen = false;
        // Start the request immediately. Only a successful fast connection waits for the spinner.
        var minimum = fade != null ? Task.Delay(240) : Task.CompletedTask;
        JsonNode next;
        try
        {
            var site = await InspectSite(link);
            next = await ConnectSite(site);
        }
        catch (ProtocolException e) when (e.Message is "IDENTITY_CHANGED" or "SERVER_CONFIGURATION_CHANGED")
        {
            RequireSession(owner);
            Notice(T("服务器身份与连接码或本机记录不符，或配置已回退。请向管理员确认连接码。",
                "The server identity doesn't match the code or saved record, or its configuration was rolled back. Check the code with your administrator."), InfoBarSeverity.Error);
            return;
        }
        await minimum;
        RequireSession(owner);
        showCheck();
        if (fade != null)
        {
            await Task.Delay(420);
            RequireSession(owner);
            WelcomeBody.OpacityTransition = fade;
            WelcomeBody.Opacity = 0;
            await Task.Delay(fade.Duration);
            WelcomeBody.Opacity = 1;
            RequireSession(owner);
        }
        AcceptState(next);
    }

    private Task ImportSiteQr(Func<Task<string?>> readCode) => Run(() => AtAccess(async () =>
    {
        if (SiteCodeEditor != null && await readCode() is { } code) await ImportSiteCode(code);
    }));

    // Validate imported codes locally before replacing a draft or leaving another site.
    private async Task ImportSiteCode(string link)
    {
        if (!link.StartsWith("chirp://connect?", StringComparison.Ordinal)) throw new IOException("WRONG_CODE_KIND");
        await InspectSite(link);
        if (state?["site"] != null) await ChangeSite();
        Banner.IsOpen = false;
        if (SiteCodeEditor is { } editor)
        {
            editor.Text = link;
            editor.SelectionStart = link.Length;
        }
        else
        {
            choosingSite = true;
            RenderAccess(link);
        }
    }

    private Border SiteChoice(JsonNode site) => Card(Line(Caption(site.Str("origin"), Short(site.Str("fingerprint"), 18), 15),
        Tile("\uE774"), AccessButton(T("连接", "Connect"), async () => AcceptState(await ConnectSite(site)))));
    private StackPanel SiteIdentity(JsonNode site) => Stack(Line(Identify(Heading(site.Str("origin"), 17), "ReviewOrigin"), Tile("\uE774")),
        CodeField(T("服务器编号", "Server ID"), site.Str("sid")), CodeField(T("根指纹", "Root fingerprint"), site.Str("fingerprint")));
    private async Task<JsonNode> InspectSite(string link)
    {
        try { return await Rpc("inspect", new { link }) ?? throw new IOException("INVALID_SERVER_CONFIGURATION"); }
        catch (ProtocolException e) when (e.Message is "INVALID" or "INVALID_SERVER_CONFIGURATION")
        {
            // Inspection happens locally, before the server has sent a configuration.
            throw new IOException("INVALID_SERVER_ADDRESS", e);
        }
    }

    private async Task<JsonNode> ConnectSite(JsonNode site)
    {
        Banner.IsOpen = false;
        var scope = site.Str("scope");
        var next = await Rpc("connect", new { scope });
        if (next?["site"] == null || next.Str("scope") != scope) throw new IOException("INVALID_SERVER_CONFIGURATION");
        return next;
    }
    private async Task ChangeSite()
    {
        var next = await Rpc("disconnect");
        choosingSite = true;
        AcceptState(next);
    }

    private StackPanel AccountHeader(JsonNode site, string title)
    {
        var details = T("服务器信息", "Server details");
        var info = Tool("\uE946", details, () => AtAccess(() => Read(details, SiteIdentity(site))));
        var verified = Glyph("\uE930", 16);
        verified.Style = Design("ChirpMintIcon");
        var address = Secondary($"{T("服务器已验证", "Server verified")}  ·  {site.Str("origin")}", 14);
        var status = Line(address, verified, Identify(info, "SiteDetails"));
        status.HorizontalAlignment = HorizontalAlignment.Left;
        status.ColumnSpacing = 8;
        var header = Stack(Heading(title, 32), status);
        header.Spacing = 4;
        header.Margin = new Thickness(0, 0, 0, 8);
        return header;
    }

    private Button AccountOption(string title, string hint, string glyph, Tone tone, Func<Task> action)
    {
        var button = QuietButton(title, () => AtAccess(action));
        var content = Line(Caption(title, hint), Tile(glyph, tone), Glyph("\uE76C", 13));
        content.ColumnSpacing = 16;
        button.Content = content;
        button.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        button.Padding = new Thickness(14, 12, 14, 12);
        // The caption and icon have their own theme brushes. Pairing can start disabled before load.
        void UpdateOpacity() => content.Opacity = button.IsEnabled ? 1 : .55;
        button.Loaded += (_, _) => UpdateOpacity();
        button.IsEnabledChanged += (_, _) => UpdateOpacity();
        AutomationProperties.SetHelpText(button, hint);
        return WideAccessButton(button, 74);
    }

    private StackPanel AccountOptions(bool firstAccount, bool canPair)
    {
        var label = T("注册新账号", "Create an account");
        Task Register() => Enroll(false);
        var register = firstAccount
            ? WideAccessButton(AccessButton(label, Register, true, "\uE8FA"), 50)
            : AccountOption(label, T("填写昵称，自动生成离线备份", "Choose a display name. Chirp creates your offline backup."), "\uE8FA", Tone.Blue, Register);
        Identify(register, "StartRegistration");
        var divider = Divider(firstAccount ? T("已有账号？", "Already have an account?") : T("其他方式", "Other options"));
        divider.Margin = new Thickness(0, firstAccount ? 18 : 6, 0, 4);
        var options = firstAccount ? Stack(register, divider) : Stack(divider, register);
        options.Spacing = 10;
        if (canPair)
        {
            var pair = AccountOption(T("配对这台电脑", "Pair this PC"),
                T("用已登录的设备扫码授权", "Scan with a signed-in device."),
                "\uED14", Tone.Blue, () => StartVerification(new { action = "candidate" }));
            options.Children.Add(Identify(NeedsTime(pair), "PairThisDevice"));
        }
        var recover = AccountOption(T("恢复账号", "Recover account"),
            T("需要 .chirpkey 文件和恢复密码", "Use your .chirpkey file and password."),
            "\uE785", Tone.Iris, () => Enroll(true));
        options.Children.Add(Identify(recover, "StartRecovery"));
        return options;
    }

    private StackPanel ChooseIdentity(JsonNode site)
    {
        var rows = state.Rows("accounts").ToArray();
        var attempt = state?["pairAttempt"];
        var firstAccount = rows.Length == 0 && attempt == null;
        var heading = firstAccount ? T("添加账号", "Add an account") : T("选择账号", "Choose an account");
        var panel = Stack(AccountHeader(site, heading));
        panel.Spacing = 16;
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
            var application = pending && kind is "recover" or "register";
            var status = application ? applicationReceipts.Status(state.Str("scope"), row) : "";
            var description = status switch
            {
                "approved" => T("已通过，请登录", "Approved. Sign in to continue."),
                "rejected" => T("已拒绝", "Declined"),
                "pending" => T("审批中", "Awaiting approval"),
                _ when application && !row.Bool("correctable") => T("待查询", "Check for updates"),
                _ => Short(row.Str("fingerprint"))
            };
            var identity = Stack(Line(Caption(MemberName(row), $"{caption}  ·  {description}"), Portrait(row),
                Tool("\uE946", T("查看身份", "Show identity"), () => Read(caption, DeviceIdentity(row)))));
            if (row.Bool("selected")) identity.Children.Add(Pill(T("上次登录", "Last sign-in")));
            Button SignIn(bool primary) => NeedsTime(AccessButton(T("登录", "Sign in"), () => Login(row), primary, "\uE8FB"));
            if (!pending || status == "approved")
                identity.Children.Add(WideAccessButton(SignIn(status == "approved" || row.Bool("selected") || rows.Length == 1)));
            else
            {
                var discard = DestructiveButton(PendingActionLabels(kind).Discard, () => AtAccess(() => DiscardApplication(row)));
                if (status == "rejected")
                    identity.Children.Add(WideAccessButton(discard));
                else if (row.Bool("correctable"))
                {
                    identity.Children.Add(Text(T("请更换昵称。已校验的恢复文件仍然有效。", "Choose a new name. Your verified recovery file is still valid."), 14, "ChirpDanger"));
                    identity.Children.Add(AccessPair(AccessButton(T("修改昵称", "Edit name"), () => SubmitMissingApplication(row), true), discard));
                }
                else if (application)
                    identity.Children.Add(AccessPair(AccessButton(T("查看进度", "Check status"), () => CheckApplication(row), true), discard));
                else
                    identity.Children.Add(Row(SignIn(rows.Length == 1), discard));
            }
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
                            Text(T("之后需要重新配对。本机记录会删除，服务器上的登记仍然保留。", "You'll need to pair again. The registration on the server remains.")),
                            T("放弃", "Discard"), danger: true))
                        {
                            await LocalPresence();
                            AcceptState(await Rpc("discardPickup", new { account = attempt.Str("account"), device = attempt.Str("device") }));
                        }
                    })))));
        }
        panel.Children.Add(AccountOptions(firstAccount, !state.Bool("pickup") && attempt == null));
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
                Stack(Mono(device), Text(T("只移除提醒。已保存的身份和服务器上的设备登记都会保留。", "Saved identities and device registrations will stay in place."))),
                T("移除提醒", "Dismiss"), true))
                AcceptState(await Rpc("dismissPairing", new { account, device }));
        }));
        if (actions.Children.Count != 0) body.Children.Add(actions);
        return Identify(new Border { Style = Design("ChirpCard"), Child = body }, "PairingReminder");
    }

    private StackPanel DeviceIdentity(JsonNode row)
    {
        var panel = DeviceFields(row);
        if (row.Str("trust") is "seen" or "verified" or "newDevice")
            panel.Children.Insert(0, Secondary(DeviceDescription(row)));
        var name = Heading(MemberName(row), 17);
        panel.Children.Insert(0, Line(row["platform"] == null ? name : WithActions(name, PlatformBadge(row), 200), Portrait(row, 44)));
        return panel;
    }
    private StackPanel DeviceFields(JsonNode row, bool includeFingerprint = true)
    {
        var panel = Stack(CodeField(T("账号编号", "Account ID"), row.Str("account")));
        var id = row.Str("device") == "" ? row.Str("id") : row.Str("device");
        if (id.Length != 0) panel.Children.Add(CodeField(T("设备编号", "Device ID"), id));
        if (includeFingerprint) panel.Children.Add(CodeField(T("设备指纹", "Device fingerprint"), row.Str("fingerprint")));
        if (row.Str("request").Length != 0) panel.Children.Add(CodeField(T("申请编号", "Request ID"), row.Str("request")));
        return panel;
    }
    private async Task<bool?> ConfirmLogin(JsonNode row)
    {
        var registering = row.Bool("pending") && row.Str("kind") == "register";
        var portrait = new Grid { Children = { Portrait(row, 76) } };
        if (registering)
        {
            var check = Glyph("\uE73E", 14);
            check.Style = Design("ChirpMintIcon");
            portrait.Children.Add(new Border { Style = Design("ChirpApprovalBadge"), Child = check, Margin = new Thickness(0, 0, -4, -2) });
        }
        var photo = new Viewbox { Child = portrait, HorizontalAlignment = HorizontalAlignment.Center };
        var name = Identify(Heading(MemberName(row), 23), "LoginDisplayName");
        name.TextAlignment = TextAlignment.Center;
        name.MaxLines = 2;
        name.TextTrimming = TextTrimming.CharacterEllipsis;
        name.IsTextTrimmedChanged += (_, _) => ToolTipService.SetToolTip(name, name.IsTextTrimmed ? name.Text : null);
        var profile = Stack(photo, name);
        if (!registering)
        {
            var note = Secondary(T("登录后，其他设备上的这个账号会退出登录。", "Signing in will sign this account out on other devices."));
            note.TextAlignment = TextAlignment.Center;
            profile.Children.Add(note);
        }
        var panel = Stack(profile);
        panel.MaxWidth = 320;
        var prior = state.Rows("accounts").FirstOrDefault(x => !x.Bool("pending") && x.Str("account") == row.Str("account"));
        if (row.Bool("pending") && prior != null) panel.Children.Add(Field(T("成功后替换此本机身份", "Local identity replaced on success"), prior.Str("fingerprint")));

        var label = Text(LaunchLabel, 15, "ChirpHeading");
        var restore = Identify(new ToggleSwitch
        {
            IsOn = LaunchLogin.DefaultFor(row), MinWidth = 0, OnContent = null, OffContent = null
        }, "AutoSignInNextTime");
        AutomationProperties.SetLabeledBy(restore, label);
        var option = Inset(Line(label, trailing: restore));
        option.CornerRadius = new CornerRadius(14);
        panel.Children.Add(option);
        void Fit(double height)
        {
            var compact = height < 240 * systemUI.TextScaleFactor;
            photo.Width = photo.Height = compact ? 44 : 76;
            name.FontSize = compact ? 19 : 23;
            profile.Spacing = compact ? 5 : 10;
            panel.Spacing = compact ? 10 : 20;
            var padding = compact ? 4 : 10;
            option.Padding = new Thickness(16, padding, 4, padding);
        }
        var box = Dialogs.Box(XamlRoot, "", panel, T("取消", "Cancel"), T("登录", "Sign in"),
            defaultPrimary: false, minWidth: 320, fitContent: Fit);
        AutomationProperties.SetName(box, T("登录确认", "Confirm sign-in"));
        return await Dialogs.Show(box) == ContentDialogResult.Primary ? restore.IsOn : null;
    }
    private async Task Login(JsonNode row)
    {
        if (await ConfirmLogin(row) is not bool autoSignIn) return;
        await LocalPresence();
        JsonNode? signedIn;
        try { signedIn = await Rpc("login", row.Selector(enabled: autoSignIn)); }
        catch (ProtocolException e) when (row.Bool("pending") && e.Message is "REGISTRATION_PENDING" or "REGISTRATION_REJECTED" or "APPLICATION_NOT_RECEIVED")
        {
            applicationReceipts.Forget(state.Str("scope"), row);
            RenderAccess();
            throw;
        }
        applicationReceipts.Forget(state.Str("scope"), row);
        AcceptState(signedIn);
    }
    private (string Keep, string Discard) PendingActionLabels(string kind) => kind is "register" or "recover"
        ? (T("保留申请", "Cancel"), T("取消申请", "Discard"))
        : (T("取消", "Cancel"), T("放弃", "Discard"));

    private Border DiscardRegistrationWarning()
    {
        var icon = Glyph("\uE7BA", 21);
        icon.Style = Design("ChirpRoseIcon");
        icon.VerticalAlignment = VerticalAlignment.Top;
        icon.Margin = new Thickness(0, 1, 0, 0);
        var message = Text(T("取消申请后您之前备份的离线密钥文件将完全失效，且本次已提交到服务器的申请记录无法撤回，请知悉。",
            "If you discard this registration, your offline backup key will no longer work. The application you submitted to the server cannot be withdrawn."), 15, "ChirpDanger");
        var warning = Stack(Identify(message, "DiscardRegistrationWarning"),
            Text(T("如有更多问题，请联系管理员。", "If you have any questions, contact your administrator.")));
        warning.Spacing = 7;
        return new Border { Style = Design("ChirpCaution"), Child = Line(warning, icon) };
    }
    private async Task DiscardApplication(JsonNode row)
    {
        string action = "";
        string title;
        StackPanel panel;
        var kind = row.Str("kind");
        if (kind == "register")
        {
            JsonNode? receipt;
            try { receipt = await Rpc("requestStatus", row.Selector()) ?? throw new IOException("REQUEST_FAILED"); }
            catch (ProtocolException e) when (e.Message == "APPLICATION_NOT_RECEIVED") { receipt = null; }
            if (receipt != null) RememberReceipt(receipt);
            if (receipt.Str("state") == "approved")
            {
                await ShowRegistrationReceipt("approved", row);
                return;
            }
            title = T("取消注册申请？", "Discard registration?");
            panel = Stack(Line(Heading(MemberName(row), 17), Portrait(row, 40)));
            if (receipt.Str("state") == "pending")
            {
                action = "discard-pending-registration";
                panel.Children.Add(DiscardRegistrationWarning());
            }
            else if (receipt.Str("state") == "rejected")
                panel.Children.Add(Text(T("将移除本机暂存的申请信息，您之前保存的离线密钥已经失效，请自行删除",
                    "This will remove the application details stored on this PC. The offline key you saved is no longer valid. Please delete it manually.")));
            else
                panel.Children.Add(Text(T("这会移除本机的申请和密钥，已保存的备份文件会保留。",
                    "This removes the request and key from this PC. Your backup files will remain.")));
        }
        else
        {
            title = T(kind == "recover" ? "取消恢复申请？" : "放弃暂存身份？", "Discard staged identity?");
            panel = DeviceIdentity(row);
            panel.Children.Add(Text(T("这会删除暂存的本机私钥。服务器会保留申请和设备登记。", "This deletes the staged private key. The server keeps its application and device records.")));
        }
        var (keep, discard) = PendingActionLabels(kind);
        var box = Dialogs.Box(XamlRoot, title, panel, keep, discard, defaultPrimary: false, danger: true);
        if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
        await LocalPresence();
        JsonNode? next;
        try { next = await Rpc("discardPending", row.Selector(action: action)); }
        catch (ProtocolException e) when (e.Message == "ACTIVATION_REQUIRED" && kind == "register")
        {
            // Approval may have won the race while the user was confirming.
            await CheckApplication(row);
            return;
        }
        applicationReceipts.Forget(state.Str("scope"), row);
        AcceptState(next);
    }
    private async Task CheckApplication(JsonNode row)
    {
        JsonNode receipt;
        try { receipt = await Rpc("requestStatus", row.Selector()) ?? throw new IOException("REQUEST_FAILED"); }
        catch (ProtocolException e) when (e.Message == "APPLICATION_NOT_RECEIVED")
        {
            applicationReceipts.Forget(state.Str("scope"), row);
            await SubmitMissingApplication(row);
            return;
        }
        await ShowReceipt(receipt, row);
    }
    private async Task SubmitMissingApplication(JsonNode row)
    {
        var name = row.Str("name");
        if (row.Bool("correctable"))
        {
            var input = Identify(new TextBox { Header = T("新昵称", "New display name"), Text = name, MaxLength = 160 }, "CorrectRegistrationName");
            var panel = Stack(Text(T("服务器未接受原昵称。换一个昵称即可继续使用原来的离线备份。",
                "The server declined this name. Choose a new one to keep your existing backup.")), input);
            var box = Dialogs.Box(XamlRoot, T("修改昵称", "Edit name"), panel, T("取消", "Cancel"), T("重新提交", "Submit again"));
            box.IsPrimaryButtonEnabled = false;
            input.TextChanged += (_, _) => box.IsPrimaryButtonEnabled = input.Text.Trim() != name && DesktopText.ValidName(input.Text.Trim());
            if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
            var corrected = input.Text.Trim();
            if (corrected == name || !DesktopText.ValidName(corrected)) throw new IOException("INVALID_NAME");
            name = corrected;
        }
        else if (!await Ask(T("申请未送达", "Application not received"),
            Text(T("服务器未收到这份申请。要用原来的资料补交吗？", "The server hasn't received this application. Send the original details now?")),
            T("补交申请", "Send application"), preferCancel: true))
        {
            RenderAccess();
            return;
        }
        await LocalPresence();
        JsonNode? receipt;
        try { receipt = await Rpc("requestAgain", row.Selector(name)); }
        catch (ProtocolException e) when (e.Transient) { throw new IOException("APPLICATION_UNCONFIRMED", e); }
        finally { await ReloadAccess(); }
        if (receipt != null) await ShowReceipt(receipt);
    }
    private async Task ReloadAccess()
    {
        if (!Online && !closed && !locking && !stopped && !lockedByOS) AcceptState(await Rpc("state"));
    }
    private void RememberReceipt(JsonNode receipt)
    {
        applicationReceipts.Remember(state.Str("scope"), receipt);
        RenderAccess();
    }
    private Task ShowReceipt(JsonNode receipt, JsonNode? checkedRow = null)
    {
        RememberReceipt(receipt);
        if (receipt.Str("kind") == "register") return ShowRegistrationReceipt(receipt.Str("state"), checkedRow);
        var status = receipt.Str("state") switch
        {
            "approved" => T("恢复申请已通过，请登录。", "Recovery approved. Sign in to continue."),
            "rejected" => T("恢复申请已被拒绝。请在账号列表中点「取消申请」移除本机记录。", "Recovery declined. Discard this application from the account list."),
            _ => T("等待审批。请通过独立渠道向管理员核对申请编号和完整指纹。", "Pending. Check the request ID and full fingerprint with the administrator through another channel.")
        };
        return Read(T("申请回执", "Application receipt"), Stack(Text(status), DeviceIdentity(receipt)));
    }

    private async Task ShowRegistrationReceipt(string result, JsonNode? checkedRow)
    {
        var offerLogin = result == "approved" && checkedRow != null && ClockReady;
        var (title, detail, glyph, tone) = result switch
        {
            "approved" => (T("注册申请已批准", "Registration approved"),
                T("请登录以完成账号激活。", "Sign in to activate your account."), "\uE930", Tone.Mint),
            "rejected" => (T("注册申请已被拒绝", "Registration declined"),
                T("请在账号列表中点「取消申请」移除本机记录。", "Discard this application from the account list."), "\uE7BA", Tone.Rose),
            "pending" when checkedRow != null => (T("注册申请正在审批中", "Awaiting approval"),
                T("请稍后再查看结果。", "Please check again later."), "\uE823", Tone.Blue),
            "pending" => (T("您的注册申请已提交", "Registration submitted"),
                T("请等待管理员审批。", "Please wait for administrator approval."), "\uE823", Tone.Blue),
            _ => throw new IOException("REQUEST_FAILED")
        };
        var halo = new Border
        {
            Style = Design(tone == Tone.Blue ? "ChirpPill" : $"Chirp{tone}Tile"),
            Width = 110, Height = 110, CornerRadius = new CornerRadius(55),
            HorizontalAlignment = HorizontalAlignment.Center
        };
        var gull = Illustration(Gull.Mail, 150);
        // Trim the transparent space above and below the bird in the square atlas.
        gull.Margin = new Thickness(0, -16, 0, -12);
        var art = new Viewbox
        {
            Child = new Grid { Children = { halo, gull } },
            HorizontalAlignment = HorizontalAlignment.Center, MaxWidth = 150
        };
        var icon = Glyph(glyph, 21);
        icon.Style = Design(tone == Tone.Blue ? "ChirpToolIcon" : $"Chirp{tone}Icon");
        var heading = Identify(Heading(title, 21), "RegistrationStatus");
        var hint = Secondary(detail, 15);
        heading.TextAlignment = hint.TextAlignment = TextAlignment.Center;
        // Read the result and its next step together even when the text wraps.
        AutomationProperties.SetName(heading, T($"{title}，{detail}", $"{title}. {detail}"));
        AutomationProperties.SetAccessibilityView(hint, AccessibilityView.Raw);
        var row = Line(heading, icon);
        row.ColumnSpacing = 8;
        row.HorizontalAlignment = HorizontalAlignment.Center;
        var content = Stack(art, row, hint);
        content.Spacing = 8;
        content.MaxWidth = 320;
        var box = Dialogs.Box(XamlRoot, "", content, offerLogin ? T("稍后", "Later") : T("知道了", "OK"),
            offerLogin ? T("登录", "Sign in") : "", minWidth: 320,
            fitContent: height => art.MaxHeight = Math.Max(48, height - 96 * systemUI.TextScaleFactor));
        if (!offerLogin)
        {
            box.StretchCloseButton = true;
            box.CloseButtonStyle = Design("ChirpDialogPrimary");
        }
        AutomationProperties.SetName(box, T("注册申请", "Registration"));
        box.Opened += (_, _) => Reveal(art);
        if (await Dialogs.Show(box) == ContentDialogResult.Primary && offerLogin)
            await Login(checkedRow!);
    }
}
