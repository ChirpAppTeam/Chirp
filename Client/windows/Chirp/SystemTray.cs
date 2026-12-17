using System.Runtime.InteropServices;
using Microsoft.UI.Dispatching;
using Microsoft.UI.Windowing;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Controls.Primitives;
using Windows.Graphics;

namespace Chirp;

public sealed partial class MainWindow
{
    private static readonly uint TaskbarCreated = RegisterWindowMessage("TaskbarCreated");
    private const uint TrayCallback = 0x8001; // WM_APP + 1
    private const uint TrayId = 1;
    private const uint NimAdd = 0, NimModify = 1, NimDelete = 2, NimSetFocus = 3, NimSetVersion = 4;
    private DispatcherQueueTimer? trayRetry;
    private Window? trayHost;
    private MenuFlyout? trayMenu;
    private bool trayAvailable;

    private NotifyIconData TrayData() => new()
    {
        Size = (uint)Marshal.SizeOf<NotifyIconData>(), Window = hwnd, Id = TrayId
    };

    private string lastTip = "";
    internal void UpdateTrayStatus()
    {
        if (!trayAvailable || App.Exiting || lastTip == Page.TrayStatus) return;
        var icon = TrayData();
        icon.Flags = 4 | 0x80; // NIF_TIP | NIF_SHOWTIP
        icon.Tip = Page.TrayStatus;
        if (Shell_NotifyIcon(NimModify, ref icon)) lastTip = icon.Tip!;
    }

    private void ShowTrayIcon()
    {
        trayRetry?.Stop();
        if (App.Exiting) return;
        trayAvailable = false;

        var icon = TrayData();
        const uint nifMessage = 1, nifIcon = 2, nifTip = 4, nifShowTip = 0x80;
        icon.Flags = nifMessage | nifIcon | nifTip | nifShowTip;
        icon.Callback = TrayCallback;
        icon.Tip = lastTip = Page.TrayStatus;
        icon.Version = 4; // The callback packs the icon ID above the event in lParam.
        const int smCxSmIcon = 49, smCySmIcon = 50;
        const uint imageIcon = 1, loadFromFile = 0x10;
        icon.Icon = LoadImage(0, Path.Combine(AppContext.BaseDirectory, "Assets", "Tray.ico"), imageIcon, GetSystemMetrics(smCxSmIcon), GetSystemMetrics(smCySmIcon), loadFromFile);
        if (icon.Icon == 0) return;
        try
        {
            // Explorer also broadcasts TaskbarCreated for DPI changes, when the icon may still exist.
            if ((Shell_NotifyIcon(NimAdd, ref icon) || Shell_NotifyIcon(NimModify, ref icon)) &&
                Shell_NotifyIcon(NimSetVersion, ref icon)) { trayAvailable = true; return; }
        }
        finally { DestroyIcon(icon.Icon); }

        // Explorer may still be starting. Only run the timer while registration is pending.
        if (trayRetry is null)
        {
            trayRetry = DispatcherQueue.CreateTimer();
            trayRetry.Interval = TimeSpan.FromSeconds(5);
            trayRetry.Tick += (_, _) => ShowTrayIcon();
        }
        trayRetry.Start();
    }

    private void RemoveTrayIcon()
    {
        trayRetry?.Stop();
        trayHost?.Close();
        trayHost = null;
        var icon = TrayData();
        Shell_NotifyIcon(NimDelete, ref icon);
    }

    private void HandleTrayEvent(ushort notification)
    {
        switch (notification)
        {
            case 0x0400: // NIN_SELECT
            case 0x0401: // NIN_KEYSELECT
                BringToFront();
                break;
            case 0x007B: // WM_CONTEXTMENU, including keyboard invocation
                DispatcherQueue.TryEnqueue(ShowTrayMenu);
                break;
        }
    }

    private Window CreateTrayHost()
    {
        // The main XamlRoot may be hidden, minimized or on another monitor.
        // Give the flyout its own anchor at the shell icon without restoring Chirp.
        var root = new Border();
        var host = new Window { Content = root, Title = "Chirp" };
        var presenter = OverlappedPresenter.CreateForContextMenu();
        presenter.IsAlwaysOnTop = true;
        presenter.SetBorderAndTitleBar(false, false);
        host.AppWindow.SetPresenter(presenter);
        host.AppWindow.IsShownInSwitchers = false;
        // The first Activate returns before the anchor has a XamlRoot.
        root.Loaded += (_, _) =>
        {
            if (!App.Exiting && trayMenu is { IsOpen: false } menu) menu.ShowAt(root);
        };
        host.Activated += (_, args) =>
        {
            if (args.WindowActivationState == WindowActivationState.Deactivated) trayMenu?.Hide();
        };
        host.AppWindow.Closing += (_, args) =>
        {
            if (App.Exiting) return;
            args.Cancel = true;
            trayMenu?.Hide();
        };
        return host;
    }

    private void ShowTrayMenu()
    {
        if (App.Exiting || trayMenu != null) return;
        var id = new NotifyIconIdentifier { Size = (uint)Marshal.SizeOf<NotifyIconIdentifier>(), Window = hwnd, Id = TrayId };
        System.Drawing.Point anchor;
        if (Shell_NotifyIconGetRect(ref id, out var bounds) >= 0)
            anchor = new(bounds.Right - 1, bounds.Top);
        else if (!GetCursorPos(out anchor)) return;

        var host = trayHost ??= CreateTrayHost();
        var root = (FrameworkElement)host.Content;
        root.Language = Page.Language;
        root.RequestedTheme = ChromeRoot.RequestedTheme;
        var menu = new MenuFlyout
        {
            ShouldConstrainToRootBounds = false, Placement = FlyoutPlacementMode.TopEdgeAlignedRight,
            MenuFlyoutPresenterStyle = (Style)Application.Current.Resources["ChirpTrayMenu"]
        };
        Action? selected = null;
        void AddItem(string name, string text, IconElement icon, Action command)
        {
            var item = new MenuFlyoutItem { Text = text, Icon = icon, MinHeight = 36 };
            AutomationProperties.SetAutomationId(item, name);
            item.Click += (_, _) => selected = command;
            menu.Items.Add(item);
        }
        AddItem("TrayOpen", Page.TrayOpenLabel, new BitmapIcon
        {
            UriSource = new Uri("ms-appx:///Assets/App.png"), ShowAsMonochrome = false
        }, BringToFront);
        menu.Items.Add(new MenuFlyoutSeparator());
        AddItem("TrayExit", Page.TrayExitLabel, new FontIcon
        {
            Glyph = "\uE7E8", Style = (Style)Application.Current.Resources["ChirpRoseIcon"]
        }, RequestQuit);

        var handle = WinRT.Interop.WindowNative.GetWindowHandle(host);
        menu.Closed += (_, _) =>
        {
            trayMenu = null;
            if (App.Exiting) return;
            var returnFocus = GetForegroundWindow() == handle;
            host.AppWindow.Hide();
            if (selected != null) selected();
            else if (returnFocus)
            {
                var icon = TrayData();
                Shell_NotifyIcon(NimSetFocus, ref icon);
            }
        };
        trayMenu = menu;
        host.AppWindow.MoveAndResize(new RectInt32(anchor.X, anchor.Y, 1, 1));
        host.Activate();
        SetForegroundWindow(handle);
        if (root.IsLoaded && !menu.IsOpen) menu.ShowAt(root);
    }

    [StructLayout(LayoutKind.Sequential, CharSet = CharSet.Unicode)]
    private struct NotifyIconData
    {
        public uint Size;
        public nint Window;
        public uint Id, Flags, Callback;
        public nint Icon;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 128)] public string? Tip;
        public uint State, StateMask;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 256)] public string? Info;
        public uint Version;
        [MarshalAs(UnmanagedType.ByValTStr, SizeConst = 64)] public string? InfoTitle;
        public uint InfoFlags;
        public Guid Guid;
        public nint BalloonIcon;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct NotifyIconIdentifier
    {
        public uint Size;
        public nint Window;
        public uint Id;
        public Guid Guid;
    }

    [StructLayout(LayoutKind.Sequential)]
    private struct IconBounds { public int Left, Top, Right, Bottom; }

    [DllImport("shell32.dll", CharSet = CharSet.Unicode)] private static extern bool Shell_NotifyIcon(uint action, ref NotifyIconData icon);
    [DllImport("shell32.dll")] private static extern int Shell_NotifyIconGetRect(ref NotifyIconIdentifier id, out IconBounds bounds);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern uint RegisterWindowMessage(string name);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern nint LoadImage(nint instance, string name, uint type, int width, int height, uint flags);
    [DllImport("user32.dll")] private static extern int GetSystemMetrics(int index);
    [DllImport("user32.dll")] private static extern bool DestroyIcon(nint icon);
    [DllImport("user32.dll")] private static extern bool GetCursorPos(out System.Drawing.Point point);
}
