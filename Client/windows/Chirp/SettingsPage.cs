using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Automation;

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
        var draft = SiteCodeEditor?.Text;
        ApplyAppearance();
        if (draft is { Length: > 0 } && SiteCodeEditor is { } editor)
        {
            editor.Text = draft;
            editor.SelectionStart = draft.Length;
        }
        ResumeCallback();
    }

    private static Grid ThemePicker(ComboBox choice)
    {
        var options = (string[])choice.ItemsSource;
        var previews = new Grid { ColumnSpacing = 8 };
        var panel = Identify(Stack(Text((string)choice.Header), previews), "ThemeOptions");
        panel.Spacing = 6;
        Coast[] scenes = [Coast.Tide, Coast.Beacon, Coast.Moon];
        string[] ids = ["SystemTheme", "LightTheme", "DarkTheme"];
        for (var i = 0; i < options.Length; i++)
        {
            var index = i;
            var name = options[i];
            var radio = Identify(new RadioButton
            {
                Content = Line(Text(name, 14), Thumbnail(scenes[i], 32)),
                Padding = new Thickness(9, 0, 0, 0), VerticalAlignment = VerticalAlignment.Center,
                IsChecked = choice.SelectedIndex == i, HorizontalAlignment = HorizontalAlignment.Stretch,
                HorizontalContentAlignment = HorizontalAlignment.Left, MinWidth = 0
            }, ids[i]);
            AutomationProperties.SetName(radio, name);
            radio.Checked += (_, _) => choice.SelectedIndex = index;
            choice.SelectionChanged += (_, _) => radio.IsChecked = choice.SelectedIndex == index;
            previews.ColumnDefinitions.Add(new ColumnDefinition());
            Grid.SetColumn(radio, i);
            previews.Children.Add(radio);
        }
        var view = new Grid { Children = { choice, panel } };
        view.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Width < 450 * systemUI.TextScaleFactor;
            panel.Visibility = Visible(!compact);
            choice.Visibility = Visible(compact);
        };
        return view;
    }

    private StackPanel Appearance(bool applyImmediately)
    {
        var language = Choice(T("显示语言", "Language"), [T("跟随系统", "System"), "简体中文", "English"], DesktopStorage.GetInt("language", 0));
        var theme = Choice(T("主题", "Theme"), [T("跟随系统", "System"), T("浅色", "Light"), T("深色", "Dark")], DesktopStorage.GetInt("theme", 0));
        var tray = Switch(T("关闭窗口时收起到托盘", "Keep running in the tray on close"), KeepInTray);
        Identify(language, "LanguageChoice");
        Identify(theme, "ThemeChoice");
        Identify(tray, "CloseToTray");
        tray.Toggled += (_, _) => DesktopStorage.Set("tray", tray.IsOn ? 1 : 0);
        void Changed(object sender, SelectionChangedEventArgs args)
        {
            if (theme.SelectedIndex < 0 || language.SelectedIndex < 0) return;
            if (theme.SelectedIndex == DesktopStorage.GetInt("theme", 0) && language.SelectedIndex == DesktopStorage.GetInt("language", 0)) return;
            bool translate = language.SelectedIndex != DesktopStorage.GetInt("language", 0);
            DesktopStorage.Set("theme", theme.SelectedIndex);
            DesktopStorage.Set("language", language.SelectedIndex);
            if (applyImmediately)
            {
                if (translate) DispatcherQueue.TryEnqueue(ApplySettingsAppearance);
                else ApplyTheme();
            }
        }
        language.SelectionChanged += Changed;
        theme.SelectionChanged += Changed;
        var choices = new Grid { ColumnSpacing = 20 };
        choices.ColumnDefinitions.Add(new ColumnDefinition());
        var second = new ColumnDefinition();
        choices.ColumnDefinitions.Add(second);
        FrameworkElement themePicker = applyImmediately ? ThemePicker(theme) : theme;
        Grid.SetColumn(themePicker, 1);
        choices.Children.Add(language);
        choices.Children.Add(themePicker);
        if (applyImmediately) choices.SizeChanged += (_, args) =>
            second.Width = new GridLength(args.NewSize.Width >= 720 ? 1.8 : 1, GridUnitType.Star);
        tray.Header = null;
        var close = Caption(T("关闭窗口时收起到托盘", "Keep running in the tray on close"),
            T("收起时静音并保留通话，可从托盘重新打开或退出。", "Hiding mutes your mic and keeps the call. Open or exit Chirp from the tray."), 14);
        return Stack(choices, Rule(), Line(close, trailing: tray));
    }
    private Button HelloButton(Func<Task> action) => Identify(ActionButton(state.Bool("hello") ?
        T("关闭 Windows Hello 登录保护", "Disable Windows Hello") : T("启用 Windows Hello 登录保护", "Enable Windows Hello"), action, glyph: "\uE72E"), "HelloProtection");
    private static string VersionText()
    {
        var version = typeof(App).Assembly.GetName().Version;
        return version == null ? "Chirp  ·  V6" : $"Chirp  {version.Major}.{version.Minor}.{version.Build}  ({version.Revision})  ·  V6";
    }

    private HyperlinkButton RepositoryLink()
    {
        const string address = "https://github.com/YouZiFeiLe/Chirp";
        var title = T("项目地址", "Project URL");
        var link = new HyperlinkButton
        {
            NavigateUri = new Uri(address),
            Content = Line(Text(title), Glyph("\uE8A7")),
            HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        Microsoft.UI.Xaml.Automation.AutomationProperties.SetName(link, title);
        ToolTipService.SetToolTip(link, address);
        return Identify(link, "ProjectRepository");
    }

    private async Task WelcomeOptions()
    {
        if (accessBusy || lockedByOS || stopped || state == null || Online) return;
        DisarmLaunch();
        int owner = sessionNumber;
        int language = DesktopStorage.GetInt("language", 0), theme = DesktopStorage.GetInt("theme", 0);
        Func<Task>? selected = null;
        var choices = Stack(Appearance(false));
        var box = Dialogs.Box(XamlRoot, T("设置", "Settings"), choices, T("完成", "Done"));
        Task Pick(Func<Task> command)
        {
            selected = command;
            box.Hide();
            return Task.CompletedTask;
        }
        if (!state.Bool("locked") && !state.Bool("corrupt") && !state.Bool("reconnecting") && !state.Bool("expired"))
        {
            choices.Children.Add(HelloButton(() => Pick(ToggleProtection)));
            if (state.Bool("hello"))
                choices.Children.Add(ActionButton(T("立即锁定", "Lock now"), () => Pick(() => EndSession("lock"))));
        }
        choices.Children.Add(Rule());
        choices.Children.Add(Row(Identify(ActionButton(T("日志管理", "Diagnostics"), () => Pick(Diagnostics), glyph: "\uE9F9"), "Diagnostics"),
            Identify(ActionButton(T("许可声明", "Licenses"), () => Pick(Licenses), glyph: "\uE8A5"), "Licenses")));
        if (CanEraseAccounts)
            choices.Children.Add(Identify(DestructiveButton(T("清空本机所有账号", "Clear all local accounts"), () => Pick(EraseAll), "\uE74D"), "EraseLocal"));
        choices.Children.Add(Line(Secondary(VersionText()), trailing: RepositoryLink()));
        await Dialogs.Show(box);
        RequireSession(owner);
        if (language != DesktopStorage.GetInt("language", 0) || theme != DesktopStorage.GetInt("theme", 0))
            ApplySettingsAppearance();
        if (selected != null) await AtAccess(selected);
    }
    private ScrollViewer SettingsView()
    {
        var protection = state.Bool("hello") ?
            T("所有站点的身份都受 Windows Hello 保护。注销或 Windows 锁屏时会重新上锁。", "Windows Hello protects your saved identities. Signing out or locking Windows locks them again.") :
            T("本机身份使用当前 Windows 用户的数据保护。可额外启用 Windows Hello。", "Saved identities use Windows user data protection. Add Windows Hello for another check.");
        var actions = Row(HelloButton(ToggleProtection), Identify(ActionButton(T("退出登录", "Sign out"), ConfirmLogout, glyph: "\uE8A7"), "SettingsSignOut"));
        if (state.Bool("hello")) actions.Children.Add(ActionButton(T("立即锁定", "Lock now"), () => EndSession("lock")));
        var launchToggle = LaunchOption();
        launchToggle.Header = null;
        var keys = Stack();
        void Key(string shortcut, string description)
        {
            var caps = Row();
            foreach (var key in shortcut.Split(" + ", StringSplitOptions.None))
            {
                var cap = new Border
                {
                    Style = Design("ChirpPanel"), CornerRadius = new CornerRadius(6),
                    BorderThickness = new Thickness(1, 1, 1, 2), Padding = new Thickness(9, 4, 9, 4),
                    Child = Text(key, 13, "ChirpHeading")
                };
                caps.Children.Add(cap);
            }
            keys.Children.Add(WithActions(Text(description), caps, 400));
        }
        Key("Ctrl + 1 / 2 / 3 / 4", T("房间、当前通话、好友、我的账号", "Rooms, call, friends, my account"));
        Key("Ctrl + ,", T("打开设置", "Open settings"));
        Key("Ctrl + F", T("搜索", "Find"));
        Key("Ctrl + Alt + I", T("房间详情", "Room details"));
        Key("Ctrl + Enter", T("静音加入或切换房间", "Join muted or switch rooms"));
        Key("Ctrl + Shift + M / D", T("麦克风、收听", "Microphone, listening"));
        Key("Ctrl + Shift + B / C", T("展开或收起聊天、写消息", "Toggle chat, write message"));
        Key("Ctrl + Shift + L", T("离开房间", "Leave room"));
        var shortcutLabel = T("键盘快捷键", "Keyboard shortcuts");
        var shortcuts = Identify(RecordDetails(shortcutLabel, Line(Heading(shortcutLabel, 16), Tile("\uE765", Tone.Iris)), keys, false), "KeyboardShortcuts");
        var sound = Line(Caption(T("声音与麦克风", "Sound and microphone"),
            T("选择设备、调节语音激活和提示音，或试听麦克风。", "Choose devices, adjust voice activation and cues or test the mic."), 19), Illustration(Gull.Music, 84));
        var audioButton = Identify(ActionButton(T("调整声音", "Sound settings"), AudioOptions, true, "\uE9E9"), "OpenAudio");
        audioButton.MinHeight = 44;
        var storage = Line(Caption(T("存储与诊断", "Storage and diagnostics"),
            T("离房时清除附件缓存。日志默认关闭，可单独导出或清除。", "Room files are cleared on leave. Logging is off by default. Export or clear logs separately.")),
            Tile("\uE838", Tone.Amber));
        var tools = Row(Identify(ActionButton(T("附件缓存", "Attachment cache"), CacheOptions, glyph: "\uE8B7"), "SettingsCache"),
            Identify(ActionButton(T("日志管理", "Diagnostics"), Diagnostics, glyph: "\uE9F9"), "Diagnostics"));
        tools.VerticalAlignment = VerticalAlignment.Center;
        return Article(Heading(T("设置", "Settings"), 30),
            Card(WithActions(sound, audioButton, english ? 590 : 495)),
            Card(Line(Heading(T("外观与窗口", "Appearance and window"), 17), Tile("\uE790", Tone.Iris)), Appearance(true)),
            Card(Line(Caption(T("登录保护", "Sign-in protection"), protection, 17), Tile("\uE72E", Tone.Mint)), actions, Rule(),
                Line(Caption(LaunchLabel, LaunchHint, 14), trailing: launchToggle)),
            Card(WithActions(storage, tools, english ? 770 : 640)),
            shortcuts,
            Card(Line(Caption(T("本机身份", "Local identities"),
                T("退出登录后，可在登录页的「设置」中清空所有站点的本机账号。日志和已导出的文件会保留。",
                    "Sign out, then open Settings on the sign-in screen to clear local accounts for all sites. Logs and exported files are kept.")), Tile("\uE77B"))),
            Card(Line(Heading(VersionText(), 16), Thumbnail(Coast.Tide, 42), RepositoryLink()),
                Row(Identify(ActionButton(T("许可声明", "Licenses"), Licenses, glyph: "\uE8A5"), "Licenses"),
                    Identify(ActionButton(T("退出 Chirp", "Exit Chirp"), App.Quit, glyph: "\uE7E8"), "ExitApp"))));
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
