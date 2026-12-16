using Microsoft.UI.Dispatching;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;

namespace Chirp;

public sealed partial class MainPage
{
    private void ResetLocalizedViews()
    {
        DropStage();
        DropChatView();
        lobbyPage = peoplePage = adminPage = null;
        adminRosters.Clear();
        roomList = contacts = adminList = null;
        roomQuery = friendQuery = adminQuery = null;
        roomCount = contactCount = null;
        contactIllustration = null;
        roomDetail = summaryHost = devicesHost = null;
        roomColumns = null;
        roomRows.Reset();
        roomEmpty = noRooms = filterButton = null;
        roomDetailStamp = roomDetailId = "";
        adminCategory = contactCategory = null;
        accountPage = null;
        lobbySignature = contactsKey = profileStamp = "";
        shownInvitation = "";
        if (pendingCallback != "") LinkNotice.IsOpen = false;
    }
    private void ClearSessionViews()
    {
        deviceRequest++;
        deviceLoadFailed = false;
        adminRefresh++;
        adminLoading = adminLoadFailed = adminWriting = false;
        expandedAdminRows.Clear();
        personalDevices = administration = null;
        selectedRoom = "";
        roomFilter = RoomFilter.All;
        roomUnread = 0;
        showingDetail = false;
        validDirectoryUntil = 0;
        if (joining != null) joining.Cancelled = true;
        joining = null;
        EntryNotice.IsOpen = false;
        EntryNotice.ActionButton = null;
        EntryNotice.Message = "";
        LinkNotice.ActionButton = null;
        LinkNotice.IsOpen = false;
    }

    private void ApplySettingsAppearance()
    {
        if (closed || stopped || locking || lockedByOS) return;
        ApplyAppearance(SiteCodeEditor?.Text ?? "");
        ResumeCallback();
    }

    private string SystemSettingsTitle => T("系统设置", "System settings");
    private string SettingsSignOutHint => T("退出登录后可在首页重新登录", "You can sign back in from the home screen.");
    private string TrayLabel => T("关闭窗口时收起到托盘", "Keep running in the tray on close");
    private string HelloAction => state.Bool("hello") ?
        T("关闭 Windows Hello 登录保护", "Disable Windows Hello") : T("启用 Windows Hello 登录保护", "Enable Windows Hello");

    private (ComboBox Language, ComboBox Theme, ToggleSwitch Tray) AppearanceControls(DispatcherQueueHandler translate, ContentDialog? dialog = null)
    {
        var language = Choice(T("显示语言", "Language"), [T("跟随系统", "System"), "简体中文", "English"], DesktopStorage.GetInt("language", 0));
        var theme = Choice(T("主题", "Theme"), [T("跟随系统", "System"), T("浅色", "Light"), T("深色", "Dark")], DesktopStorage.GetInt("theme", 0));
        var tray = Switch(TrayLabel, KeepInTray);
        Identify(language, "LanguageChoice");
        Identify(theme, "ThemeChoice");
        Identify(tray, "CloseToTray");
        tray.Header = null;
        tray.Toggled += (_, _) => DesktopStorage.Set("tray", tray.IsOn ? 1 : 0);
        void Changed(object sender, SelectionChangedEventArgs args)
        {
            if (theme.SelectedIndex < 0 || language.SelectedIndex < 0) return;
            if (theme.SelectedIndex == DesktopStorage.GetInt("theme", 0) && language.SelectedIndex == DesktopStorage.GetInt("language", 0)) return;
            bool languageChanged = language.SelectedIndex != DesktopStorage.GetInt("language", 0);
            DesktopStorage.Set("theme", theme.SelectedIndex);
            DesktopStorage.Set("language", language.SelectedIndex);
            if (languageChanged) DispatcherQueue.TryEnqueue(translate);
            else
            {
                ApplyTheme();
                if (dialog != null && XamlRoot.Content is FrameworkElement root) dialog.RequestedTheme = root.RequestedTheme;
            }
        }
        language.SelectionChanged += Changed;
        theme.SelectionChanged += Changed;
        return (language, theme, tray);
    }

    private FrameworkElement AboutChirpSection(bool compact = false)
    {
        var section = Stack(Identify(Heading(T("关于 Chirp", "About Chirp"), compact ? 15 : 17), "AboutTitle"));
        if (typeof(App).Assembly.GetName().Version is { } version)
        {
            var value = $"{version.ToString(3)} ({version.Revision})";
            var caption = T("Chirp 版本", "Chirp version");
            var label = Identify(compact ? Secondary(caption) : Text(caption), "VersionLabel");
            var number = Identify(Mono(value), "AppVersion");
            number.Style = Design("ChirpSecondary");
            if (compact) number.FontFamily = label.FontFamily;
            section.Children.Add(compact ? Row(label, number) : WithActions(label, number, 250));
        }

        const string address = "https://github.com/YouZiFeiLe/Chirp";
        var title = Identify(Text(T("项目地址", "Project link"), 14, compact ? "ChirpAccent" : "ChirpBody"), "ProjectLabel");
        var link = new HyperlinkButton
        {
            NavigateUri = new Uri(address), MinHeight = 44, Padding = new Thickness(0),
            HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        Identify(link, "ProjectRepository");
        AutomationProperties.SetName(link, T("在 GitHub 上查看 Chirp", "View Chirp on GitHub"));
        ToolTipService.SetToolTip(link, address);
        if (compact)
        {
            var icon = new Image
            {
                Source = new BitmapImage(new Uri("ms-appx:///Assets/App.png")),
                Width = 44, Height = 44
            };
            AutomationProperties.SetAccessibilityView(icon, AccessibilityView.Raw);
            section.Spacing = 3;
            var projectLink = Line(title, GitHubMark(), Glyph("\uE8A7", 12));
            projectLink.ColumnSpacing = 6;
            link.Content = projectLink;
            return Inset(WithActions(Line(section, icon), link, 360));
        }
        var project = Line(new TextBlock
        {
            Text = "Chirp", FontWeight = Microsoft.UI.Text.FontWeights.SemiBold, VerticalAlignment = VerticalAlignment.Center
        }, GitHubMark());
        project.ColumnSpacing = 6;
        link.Content = WithActions(title, project, 190);
        section.Children.Add(link);
        return section;
    }

    private static FontIcon WelcomeIcon(string glyph)
    {
        var icon = Glyph(glyph, 18);
        icon.Style = Design("ChirpToolIcon");
        return icon;
    }

    private static Grid SettingLabel(FrameworkElement icon, string label, string hint = "")
    {
        var text = Stack(Text(label));
        text.Spacing = 2;
        text.VerticalAlignment = VerticalAlignment.Center;
        if (hint.Length != 0) text.Children.Add(Secondary(hint));
        var title = Line(text, icon);
        title.VerticalAlignment = VerticalAlignment.Center;
        return title;
    }

    private static Grid SettingChoice(FrameworkElement icon, ComboBox choice)
    {
        var label = (string)choice.Header;
        choice.Header = null;
        AutomationProperties.SetName(choice, label);
        choice.MinWidth = 156;
        return WithActions(SettingLabel(icon, label), choice, 284);
    }

    private Grid ProtectionSetting(FrameworkElement icon, Func<Task> change, Func<Task> lockNow, string hint = "")
    {
        var enabled = state.Bool("hello");
        var hello = Identify(ActionButton(enabled ? T("关闭", "Disable") : T("启用", "Enable"), change), "HelloProtection");
        Label(hello, HelloAction);
        hello.MinWidth = 104;
        var actions = Row(hello);
        actions.VerticalAlignment = VerticalAlignment.Center;
        if (hint.Length != 0) actions.HorizontalAlignment = HorizontalAlignment.Right;
        if (enabled)
            actions.Children.Add(Identify(ActionButton(T("立即锁定", "Lock now"), lockNow), "LockNow"));
        var label = SettingLabel(icon, T("Windows Hello 登录保护", "Windows Hello sign-in protection"), hint);
        var breakpoint = enabled ? (english ? 452 : 400) : 330;
        return WithActions(label, actions, hint.Length == 0 ? breakpoint : breakpoint + 64);
    }

    private Grid WelcomeTools(Func<Task> diagnostics, Func<Task> licenses)
    {
        Button EntryButton(string label, string glyph, Func<Task> action)
        {
            var button = ActionButton(label, action);
            button.Content = Line((FrameworkElement)button.Content, Glyph(glyph), Glyph("\uE76C", 12));
            button.HorizontalAlignment = HorizontalAlignment.Stretch;
            button.HorizontalContentAlignment = HorizontalAlignment.Stretch;
            button.MinHeight = 44;
            return button;
        }
        var logs = Identify(EntryButton(T("日志管理", "Diagnostics"), "\uE9F9", diagnostics), "Diagnostics");
        var notices = Identify(EntryButton(T("许可声明", "Licenses"), "\uE8A5", licenses), "Licenses");
        var tools = WithActions(logs, notices, 350);
        tools.ColumnDefinitions[1].Width = new GridLength(1, GridUnitType.Star);
        return tools;
    }

    private async Task WelcomeOptions()
    {
        if (accessBusy || lockedByOS || stopped || state == null || Online) return;
        DisarmLaunch();
        int owner = sessionNumber;
        int language = DesktopStorage.GetInt("language", 0), theme = DesktopStorage.GetInt("theme", 0);
        Func<Task>? selected = null;
        var choices = Stack();
        var box = Dialogs.Box(XamlRoot, T("设置", "Settings"), choices, T("完成", "Done"), minWidth: 416);
        box.Resources["ContentDialogPadding"] = new Thickness(20, 16, 20, 16);
        box.Resources["ContentDialogTitleMargin"] = new Thickness(0, 0, 0, 8);
        box.TitleTemplate = (DataTemplate)Application.Current.Resources["ChirpSettingsTitle"];
        box.CloseButtonStyle = Design("ChirpDialogPrimary");
        Task Pick(Func<Task> command)
        {
            selected = command;
            box.Hide();
            return Task.CompletedTask;
        }
        void TranslateDialog()
        {
            if (!box.IsLoaded || owner != sessionNumber || !CanShowDialog || Online) return;
            language = DesktopStorage.GetInt("language", 0);
            ApplySettingsAppearance();
            box.Language = Language;
            box.Title = T("设置", "Settings");
            box.CloseButtonText = T("完成", "Done");
            choices.Children.Clear();
            Populate();
            (Microsoft.UI.Xaml.Input.FocusManager.FindFirstFocusableElement(choices) as Control)?.Focus(FocusState.Keyboard);
        }
        void Populate()
        {
            var (languages, themes, tray) = AppearanceControls(TranslateDialog, box);
            tray.MinWidth = 0;
            var general = Stack(SettingChoice(WelcomeIcon("\uE774"), languages), SettingChoice(WelcomeIcon("\uE790"), themes),
                WithActions(SettingLabel(WelcomeIcon("\uE73F"), TrayLabel), tray, 210));
            general.Spacing = 8;
            choices.Children.Add(general);

            var accounts = Stack();
            accounts.Spacing = 8;
            if (!state.Bool("locked") && !state.Bool("corrupt") && !state.Bool("reconnecting") && !state.Bool("expired"))
                accounts.Children.Add(ProtectionSetting(WelcomeIcon("\uE72E"), () => Pick(ToggleProtection), () => Pick(() => EndSession("lock"))));
            if (CanEraseAccounts)
            {
                var erase = Identify(DestructiveButton(T("清空全部", "Clear all"), () => Pick(EraseAll)), "EraseLocal");
                Label(erase, T("清空本机所有账号", "Clear all local accounts"));
                erase.MinWidth = 104;
                accounts.Children.Add(WithActions(SettingLabel(WelcomeIcon("\uE77B"), T("本机账号", "Local accounts")), erase, 240));
            }
            if (accounts.Children.Count != 0)
            {
                choices.Children.Add(Rule());
                choices.Children.Add(accounts);
            }
            choices.Children.Add(Rule());
            choices.Children.Add(WelcomeTools(() => Pick(Diagnostics), () => Pick(Licenses)));
            choices.Children.Add(AboutChirpSection(compact: true));
        }
        Populate();
        await Dialogs.Show(box);
        RequireSession(owner);
        if (language != DesktopStorage.GetInt("language", 0) || theme != DesktopStorage.GetInt("theme", 0))
            ApplySettingsAppearance();
        if (selected != null) await AtAccess(selected);
    }

    private const double SettingArtSize = 46;

    private static Border SettingTile(string glyph, Tone tone)
    {
        var tile = Tile(glyph, tone);
        tile.Width = tile.Height = SettingArtSize;
        tile.Padding = new Thickness(0);
        tile.VerticalAlignment = VerticalAlignment.Center;
        return tile;
    }

    private static Border SettingTile(SettingsGull pose) => new()
    {
        Style = Design("ChirpInset"), CornerRadius = new CornerRadius(12), Padding = new Thickness(0),
        Width = SettingArtSize, Height = SettingArtSize, VerticalAlignment = VerticalAlignment.Center,
        Child = Illustration(pose, SettingArtSize)
    };

    private static Grid SettingSwitch(FrameworkElement icon, string label, string hint, ToggleSwitch toggle)
    {
        toggle.Header = toggle.OnContent = toggle.OffContent = null;
        toggle.MinWidth = 0;
        AutomationProperties.SetHelpText(toggle, hint);
        return Line(SettingLabel(icon, label, hint), trailing: toggle);
    }

    private Button SettingLink(FrameworkElement icon, string label, Func<Task> open, string hint = "")
    {
        var button = QuietButton(label, open);
        button.HorizontalAlignment = button.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        button.Content = Line(SettingLabel(icon, label, hint), trailing: Glyph("\uE76C", 12));
        if (hint.Length != 0) AutomationProperties.SetHelpText(button, hint);
        return button;
    }

    private static StackPanel SettingsGroup(string title, params FrameworkElement[] rows)
    {
        var heading = Heading(title, 17);
        heading.Margin = new Thickness(12, 0, 12, 4);
        var group = Stack(heading);
        group.Spacing = 0;
        foreach (var row in rows)
        {
            row.MinHeight = 60;
            if (row is Grid grid) grid.Padding = new Thickness(12, 4, 12, 4);
            if (row is Button button) button.Padding = new Thickness(11, 3, 11, 3);
            group.Children.Add(row);
        }
        return group;
    }

    private ScrollViewer SettingsView()
    {
        var (language, theme, tray) = AppearanceControls(ApplySettingsAppearance);
        var general = SettingsGroup(T("常规", "General"),
            SettingChoice(SettingTile("\uE774", Tone.Blue), language),
            SettingChoice(SettingTile("\uE790", Tone.Iris), theme),
            Identify(SettingLink(SettingTile(SettingsGull.Microphone), T("声音与麦克风", "Sound and microphone"), AudioOptions,
                T("切换设备、试听麦克风、调整提示音", "Choose devices, test your mic and adjust alerts")), "OpenAudio"));

        var signIn = SettingsGroup(T("窗口与登录", "Window and sign-in"),
            SettingSwitch(SettingTile("\uE73F", Tone.Mint), TrayLabel,
                T("保留通话并将麦克风静音", "Stay in the call with your mic muted"), tray),
            SettingSwitch(SettingTile("\uE77B", Tone.Amber), LaunchLabel,
                T("账号已在其他设备登录时跳过", "Skip if signed in on another device"), LaunchOption()),
            ProtectionSetting(SettingTile(SettingsGull.Key), ToggleProtection, () => EndSession("lock"), state.Bool("hello")
                ? T("退出登录或锁屏时锁定本机所有账号", "Lock all saved accounts on sign-out or screen lock")
                : T("为本机所有账号增加身份验证", "Require verification for all saved accounts")));

        var tools = SettingsGroup(T("存储与支持", "Storage and support"),
            Identify(SettingLink(SettingTile(SettingsGull.Folder), T("附件缓存", "Attachment cache"), CacheOptions,
                T("离开房间时自动清除", "Cleared when you leave the room")), "SettingsCache"),
            Identify(SettingLink(SettingTile(SettingsGull.Journal), T("日志管理", "Diagnostics"), Diagnostics,
                T("默认关闭，可导出或清除日志", "Logging is off by default. Export or clear logs here.")), "Diagnostics"),
            Identify(SettingLink(SettingTile("\uE8A5", Tone.Rose), T("许可声明", "Licenses"), Licenses), "Licenses"));

        var signOut = Identify(ActionButton(T("退出登录", "Sign out"), ConfirmLogout, glyph: "\uE8A7"), "SettingsSignOut");
        signOut.HorizontalAlignment = HorizontalAlignment.Right;
        var footer = WithActions(Secondary(SettingsSignOutHint), signOut, english ? 410 : 300);
        footer.Margin = new Thickness(12, 4, 12, 0);
        return Article(Heading(SystemSettingsTitle, 30),
            Card(general, Rule(), signIn, Rule(), tools, AboutChirpSection(compact: true), footer));
    }
    private async Task Diagnostics()
    {
        protocol?.Notify("logs", new { action = "logSettings" });
        var owner = sessionNumber;
        var info = await Rpc("logs", new { action = "get" });
        var toggle = Identify(Switch(T("记录客户端日志", "Record client logs"), info.Bool("enabled")), "LogRecording");
        var note = Secondary(T("适用于本机所有账号。保留最近 24 小时的操作、结果和耗时，不记录消息、音频或密钥。关闭后已有记录仍会按期清理。",
            "Applies to every local account. Keeps 24 hours of actions, outcomes and timings. Excludes messages, audio and keys. Existing entries expire after logging is turned off."));
        var warning = Text(T("导出的 .chirplog 是未加密的 SQLite 文件，时间和操作组合可能识别使用者。请私下分享必要的记录。", "An exported .chirplog is an unencrypted SQLite file. Timings and activity may identify you. Share only the entries you need, privately."));
        toggle.Header = null;
        var diagnosticsLabel = Heading(T("记录客户端日志", "Record client logs"), 16);
        var box = Dialogs.Box(XamlRoot, T("日志管理", "Diagnostics"), Stack(Line(diagnosticsLabel, DocumentIcon(false), toggle), note,
            Inset(Line(warning, Tile("\uE7BA", Tone.Amber)))),
            T("完成", "Done"), T("导出到文件夹", "Export…"), false);
        box.SecondaryButtonText = T("清除日志", "Clear logs");
        box.SecondaryButtonStyle = Design("ChirpDialogDestructive");
        bool busy = false;
        toggle.Toggled += async (_, _) =>
        {
            if (busy) return;
            busy = true;
            toggle.IsEnabled = box.IsPrimaryButtonEnabled = box.IsSecondaryButtonEnabled = false;
            try
            {
                await Run(async () => info = await Rpc("logs", new { action = "set", enabled = toggle.IsOn }));
                toggle.IsOn = info.Bool("enabled");
            }
            finally
            {
                toggle.IsEnabled = box.IsPrimaryButtonEnabled = box.IsSecondaryButtonEnabled = true;
                busy = false;
            }
        };
        var result = await Dialogs.Show(box);
        RequireSession(owner);
        if (result == ContentDialogResult.Primary)
        {
            if (await Dialogs.Folder(Owner) is not { } path) return;
            RequireSession(owner);
            var exported = await Rpc("logs", new { action = "export", path });
            Notice(T($"已导出 {exported.Str("name")}", $"Exported {exported.Str("name")}"), InfoBarSeverity.Success);
        }
        else if (result == ContentDialogResult.Secondary && await Ask(T("清除本机日志？", "Clear local logs?"),
            Text(T("删除本机所有账号的应用内日志。记录开关与已导出文件不变。", "Clear in-app logs for all local accounts. Logging preference and exported files stay unchanged.")), T("清除", "Clear"), danger: true))
        {
            await Rpc("logs", new { action = "clear" });
            Notice(T("已清除日志", "Logs cleared"), InfoBarSeverity.Success);
        }
    }
    private async Task Licenses()
    {
        var owner = sessionNumber;
        string[] names = ["Rust", "Go", "DotNet", "RNNoise"];
        var chooser = Choice(T("组件", "Components"), ["Rust · OpenMLS", "Go · LiveKit", ".NET · WinUI", "RNNoise"], 0);
        var text = Mono("");
        var previous = Identify(new Button { Content = T("上一页", "Previous"), Style = Design("ChirpButton") }, "LicensePrevious");
        var next = Identify(new Button { Content = T("下一页", "Next"), Style = Design("ChirpButton") }, "LicenseNext");
        var count = Text("", 14, "ChirpAccent");
        count.HorizontalAlignment = HorizontalAlignment.Center;
        var panel = Stack(chooser, Line(count, previous, next), Inset(text));
        int index = 0, ticket = 0;
        var pages = new List<string>();
        void Display()
        {
            previous.IsEnabled = index > 0;
            next.IsEnabled = index + 1 < pages.Count;
            count.Text = pages.Count == 0 ? "" : $"{index + 1} / {pages.Count}";
            text.Text = pages.Count == 0 ? "" : pages[index];
        }
        async Task Load()
        {
            if (chooser.SelectedIndex < 0) return;
            int version = ++ticket;
            var path = Path.Combine(AppContext.BaseDirectory, "Licenses", names[chooser.SelectedIndex] + ".txt");
            var all = await File.ReadAllTextAsync(path);
            RequireSession(owner);
            if (version != ticket) return;
            pages.Clear();
            for (int start = 0; start < all.Length;)
            {
                int end = Math.Min(start + 3200, all.Length);
                if (end < all.Length)
                {
                    int newline = all.LastIndexOf('\n', end - 1, end - start);
                    if (newline >= start) end = newline + 1;
                    else if (char.IsHighSurrogate(all[end - 1])) end--;
                }
                pages.Add(all[start..end]);
                start = end;
            }
            index = 0;
            Display();
        }
        previous.Click += (_, _) => { if (index > 0) index--; Display(); };
        next.Click += (_, _) => { if (index + 1 < pages.Count) index++; Display(); };
        chooser.SelectionChanged += async (_, _) => await Run(Load);
        await Load();
        await Read(T("开放源代码许可", "Open source licenses"), panel);
    }
}
