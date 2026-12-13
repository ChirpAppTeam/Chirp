using System.Runtime.InteropServices;
using Microsoft.UI.Dispatching;

namespace Chirp;

public sealed partial class MainWindow
{
    private static readonly uint TaskbarCreated = RegisterWindowMessage("TaskbarCreated");
    private const uint TrayCallback = 0x8001; // WM_APP + 1
    private const uint TrayId = 1;
    private const uint NimAdd = 0, NimModify = 1, NimDelete = 2, NimSetFocus = 3, NimSetVersion = 4;
    private DispatcherQueueTimer? trayRetry;
    private bool trayAvailable;

    private NotifyIconData TrayData() => new()
    {
        Size = (uint)Marshal.SizeOf<NotifyIconData>(), Window = hwnd, Id = TrayId
    };

    private void ShowTrayIcon()
    {
        trayRetry?.Stop();
        if (App.Exiting) return;
        trayAvailable = false;

        var icon = TrayData();
        const uint nifMessage = 1, nifIcon = 2, nifTip = 4, nifShowTip = 0x80;
        icon.Flags = nifMessage | nifIcon | nifTip | nifShowTip;
        icon.Callback = TrayCallback;
        icon.Tip = "Chirp";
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
                ShowTrayMenu();
                break;
        }
    }

    private void ShowTrayMenu()
    {
        var id = new NotifyIconIdentifier { Size = (uint)Marshal.SizeOf<NotifyIconIdentifier>(), Window = hwnd, Id = TrayId };
        System.Drawing.Point anchor;
        if (Shell_NotifyIconGetRect(ref id, out var bounds) >= 0)
            anchor = new(bounds.Right, bounds.Top);
        else if (!GetCursorPos(out anchor)) return;

        const uint exit = 1, open = 2, mute = 3;
        const uint rightButton = 2, rightAlign = 8, bottomAlign = 0x20, noNotify = 0x80, returnCommand = 0x100;
        const uint flags = rightButton | rightAlign | bottomAlign | noNotify | returnCommand;
        var menu = CreatePopupMenu();
        if (menu == 0) return;
        try
        {
            if (!AppendMenu(menu, 0, open, Page.TrayOpenLabel)) return;
            if (Page.CanMute) AppendMenu(menu, 0, mute, Page.TrayMuteLabel);
            AppendMenu(menu, 0x800, 0, "");
            if (!AppendMenu(menu, 0, exit, Page.TrayExitLabel)) return;
            SetForegroundWindow(hwnd);
            var command = TrackPopupMenu(menu, flags, anchor.X, anchor.Y, 0, hwnd, 0);
            PostMessage(hwnd, 0, 0, 0); // Let the next tray menu dismiss normally.
            if (command == exit) RequestQuit();
            else if (command == open) BringToFront();
            else if (command == mute) Page.MuteLocally();
            else
            {
                var icon = TrayData();
                Shell_NotifyIcon(NimSetFocus, ref icon);
            }
        }
        finally { DestroyMenu(menu); }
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
    [DllImport("user32.dll")] private static extern nint CreatePopupMenu();
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern bool AppendMenu(nint menu, uint flags, nuint command, string text);
    [DllImport("user32.dll")] private static extern uint TrackPopupMenu(nint menu, uint flags, int x, int y, int reserved, nint owner, nint rect);
    [DllImport("user32.dll")] private static extern bool DestroyMenu(nint menu);
    [DllImport("user32.dll", CharSet = CharSet.Unicode)] private static extern bool PostMessage(nint hwnd, uint message, nuint wParam, nint lParam);
}
