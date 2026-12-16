using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Documents;
using Microsoft.UI.Xaml.Media;
using Windows.ApplicationModel.DataTransfer;
using Windows.Foundation;
using Windows.System;

namespace Chirp;

public sealed partial class MainPage
{
    private static readonly Windows.UI.ViewManagement.UISettings systemUI = new();
    private static Style Design(string key) => (Style)Application.Current.Resources[key];
    private static Visibility Visible(bool on) => on ? Visibility.Visible : Visibility.Collapsed;
    private static TElement Identify<TElement>(TElement element, string id) where TElement : FrameworkElement
    {
        AutomationProperties.SetAutomationId(element, id);
        return element;
    }
    private static void Label(FrameworkElement control, string name)
    {
        AutomationProperties.SetName(control, name);
        ToolTipService.SetToolTip(control, name);
    }

    private static TextBlock Text(string value, double size = 14, string style = "ChirpBody") => new()
    {
        Style = Design(style), Text = value, FontSize = size, VerticalAlignment = VerticalAlignment.Center
    };
    private static TextBlock Secondary(string value, double size = 13) => Text(value, size, "ChirpSecondary");
    private static TextBlock Heading(string value, double size = 20)
    {
        var result = Text(value, size, "ChirpHeading");
        AutomationProperties.SetHeadingLevel(result, size >= 26 ? AutomationHeadingLevel.Level1 : AutomationHeadingLevel.Level2);
        return result;
    }
    private static TextBlock Mono(string value)
    {
        var text = Text(value, 13);
        text.FontFamily = new FontFamily("Consolas");
        text.FlowDirection = FlowDirection.LeftToRight;
        text.IsTextSelectionEnabled = true;
        return text;
    }
    private static FontIcon Glyph(string glyph, double size = 16)
    {
        var icon = new FontIcon { Glyph = glyph, FontSize = size };
        AutomationProperties.SetAccessibilityView(icon, AccessibilityView.Raw);
        return icon;
    }
    private static Image DocumentIcon(bool backup)
    {
        var image = new Image
        {
            Source = new Microsoft.UI.Xaml.Media.Imaging.BitmapImage(new Uri(backup
                ? "ms-appx:///Assets/ChirpKey.png" : "ms-appx:///Assets/ChirpLog.png")),
            Width = 48, Height = 48, Stretch = Stretch.Uniform
        };
        AutomationProperties.SetAccessibilityView(image, AccessibilityView.Raw);
        return image;
    }
    private static StackPanel Stack(params UIElement[] children)
    {
        var panel = new StackPanel { Spacing = 12 };
        foreach (var item in children) panel.Children.Add(item);
        return panel;
    }
    private static StackPanel Caption(string title, string description, int size = 16)
    {
        var panel = Stack(Heading(title, size));
        if (description.Length != 0) panel.Children.Add(Secondary(description));
        panel.Spacing = 4;
        panel.VerticalAlignment = VerticalAlignment.Center;
        return panel;
    }
    private static ActionWrapPanel Row(params UIElement[] children)
    {
        var panel = new ActionWrapPanel();
        foreach (var item in children) panel.Children.Add(item);
        return panel;
    }
    private static Grid Line(FrameworkElement content, FrameworkElement? leading = null, FrameworkElement? trailing = null)
    {
        var grid = new Grid { ColumnSpacing = 12 };
        if (leading is not null)
        {
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            grid.Children.Add(leading);
        }
        Grid.SetColumn(content, grid.ColumnDefinitions.Count);
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = new GridLength(1, GridUnitType.Star) });
        grid.Children.Add(content);
        if (trailing is not null)
        {
            Grid.SetColumn(trailing, grid.ColumnDefinitions.Count);
            grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
            grid.Children.Add(trailing);
        }
        return grid;
    }
    // Stack the actions below their label before localized text or long names
    // have to compete with an auto-sized button column.
    private static Grid WithActions(FrameworkElement label, FrameworkElement actions, double breakpoint)
    {
        var grid = ActionGrid(label, actions);
        grid.SizeChanged += (_, args) =>
            ArrangeActions(grid, label, actions, args.NewSize.Width < breakpoint * systemUI.TextScaleFactor);
        return grid;
    }
    private static Grid ActionGrid(FrameworkElement label, FrameworkElement actions)
    {
        var grid = Line(label, trailing: actions);
        grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        return grid;
    }
    private static void ArrangeActions(Grid grid, FrameworkElement label, FrameworkElement actions, bool wrap)
    {
        Grid.SetColumnSpan(label, wrap ? 2 : 1);
        Grid.SetColumn(actions, wrap ? 0 : 1);
        Grid.SetColumnSpan(actions, wrap ? 2 : 1);
        Grid.SetRow(actions, wrap ? 1 : 0);
        grid.RowSpacing = wrap ? 10 : 0;
    }
    private static SelectorBar Tabs(string id, string name)
    {
        var tabs = Identify(new SelectorBar { VerticalAlignment = VerticalAlignment.Center }, id);
        AutomationProperties.SetName(tabs, name);
        tabs.PreviewKeyDown += (_, args) =>
        {
            var current = tabs.Items.FirstOrDefault(item => item.FocusState != FocusState.Unfocused) ?? tabs.SelectedItem;
            if (current == null) return;
            var index = tabs.Items.IndexOf(current);
            int next = args.Key switch
            {
                VirtualKey.Left => index - 1,
                VirtualKey.Right => index + 1,
                VirtualKey.Home => 0,
                VirtualKey.End => tabs.Items.Count - 1,
                _ => index
            };
            if (next == index || next < 0 || next >= tabs.Items.Count) return;
            args.Handled = true;
            var item = tabs.Items[next];
            tabs.SelectedItem = item;
            item.Focus(FocusState.Keyboard);
        };
        return tabs;
    }

    // The ComboBox tracks the selected category even when the tabs are visible.
    private static Grid DirectoryPage(FrameworkElement heading, ComboBox choices, TextBox query, ListView list, double breakpoint)
    {
        var id = AutomationProperties.GetAutomationId(choices);
        var tabs = Tabs(id + "Tabs", AutomationProperties.GetName(choices));
        foreach (var name in (string[])choices.ItemsSource)
            tabs.Items.Add(Identify(new SelectorBarItem { Text = name }, id + "Tab" + tabs.Items.Count));
        tabs.SelectedItem = tabs.Items[choices.SelectedIndex];
        tabs.SelectionChanged += (_, _) =>
        {
            if (tabs.SelectedItem is { } item) choices.SelectedIndex = tabs.Items.IndexOf(item);
        };
        choices.SelectionChanged += (_, _) =>
        {
            if (choices.SelectedIndex >= 0) tabs.SelectedItem = tabs.Items[choices.SelectedIndex];
        };
        var selector = new Grid { Children = { choices, tabs } };
        tabs.Visibility = Visibility.Collapsed;
        var search = SearchField(query);
        var layout = Line(search, selector);
        layout.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        layout.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        // Keep search outside the ListView. Rebuilding the results while a
        // ListView header has focus can interrupt typing in the middle of a word.
        var toolbar = Stack(heading, layout);
        var page = CanvasPage(Split(toolbar, list));
        page.MaxWidth = 1100;
        void Fit()
        {
            var width = layout.ActualWidth;
            var tight = page.ActualHeight < 280 * systemUI.TextScaleFactor;
            var wide = width >= breakpoint * systemUI.TextScaleFactor;
            var stack = !tight && width < 350 * systemUI.TextScaleFactor;
            toolbar.Spacing = page.ActualHeight < 470 ? 8 : 18;
            var move = (wide ? (Control)choices : tabs).FocusState == FocusState.Keyboard;
            choices.Visibility = Visible(!wide);
            tabs.Visibility = Visible(wide);
            choices.MaxWidth = stack || query.Visibility == Visibility.Collapsed ? width : width * (tight ? .56 : .48);
            Grid.SetColumnSpan(selector, stack ? 2 : 1);
            Grid.SetColumn(search, stack ? 0 : 1);
            Grid.SetColumnSpan(search, stack ? 2 : 1);
            Grid.SetRow(search, stack ? 1 : 0);
            search.Margin = new Thickness(0, stack ? 8 : 0, 0, 0);
            if (move) (wide ? (Control)tabs : choices).Focus(FocusState.Keyboard);
        }
        page.SizeChanged += (_, _) => Fit();
        layout.SizeChanged += (_, _) => Fit();
        return page;
    }

    private static Expander Disclosure(FrameworkElement header, FrameworkElement content, string label)
    {
        var item = new Expander
        {
            Header = header, Content = content, HorizontalAlignment = HorizontalAlignment.Stretch,
            HorizontalContentAlignment = HorizontalAlignment.Stretch, CornerRadius = new CornerRadius(14)
        };
        AutomationProperties.SetName(item, label);
        return item;
    }

    private static Grid Split(FrameworkElement header, FrameworkElement body, FrameworkElement? footer = null)
    {
        var grid = new Grid { RowSpacing = 12 };
        grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        grid.RowDefinitions.Add(new RowDefinition { Height = new GridLength(1, GridUnitType.Star) });
        grid.Children.Add(header);
        Grid.SetRow(body, 1);
        grid.Children.Add(body);
        if (footer is not null)
        {
            grid.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            Grid.SetRow(footer, 2);
            grid.Children.Add(footer);
        }
        return grid;
    }
    private static ScrollViewer Scroll(FrameworkElement content) => new()
    {
        Content = content, HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
        VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalContentAlignment = HorizontalAlignment.Stretch
    };
    private static ScrollViewer Article(params UIElement[] children)
    {
        var layout = Stack(children);
        layout.Spacing = 18;
        layout.MaxWidth = 1040;
        layout.Padding = new Thickness(28, 24, 28, 36);
        layout.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Width < 660;
            layout.Padding = compact ? new Thickness(16, 14, 16, 24) : new Thickness(28, 24, 28, 36);
            layout.Spacing = compact ? 14 : 18;
        };
        // Keep the extent equal to the viewport. A MaxWidth directly on a
        // ScrollViewer's child can offset the entire form and clip its actions.
        return Scroll(new Grid { Children = { layout } });
    }
    private static Border Card(params UIElement[] children) => new() { Style = Design("ChirpCard"), Child = Stack(children) };
    private enum Tone { Blue, Mint, Amber, Iris, Rose }

    private static Border Pill(string text, Tone tone = Tone.Blue) => new()
    {
        Style = Design(tone == Tone.Blue ? "ChirpPill" : $"Chirp{tone}Tile"),
        Child = Text(text, 12, tone == Tone.Blue ? "ChirpAccent" : $"Chirp{tone}Text")
    };
    private static Border Tile(string glyph, Tone tone = Tone.Blue)
    {
        var icon = Glyph(glyph, 19);
        icon.Style = Design(tone == Tone.Blue ? "ChirpToolIcon" : $"Chirp{tone}Icon");
        return new Border
        {
            Style = Design(tone == Tone.Blue ? "ChirpPill" : $"Chirp{tone}Tile"),
            Child = icon, Padding = new Thickness(11), CornerRadius = new CornerRadius(12)
        };
    }
    private static Border Rule() => new() { Style = Design("ChirpRule") };
    private static Border Inset(params UIElement[] children) => new() { Style = Design("ChirpInset"), Child = Stack(children) };
    private static Grid Divider(string label)
    {
        var grid = new Grid { ColumnSpacing = 14 };
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        grid.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        grid.ColumnDefinitions.Add(new ColumnDefinition());
        var text = Secondary(label);
        var right = Rule();
        Grid.SetColumn(text, 1);
        Grid.SetColumn(right, 2);
        grid.Children.Add(Rule());
        grid.Children.Add(text);
        grid.Children.Add(right);
        return grid;
    }
    private static StackPanel EmptyState(Gull pose, string title, string detail, Button? action = null)
    {
        var name = Heading(title, 18);
        var hint = Secondary(detail, 14);
        name.TextAlignment = hint.TextAlignment = TextAlignment.Center;
        var art = new Viewbox { Child = Illustration(pose, 122), Width = 122, Height = 122 };
        var block = Stack(art, name, hint);
        block.MaxWidth = 360;
        block.Margin = new Thickness(16, 22, 16, 24);
        if (action != null)
        {
            action.HorizontalAlignment = HorizontalAlignment.Center;
            action.Margin = new Thickness(0, 6, 0, 0);
            block.Children.Add(action);
        }
        FitToViewport(block, height =>
        {
            var compact = height < 288;
            art.Width = art.Height = compact ? 78 : 122;
            block.Margin = compact ? new Thickness(12, 8, 12, 10) : new Thickness(16, 22, 16, 24);
            block.Spacing = compact ? 7 : 12;
        });
        return block;
    }
    private static Border Field(string label, string value) => Card(Secondary(label), Mono(value));
    private static Border Blank(string glyph, string title, string detail) => Card(Line(Caption(title, detail), Tile(glyph)));
    private static string Short(string value, int length = 12) => value.Length <= length ? value : value[..length] + "…";
    private static string MemberName(JsonNode? person) => person.Str("label") is { Length: > 0 } label ? label :
        person.Str("name") is { Length: > 0 } n ? n : Short(person.Str("account"));
    private static string Bytes(long n) => n >= 1 << 20 ? $"{n / 1048576d:0.##} MiB" : n >= 1024 ? $"{n / 1024d:0.##} KiB" : $"{n} B";
    private static ScrollViewer? FindScroll(DependencyObject root)
    {
        if (root is ScrollViewer scroll) return scroll;
        for (int i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
            if (FindScroll(VisualTreeHelper.GetChild(root, i)) is { } found) return found;
        return null;
    }
    private static ListView ListBoxView(string label)
    {
        var view = new ListView
        {
            SelectionMode = ListViewSelectionMode.None, IsItemClickEnabled = false,
            IsSwipeEnabled = false, ItemContainerStyle = Design("ChirpListItem")
        };
        AutomationProperties.SetName(view, label);
        return view;
    }
    private Button ActionButton(string label, Func<Task> action, bool primary = false, string? glyph = null)
    {
        var b = new Button
        {
            VerticalAlignment = VerticalAlignment.Center,
            Style = Design(primary ? "ChirpPrimary" : "ChirpButton")
        };
        var caption = new TextBlock { Text = label, TextWrapping = TextWrapping.Wrap, VerticalAlignment = VerticalAlignment.Center };
        if (glyph is null) b.Content = caption;
        else
        {
            var pair = Line(caption, Glyph(glyph));
            pair.ColumnSpacing = 8;
            b.Content = pair;
        }
        AutomationProperties.SetName(b, label);
        // Validation, leases and microphone state own IsEnabled. A completion
        // must never re-enable a command disabled while the action was running.
        bool executing = false;
        b.Click += async (_, _) =>
        {
            if (executing) return;
            executing = true;
            try { await Run(action); }
            finally { executing = false; }
        };
        return b;
    }
    private Button QuietButton(string label, Func<Task> action, string? glyph = null)
    {
        var button = ActionButton(label, action, glyph: glyph);
        button.Style = Design("ChirpQuietButton");
        return button;
    }
    private Button DestructiveButton(string label, Func<Task> action, string? glyph = null)
    {
        var button = ActionButton(label, action, glyph: glyph);
        button.Style = Design("ChirpDestructiveButton");
        return button;
    }
    private Button Tool(string glyph, string label, Func<Task> action) => Tool(Glyph(glyph), label, action);
    private Button Tool(FrameworkElement icon, string label, Func<Task> action)
    {
        var button = ActionButton(label, action);
        button.Content = icon;
        button.Style = Design("ChirpTool");
        Label(button, label);
        return button;
    }
    private static void Copy(string text)
    {
        var data = new DataPackage();
        data.SetText(text);
        try
        {
            if (!Clipboard.SetContentWithOptions(data, new ClipboardContentOptions { IsAllowedInHistory = false, IsRoamable = false }))
                throw new IOException("CLIPBOARD_UNAVAILABLE");
        }
        catch (Exception e) when (e is System.Runtime.InteropServices.COMException or UnauthorizedAccessException)
        { throw new IOException("CLIPBOARD_UNAVAILABLE", e); }
    }
    private Button CopyButton(string value) => Tool("\uE8C8", T("复制", "Copy"), () =>
    {
        Copy(value);
        Notice(T("已复制到剪贴板", "Copied to clipboard"), InfoBarSeverity.Success);
        return Task.CompletedTask;
    });
    private Border CodeField(string title, string value, bool centerContent = false)
    {
        var copy = CopyButton(value);
        Label(copy, T($"复制{title}", $"Copy {title}"));
        var code = Mono(value);
        var caption = Text(title, 13, "ChirpHeading");
        var field = new Grid { ColumnSpacing = 10 };
        field.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        field.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        var titleColumn = new ColumnDefinition { Width = new GridLength(0) };
        field.ColumnDefinitions.Add(titleColumn);
        field.ColumnDefinitions.Add(new ColumnDefinition());
        field.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        field.Children.Add(caption);
        field.Children.Add(code);
        field.Children.Add(copy);
        Grid.SetColumnSpan(caption, 2);
        Grid.SetColumn(copy, 2);
        Grid.SetRow(code, 1);
        Grid.SetColumnSpan(code, 3);
        var grouped = value.Length is 32 or 64 or 96 && value.All(char.IsAsciiHexDigit);
        if (grouped)
        {
            // Separate each eight-digit group with tracking. No whitespace is
            // inserted, so selecting text and the copy button agree exactly.
            code.Inlines.Clear();
            for (var i = 0; i < value.Length; i += 8)
            {
                code.Inlines.Add(new Run { Text = value.Substring(i, 7) });
                code.Inlines.Add(new Run { Text = value.Substring(i + 7, 1), CharacterSpacing = 400 });
            }
            code.HorizontalAlignment = HorizontalAlignment.Left;
            code.MaxWidth = 254;
        }
        // Measure the whole available width so a centered field can grow back to more groups per line.
        var container = field;
        if (centerContent)
        {
            field.HorizontalAlignment = HorizontalAlignment.Center;
            container = new Grid { Children = { field } };
        }
        container.SizeChanged += (_, args) =>
        {
            var width = args.NewSize.Width;
            double scale = systemUI.TextScaleFactor;
            var inline = width >= 530 * scale;
            titleColumn.Width = new GridLength(inline ? 144 * scale : 0);
            Grid.SetColumnSpan(caption, inline ? 1 : 2);
            Grid.SetColumn(code, inline ? 1 : 0);
            Grid.SetColumnSpan(code, inline ? 1 : 3);
            Grid.SetRow(code, inline ? 0 : 1);
            if (!grouped) return;
            var groupWidth = 63.5 * scale;
            var available = width - (inline ? 144 * scale + 56 : 0);
            // Keep both lines balanced for 64- and 96-character identities.
            var groups = available >= groupWidth * 8 && value.Length == 64 ? 8 :
                available >= groupWidth * 6 && value.Length == 96 ? 6 :
                Math.Clamp((int)(available / groupWidth), 1, 4);
            code.MaxWidth = groupWidth * groups;
        };
        return new Border { Style = Design("ChirpInset"), Padding = new Thickness(14, 8, 14, 12), Child = container };
    }
    // The deadline stays in view while the user scrolls through identities
    // or fingerprints. Its changes shouldn't replace the accessible title.
    private static void TimedTitle(ContentDialog dialog, string title, TextBlock time)
    {
        var timer = Line(time, Glyph("\uE823", 14));
        timer.ColumnSpacing = 7;
        var caption = Stack(Heading(title, 20), timer);
        caption.Spacing = 4;
        dialog.Title = caption;
        AutomationProperties.SetName(dialog, title);
    }
    private async Task<bool> Ask(string title, FrameworkElement panel, string action, bool preferCancel = false, bool danger = false)
    {
        var box = Dialogs.Box(XamlRoot, title, panel, T("取消", "Cancel"), action, !preferCancel && !danger, danger: danger);
        return await Dialogs.Show(box) == ContentDialogResult.Primary;
    }
    private async Task Read(string title, FrameworkElement panel)
    {
        var box = Dialogs.Box(XamlRoot, title, panel, T("关闭", "Close"));
        await Dialogs.Show(box);
    }
    private async Task<string?> Prompt(string title, string label, string value, int limit, string? detail = null)
    {
        var input = new TextBox { Header = label, Text = value, MaxLength = limit, TextWrapping = TextWrapping.Wrap };
        var panel = Stack(input);
        if (detail != null) panel.Children.Add(Secondary(detail));
        return await Ask(title, panel, T("保存", "Save")) ? input.Text.Trim() : null;
    }
    // A QR image must fit in one view, even with a dialog footer and a live
    // call. The nearest scrolling viewport is smaller than the window.
    private static void FitToViewport(FrameworkElement target, Action<double> apply)
    {
        ScrollViewer? view = null;
        void Resize(object sender, SizeChangedEventArgs args) => apply(args.NewSize.Height);
        target.Loaded += (_, _) =>
        {
            for (DependencyObject? parent = target; parent != null; parent = VisualTreeHelper.GetParent(parent))
            {
                if (parent is not ScrollViewer scroller) continue;
                view = scroller;
                view.SizeChanged += Resize;
                apply(view.ActualHeight);
                break;
            }
        };
        target.Unloaded += (_, _) =>
        {
            if (view != null) view.SizeChanged -= Resize;
            view = null;
        };
    }
    private static FrameworkElement QrSurface(Image image, TextBlock? instruction = null)
    {
        var frame = new Border
        {
            Background = new SolidColorBrush(Microsoft.UI.Colors.White),
            Child = image, Padding = new Thickness(6), CornerRadius = new CornerRadius(12),
            HorizontalAlignment = HorizontalAlignment.Center
        };
        var panel = new Grid { Children = { frame } };
        panel.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        panel.ColumnDefinitions.Add(new ColumnDefinition());
        panel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        panel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        Grid.SetColumnSpan(frame, 2);
        if (instruction != null)
        {
            instruction.VerticalAlignment = VerticalAlignment.Center;
            Grid.SetColumnSpan(instruction, 2);
            Grid.SetRow(frame, 1);
            panel.Children.Add(instruction);
        }
        FitToViewport(panel, height =>
        {
            var beside = instruction != null && height < 340;
            image.Width = image.Height = Math.Clamp(Math.Floor(height - 20), 96, beside ? 150 : 236);
            if (instruction == null) return;
            // Long instructions can grow taller than the scroller. Anchor
            // the whole code at the top of its row so it is scannable at once.
            frame.VerticalAlignment = beside ? VerticalAlignment.Top : VerticalAlignment.Center;
            Grid.SetColumnSpan(frame, beside ? 1 : 2);
            Grid.SetRow(frame, beside ? 0 : 1);
            Grid.SetColumn(instruction, beside ? 1 : 0);
            Grid.SetColumnSpan(instruction, beside ? 1 : 2);
            instruction.Margin = beside ? new Thickness(12, 0, 0, 0) : new Thickness(0, 0, 0, 12);
        });
        return panel;
    }
    private static async Task SaveNew(string path, byte[] data)
    {
        bool created = false;
        try
        {
            await using var file = new FileStream(path, FileMode.CreateNew, FileAccess.Write, FileShare.None, 4096, FileOptions.Asynchronous);
            created = true;
            await file.WriteAsync(data);
            file.Flush(flushToDisk: true);
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException)
        {
            if (created)
            {
                try { File.Delete(path); } catch (Exception cleanup) when (cleanup is IOException or UnauthorizedAccessException) { }
            }
            throw new IOException(!created && File.Exists(path) ? "FILE_ALREADY_EXISTS" : "FILE_WRITE_FAILED", e);
        }
    }

    private readonly Dictionary<string, Task<ImageSource?>> avatars = new();
    private readonly SemaphoreSlim avatarSlots = new(3);
    private static void SetPortraitName(PersonPicture picture, string value)
    {
        picture.DisplayName = value;
        // PersonPicture defaults to a generic silhouette for CJK names.
        // A whole grapheme also keeps surrogate pairs and accents together.
        var initial = System.Globalization.StringInfo.GetNextTextElement(value.Trim());
        picture.Initials = initial.Length <= 12 ? initial.ToUpperInvariant() : "";
    }
    private PersonPicture Portrait(JsonNode? p, double size = 40)
    {
        string account = p.Str("account"), revision = p.Str("avatar");
        var name = MemberName(p);
        var seed = account.Length == 0 ? name : account;
        var style = (seed.FirstOrDefault() % 5) switch
        {
            1 => "ChirpAvatarIris", 2 => "ChirpAvatarAmber",
            3 => "ChirpAvatarMint", 4 => "ChirpAvatarRose", _ => "ChirpAvatar"
        };
        var avatar = new PersonPicture { Width = size, Height = size, Style = Design(style) };
        SetPortraitName(avatar, name);
        if (revision.Length != 96 || account.Length != 64) return avatar;
        var owner = sessionNumber;
        avatar.Loaded += async (_, _) =>
        {
            if (owner != sessionNumber || avatar.ProfilePicture is not null) return;
            var key = account + revision;
            if (!avatars.TryGetValue(key, out var task))
            {
                if (avatars.Count >= 128) avatars.Remove(avatars.Keys.First());
                avatars[key] = task = Picture();
            }
            var image = await task;
            if (owner != sessionNumber) return;
            if (image != null) avatar.ProfilePicture = image;
            else avatars.Remove(key);
        };
        return avatar;

        async Task<ImageSource?> Picture()
        {
            await avatarSlots.WaitAsync();
            try
            {
                if (owner != sessionNumber) return null;
                var row = await Rpc("avatar", new { account, revision });
                return await Dialogs.Bitmap(row.Data());
            }
            catch { return null; }
            finally { avatarSlots.Release(); }
        }
    }
}

// Scope the native template's hover and press colors to the individual button.
// This also works when ContentDialog creates the button from its style.
public sealed partial class ActionPalette : DependencyObject
{
    private static readonly Uri dangerColors = new("ms-appx:///Danger.xaml");
    public static readonly DependencyProperty IsDestructiveProperty = DependencyProperty.RegisterAttached(
        "IsDestructive", typeof(bool), typeof(ActionPalette), new PropertyMetadata(false, OnChanged));

    public static bool GetIsDestructive(DependencyObject target) => (bool)target.GetValue(IsDestructiveProperty);
    public static void SetIsDestructive(DependencyObject target, bool value) => target.SetValue(IsDestructiveProperty, value);

    private static void OnChanged(DependencyObject target, DependencyPropertyChangedEventArgs args)
    {
        var local = ((FrameworkElement)target).Resources.MergedDictionaries;
        if ((bool)args.NewValue) local.Add(new ResourceDictionary { Source = dangerColors });
        else if (local.FirstOrDefault(d => d.Source == dangerColors) is { } colors) local.Remove(colors);
    }
}

public sealed partial class ActionWrapPanel : Panel
{
    private const double Gap = 8;

    protected override Size MeasureOverride(Size available) => Layout(available.Width, arrange: false);

    protected override Size ArrangeOverride(Size final)
    {
        Layout(final.Width, arrange: true);
        return final;
    }

    private Size Layout(double width, bool arrange)
    {
        double x = 0, y = 0, rowHeight = 0, usedWidth = 0;
        foreach (var child in Children)
        {
            if (child.Visibility == Visibility.Collapsed) continue;
            if (!arrange) child.Measure(new Size(width, double.PositiveInfinity));
            var size = child.DesiredSize;
            // Grid can round fractional DIP widths down at non-integral DPI.
            // Do not add an unmeasured line for a subpixel difference.
            if (x > 0 && x + size.Width > width + (arrange ? .5 : 0))
            {
                x = 0;
                y += rowHeight + Gap;
                rowHeight = 0;
            }
            if (arrange) child.Arrange(new Rect(x, y, size.Width, size.Height));
            usedWidth = Math.Max(usedWidth, x + size.Width);
            x += size.Width + Gap;
            rowHeight = Math.Max(rowHeight, size.Height);
        }
        return new Size(usedWidth, y + rowHeight);
    }
}
