using Microsoft.UI.Xaml;
using System.Runtime.InteropServices.WindowsRuntime;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media.Imaging;
using QRCoder;
using Microsoft.Windows.Storage.Pickers;
using Windows.Storage.Streams;

namespace Chirp;

internal sealed partial class ActionDialog : ContentDialog
{
    internal bool StretchCloseButton { get; set; }
    internal bool StretchTitle { get; set; }

    protected override void OnApplyTemplate()
    {
        // WinUI reapplies AccentButtonStyle on focus changes. Keep the Enter
        // default, but let each button's role determine its color and wrapping.
        foreach (var name in new[] { "CloseAsDefaultButton", "PrimaryAsDefaultButton" })
        {
            if (GetTemplateChild(name) is VisualState state &&
                state.Setters is [Setter { Target.Path.Path: nameof(Style) }])
                state.Setters.Clear();
        }
        base.OnApplyTemplate();

        // The stock title sizes to its text. A two-column header needs
        // the full dialog width for the clock and window actions.
        if (StretchTitle && GetTemplateChild("Title") is ContentControl title)
            title.HorizontalAlignment = title.HorizontalContentAlignment = HorizontalAlignment.Stretch;

        // A single acknowledgement can use the whole command row, while
        // keeping the native Close button's keyboard and dismissal behavior.
        if (StretchCloseButton && PrimaryButtonText.Length == 0 && SecondaryButtonText.Length == 0 &&
            GetTemplateChild("CommandSpace") is Grid bar && GetTemplateChild("CloseButton") is Button only)
        {
            Grid.SetColumn(only, 0);
            Grid.SetColumnSpan(only, bar.ColumnDefinitions.Count);
            return;
        }
        if (CloseButtonText.Length == 0 || (PrimaryButtonText.Length == 0 && SecondaryButtonText.Length == 0)) return;
        if (GetTemplateChild("CommandSpace") is not Grid commands ||
            commands.Children is not [
                Button { Name: "PrimaryButton" } primary,
                Button { Name: "SecondaryButton" } secondary,
                Button { Name: "CloseButton" } close
            ]) return;

        // Mirror the outer columns, leaving any third action in the middle.
        // Move the controls too so Tab and screen readers follow visual order.
        var action = PrimaryButtonText.Length == 0 ? secondary : primary;
        Grid.SetColumn(action, Grid.GetColumn(close));
        Grid.SetColumn(close, 0);
        commands.Children.Move(2, 0);
        commands.Children.Move(1, 2);
    }
}

internal static class Dialogs
{
    internal const double DefaultMinWidth = 406;

    // There is one desktop window. Invalidate results even if Windows locks
    // while ShowAsync is animating and Opened has not fired yet.
    private sealed record Presentation(InfoBar Notice, long Generation);
    private static readonly System.Runtime.CompilerServices.ConditionalWeakTable<ContentDialog, Presentation> presentations = new();
    private static readonly Dictionary<XamlRoot, ContentDialog> dialogs = new();
    private static long generation;
    public static ActionDialog Box(XamlRoot root, string title, FrameworkElement content, string close, string primary = "",
        bool defaultPrimary = true, double minWidth = DefaultMinWidth, bool danger = false, SelectorBar? tabs = null,
        double preferredHeight = 0, Action<double>? fitContent = null, bool compactPadding = false)
    {
        var notice = new InfoBar { IsOpen = false, IsClosable = true };
        var layout = new Grid();
        layout.RowDefinitions.Add(new RowDefinition());
        layout.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
        var scroll = new ScrollViewer
        {
            Content = new Grid { Padding = new Thickness(3, 3, 5, 3), Children = { content } },
            HorizontalScrollBarVisibility = ScrollBarVisibility.Disabled,
            VerticalScrollBarVisibility = ScrollBarVisibility.Auto, HorizontalContentAlignment = HorizontalAlignment.Stretch
        };
        FrameworkElement viewport = scroll;
        if (tabs != null)
        {
            // Keep the section switcher in place even when a long section is scrolled.
            var sections = new Grid { RowSpacing = 9 };
            sections.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            sections.RowDefinitions.Add(new RowDefinition());
            tabs.Margin = new Thickness(3, 3, 5, 0);
            sections.Children.Add(tabs);
            Grid.SetRow(scroll, 1);
            sections.Children.Add(scroll);
            tabs.SelectionChanged += (_, _) => scroll.ChangeView(null, 0, null, true);
            viewport = sections;
        }
        void Fit(XamlRoot sender, XamlRootChangedEventArgs? args)
        {
            layout.MinWidth = Math.Min(minWidth, Math.Max(0, sender.Size.Width - 120));
            // Leave clear space for the system caption buttons above a centered dialog.
            // The content and command rows each use ContentDialogPadding on both sides.
            var reserved = !compactPadding ? 244 : close.Length == 0 && primary.Length == 0 ? 164 : 190;
            viewport.MaxHeight = Math.Max(100, sender.Size.Height - reserved);
            if (preferredHeight > 0) viewport.Height = Math.Min(viewport.MaxHeight, preferredHeight);
            fitContent?.Invoke(preferredHeight > 0 ? viewport.Height : viewport.MaxHeight);
        }
        Fit(root, null);
        layout.Children.Add(viewport);
        Grid.SetRow(notice, 1);
        layout.Children.Add(notice);
        var defaultBtn = primary.Length == 0 ? ContentDialogButton.None :
            defaultPrimary ? ContentDialogButton.Primary : ContentDialogButton.Close;
        var box = new ActionDialog
        {
            XamlRoot = root, Title = title, Content = layout, CornerRadius = new CornerRadius(18),
            PrimaryButtonStyle = (Style)Application.Current.Resources[danger ? "ChirpDialogDestructive" : "ChirpDialogPrimary"],
            CloseButtonStyle = (Style)Application.Current.Resources["ChirpDialogButton"],
            SecondaryButtonStyle = (Style)Application.Current.Resources["ChirpDialogButton"],
            CloseButtonText = close, PrimaryButtonText = primary, DefaultButton = defaultBtn
        };
        if (compactPadding)
        {
            box.Resources["ContentDialogPadding"] = new Thickness(24, 12, 24, 12);
            box.Resources["ContentDialogTitleMargin"] = new Thickness(0, 0, 0, 6);
        }
        if (root.Content is FrameworkElement owner) box.RequestedTheme = owner.RequestedTheme;
        if (App.Page is { } page && page.XamlRoot == root) box.Language = page.Language;
        long stamp = generation;
        presentations.Add(box, new(notice, stamp));
        // WinUI can unload the content while moving it into the dialog popup.
        // Keep tracking the window until the dialog itself closes.
        box.Opened += (_, _) =>
        {
            if (stamp != generation) { box.Hide(); return; }
            Fit(root, null);
            root.Changed += Fit;
        };
        box.Closed += (_, _) => root.Changed -= Fit;
        return box;
    }
    internal static async Task<ContentDialogResult> Show(ContentDialog box, bool reusable = false)
    {
        var root = box.XamlRoot;
        if (!presentations.TryGetValue(box, out var detail) || detail.Generation != generation ||
            App.Exiting || App.Page is not { CanShowDialog: true } || !dialogs.TryAdd(root, box))
            throw new OperationCanceledException();
        try
        {
            App.Page?.UpdateProgress();
            var result = await box.ShowAsync();
            if (detail.Generation != generation || App.Page is not { CanShowDialog: true })
                throw new OperationCanceledException();
            return result;
        }
        finally
        {
            if (dialogs.GetValueOrDefault(root) == box) dialogs.Remove(root);
            App.Page?.UpdateProgress();
            // A collapsed room comparison reuses the same controls and
            // generation. It can never resume across a lock or reset.
            if (!reusable) presentations.Remove(box);
        }
    }
    internal static void Dismiss(XamlRoot? root)
    {
        generation++;
        if (root is not null && dialogs.TryGetValue(root, out var dialog) && dialog.IsLoaded) dialog.Hide();
    }
    internal static void Cover(XamlRoot? root, bool covered)
    {
        if (root is null || !dialogs.TryGetValue(root, out var dialog)) return;
        if (!covered && (!presentations.TryGetValue(dialog, out var info) || info.Generation != generation)) return;
        dialog.Visibility = covered ? Visibility.Collapsed : Visibility.Visible;
    }
    internal static InfoBar? NoticeFor(XamlRoot? root) =>
        root is not null && dialogs.TryGetValue(root, out var dialog) &&
        presentations.TryGetValue(dialog, out var info) && info.Generation == generation ? info.Notice : null;

    public static async Task<string?> Open(MainWindow owner, params string[] extensions)
    {
        var p = new FileOpenPicker(owner.AppWindow.Id);
        foreach (var extension in extensions) p.FileTypeFilter.Add(extension);
        return (await p.PickSingleFileAsync())?.Path;
    }
    public static async Task<string?> Folder(MainWindow owner)
    {
        var picker = new FolderPicker(owner.AppWindow.Id);
        return (await picker.PickSingleFolderAsync())?.Path;
    }
    public static async Task<string?> Save(MainWindow owner, string filename, string extension)
    {
        var picker = new FileSavePicker(owner.AppWindow.Id) { DefaultFileExtension = extension };
        picker.SuggestedFileName = Path.GetFileNameWithoutExtension(filename);
        picker.FileTypeChoices.Add(extension, new List<string> { extension }); return (await picker.PickSaveFileAsync())?.Path;
    }
    public static async Task<byte[]> ReadLimited(string path, int limit)
    {
        using var file = File.OpenRead(path);
        long length = file.Length;
        if (length > limit) throw new IOException("FILE_TOO_LARGE");
        var bytes = new byte[(int)length];
        await file.ReadExactlyAsync(bytes);
        if (file.Length != length) throw new IOException("FILE_TOO_LARGE");
        return bytes;
    }
    public static Task<Image> Qr(string value) => Image(QrBytes(value), 236);
    public static byte[] QrBytes(string value)
    {
        using var data = QRCodeGenerator.GenerateQrCode(value, QRCodeGenerator.ECCLevel.M);
        using var qr = new PngByteQRCode(data); return qr.GetGraphic(6);
    }
    internal static async Task<BitmapImage> Bitmap(byte[] data)
    {
        using var stream = new InMemoryRandomAccessStream(); await stream.WriteAsync(data.AsBuffer()); stream.Seek(0);
        var bitmap = new BitmapImage(); await bitmap.SetSourceAsync(stream); return bitmap;
    }
    public static async Task<Image> Image(byte[] png, double size) => new() { Source = await Bitmap(png), Width = size, Height = size };
}
