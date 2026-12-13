# Run locally with an empty, signed-out test profile. A successful build alone does not exercise
# the WinUI constructors or prove that a usable window appeared.
param([Parameter(Mandatory)][string]$Executable, [switch]$ExitFromTray)

$ErrorActionPreference = 'Stop'
$exe = Get-Item -LiteralPath $Executable
if (Get-Process -Name Chirp -ErrorAction SilentlyContinue) {
    throw 'Close Chirp first so the new process owns the window.'
}

Add-Type @'
using System;
using System.Runtime.InteropServices;

namespace ChirpTests {
    public static class WindowState {
        [StructLayout(LayoutKind.Sequential)]
        private struct IconId { public uint Size; public IntPtr Window; public uint Id; public Guid Guid; }
        [StructLayout(LayoutKind.Sequential)]
        private struct Rect { public int Left, Top, Right, Bottom; }
        [StructLayout(LayoutKind.Sequential)]
        private struct ThreadInfo {
            public uint Size, Flags;
            public IntPtr Active, Focus, Capture, MenuOwner, MoveSize, Caret;
            public Rect CaretRect;
        }

        [DllImport("shell32.dll")] private static extern int Shell_NotifyIconGetRect(ref IconId id, out Rect rect);
        [DllImport("user32.dll")] private static extern uint GetWindowThreadProcessId(IntPtr hwnd, out uint pid);
        [DllImport("user32.dll")] private static extern bool GetGUIThreadInfo(uint thread, ref ThreadInfo info);
        [DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr hwnd, int command);
        [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr hwnd);
        [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hwnd, uint message, IntPtr w, IntPtr l);

        public static bool HasIcon(IntPtr hwnd) {
            var id = new IconId { Size = (uint)Marshal.SizeOf<IconId>(), Window = hwnd, Id = 1 };
            return Shell_NotifyIconGetRect(ref id, out _) >= 0;
        }
        public static bool HasMenu(IntPtr hwnd) {
            var thread = GetWindowThreadProcessId(hwnd, out _);
            var info = new ThreadInfo { Size = (uint)Marshal.SizeOf<ThreadInfo>() };
            return thread != 0 && GetGUIThreadInfo(thread, ref info) && info.MenuOwner == hwnd;
        }
    }
}
'@

function Wait-WindowState([scriptblock]$Condition, [string]$Failure) {
    $deadline = [DateTime]::UtcNow.AddSeconds(10)
    while (!(& $Condition)) {
        if ([DateTime]::UtcNow -ge $deadline) { throw $Failure }
        Start-Sleep -Milliseconds 100
    }
}

function Test-TrayExit([IntPtr]$Window, [Diagnostics.Process]$App) {
    # Send the shell callback only to the test window, even when its icon is in overflow.
    [void][ChirpTests.WindowState]::ShowWindowAsync($Window, 6)
    Wait-WindowState { [ChirpTests.WindowState]::IsIconic($Window) } 'The test window did not minimize.'
    [void][ChirpTests.WindowState]::PostMessage($Window, 0x8001, 0, 0x10400) # NIN_SELECT
    Wait-WindowState { ![ChirpTests.WindowState]::IsIconic($Window) } 'Tray activation did not restore the window.'
    [void][ChirpTests.WindowState]::ShowWindowAsync($Window, 6)
    Wait-WindowState { [ChirpTests.WindowState]::IsIconic($Window) } 'The test window did not minimize again.'
    foreach ($cancel in $true, $false) {
        [void][ChirpTests.WindowState]::PostMessage($Window, 0x8001, 0, 0x1007B) # WM_CONTEXTMENU
        Wait-WindowState { [ChirpTests.WindowState]::HasMenu($Window) } 'The tray menu did not open.'
        if ($cancel) {
            [void][ChirpTests.WindowState]::PostMessage($Window, 0x100, 27, 1)
            [void][ChirpTests.WindowState]::PostMessage($Window, 0x101, 27, 1)
        } else {
            # Win32 shows the menu in its own popup HWND. Posting End/Enter
            # to the owner can dismiss the popup without choosing Exit.
            $popups = @(winapp ui list-windows -a $App.Id --json | ConvertFrom-Json |
                Where-Object { $_.className -eq '#32768' })
            if ($LASTEXITCODE -ne 0 -or $popups.Count -ne 1) { throw 'Expected one Chirp popup menu.' }
            winapp ui invoke 1 -w $popups[0].hwnd --type MenuItem
            if ($LASTEXITCODE -ne 0) { throw 'Could not invoke the tray Exit command.' }
        }
        Wait-WindowState { ![ChirpTests.WindowState]::HasMenu($Window) } 'The tray menu did not close.'
        if ($cancel -and ($App.HasExited -or ![ChirpTests.WindowState]::HasIcon($Window))) { throw 'Escape exited Chirp.' }
    }
    if (!$App.WaitForExit(15000) -or $App.ExitCode -ne 0) { throw 'Tray exit did not shut down Chirp normally.' }
}

$app = Start-Process -FilePath $exe.FullName -WorkingDirectory $exe.DirectoryName -WindowStyle Hidden -PassThru
try {
    $deadline = [DateTime]::UtcNow.AddSeconds(20)
    do {
        if ($app.WaitForExit(100)) { throw "Chirp exited before showing a window (exit code $($app.ExitCode))." }
        $app.Refresh()
    } until ($app.MainWindowHandle -ne 0 -or [DateTime]::UtcNow -ge $deadline)
    if (!$app.MainWindowHandle) { throw 'Chirp did not show a window within 20 seconds.' }

    $window = $app.MainWindowHandle
    Wait-WindowState { [ChirpTests.WindowState]::HasIcon($window) } 'Chirp did not register its tray icon.'
    foreach ($control in 'SiteCode', 'InspectSite', 'WelcomeSettings', 'WelcomeExit') {
        winapp ui wait-for $control -a $app.Id -p IsOffscreen --value False --timeout 15000
        if ($LASTEXITCODE) { throw "Chirp did not display $control." }
    }
    winapp ui wait-for NewWindowButton -a $app.Id --gone --timeout 1000
    if ($LASTEXITCODE) { throw 'The title bar still offers a new window.' }

    [void][ChirpTests.WindowState]::ShowWindowAsync($window, 6) # SW_MINIMIZE
    Wait-WindowState { [ChirpTests.WindowState]::IsIconic($window) } 'The test window did not minimize.'
    $second = Start-Process -FilePath $exe.FullName -WorkingDirectory $exe.DirectoryName -WindowStyle Hidden -PassThru
    try {
        if (!$second.WaitForExit(15000) -or $second.ExitCode -ne 0) { throw 'The second launch did not redirect and exit cleanly.' }
    } finally {
        $second.Dispose()
    }
    winapp ui wait-for SiteCode -w $window -p IsOffscreen --value False --timeout 10000
    if ($LASTEXITCODE -or [ChirpTests.WindowState]::IsIconic($window)) { throw 'The original login window was not restored.' }
    $result = winapp ui list-windows -a $app.Id --json
    if ($LASTEXITCODE) { throw 'Unable to enumerate Chirp windows.' }
    $windows = @($result | ConvertFrom-Json | Where-Object { !$_.ownerHwnd })
    if ($windows.Count -ne 1 -or $windows[0].hwnd -ne $window.ToInt64()) { throw 'Expected only the original main window.' }
    $app.Refresh()
    if ($app.HasExited -or !$app.Responding) { throw 'The login window stopped responding.' }
    $child = Get-CimInstance Win32_Process -Filter "ParentProcessId = $($app.Id) AND Name = 'Chirp.Protocol.exe'"
    if (!$child) { throw 'The protocol process did not start.' }
    $protocol = Get-Process -Id $child.ProcessId
    if ($ExitFromTray) { Test-TrayExit $window $app }
    else {
        winapp ui invoke WelcomeExit -a $app.Id
        if ($LASTEXITCODE -or !$app.WaitForExit(15000) -or $app.ExitCode -ne 0) { throw 'Exit did not shut down Chirp normally.' }
    }
} finally {
    $app.Refresh()
    if (!$app.HasExited -and $app.MainWindowHandle) {
        if ([ChirpTests.WindowState]::HasMenu($app.MainWindowHandle)) {
            [void][ChirpTests.WindowState]::PostMessage($app.MainWindowHandle, 0x1F, 0, 0) # WM_CANCELMODE
        }
        # Closing the window may hide it in the tray. Request the actual exit action.
        winapp ui invoke WelcomeExit -a $app.Id
        if ($LASTEXITCODE -or !$app.WaitForExit(15000)) { Write-Warning 'Close this isolated test instance from its tray menu.' }
        if ($app.HasExited -and $app.ExitCode -ne 0) { throw "Chirp exited with code $($app.ExitCode)." }
    }
    $app.Dispose()
}
if (!$protocol.WaitForExit(5000)) { throw 'The protocol process remained after exit.' }
$protocol.Dispose()
Wait-WindowState { ![ChirpTests.WindowState]::HasIcon($window) } 'The tray icon remained after exit.'
Write-Output 'PASS Chirp displayed one login window and tray icon, restored on relaunch and removed its icon on exit.'
