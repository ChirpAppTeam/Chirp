# Run locally with an dedicated, empty, signed-out RoomSecurityV1 test profile. A successful build alone does not exercise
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

        [DllImport("shell32.dll")] private static extern int Shell_NotifyIconGetRect(ref IconId id, out Rect rect);
        [DllImport("user32.dll")] public static extern bool ShowWindowAsync(IntPtr hwnd, int command);
        [DllImport("user32.dll")] public static extern bool IsIconic(IntPtr hwnd);
        [DllImport("user32.dll")] public static extern bool IsWindowVisible(IntPtr hwnd);
        [DllImport("user32.dll")] public static extern bool PostMessage(IntPtr hwnd, uint message, IntPtr w, IntPtr l);

        public static bool HasIcon(IntPtr hwnd) {
            var id = new IconId { Size = (uint)Marshal.SizeOf<IconId>(), Window = hwnd, Id = 1 };
            return Shell_NotifyIconGetRect(ref id, out _) >= 0;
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

function Show-TrayMenu([IntPtr]$Window, [Diagnostics.Process]$App) {
    [void][ChirpTests.WindowState]::PostMessage($Window, 0x8001, 0, 0x1007B) # WM_CONTEXTMENU
    # The WinUI flyout belongs to a separate anchor even when the main window is hidden.
    winapp ui wait-for TrayExit -a $App.Id --type MenuItem -p IsOffscreen --value False --timeout 5000 | Out-Null
    if ($LASTEXITCODE) { throw 'The tray menu did not open.' }
    $windows = @(winapp ui list-windows -a $App.Id --json | ConvertFrom-Json)
    $menus = @($windows | Where-Object { $_.ownerHwnd -and $_.ownerHwnd -ne $Window.ToInt64() -and $_.ownerHwnd -in $windows.hwnd })
    if ($LASTEXITCODE -or $menus.Count -ne 1) { throw 'Expected one Chirp tray flyout.' }
    foreach ($command in 'TrayOpen', 'TrayExit') {
        winapp ui wait-for $command -w $menus[0].hwnd --type MenuItem -p IsOffscreen --value False --timeout 3000 | Out-Null
        if ($LASTEXITCODE) { throw "Tray command $command was not visible." }
    }
    return $menus[0]
}

function Test-TrayActivation([IntPtr]$Window, [Diagnostics.Process]$App) {
    # Send the shell callback only to the test window, even when its icon is in overflow.
    [void][ChirpTests.WindowState]::ShowWindowAsync($Window, 6)
    Wait-WindowState { [ChirpTests.WindowState]::IsIconic($Window) } 'The test window did not minimize.'
    [void][ChirpTests.WindowState]::PostMessage($Window, 0x8001, 0, 0x10400) # NIN_SELECT
    Wait-WindowState { ![ChirpTests.WindowState]::IsIconic($Window) } 'Tray activation did not restore the window.'
    [void][ChirpTests.WindowState]::ShowWindowAsync($Window, 6)
    Wait-WindowState { [ChirpTests.WindowState]::IsIconic($Window) } 'The test window did not minimize again.'
    $menu = Show-TrayMenu $Window $App
    winapp ui send-keys escape -w $menu.ownerHwnd --via send-input
    if ($LASTEXITCODE) { throw 'Could not dismiss the tray menu.' }
    Wait-WindowState { ![ChirpTests.WindowState]::IsWindowVisible($menu.ownerHwnd) } 'The tray menu did not close.'
    if ($App.HasExited -or ![ChirpTests.WindowState]::HasIcon($Window)) { throw 'Escape exited Chirp.' }
    if (![ChirpTests.WindowState]::IsIconic($Window)) { throw 'Dismissing the tray menu restored Chirp.' }
    $menu = Show-TrayMenu $Window $App
    winapp ui invoke TrayOpen -w $menu.hwnd --type MenuItem
    if ($LASTEXITCODE) { throw 'Could not invoke the tray Open command.' }
    Wait-WindowState { ![ChirpTests.WindowState]::IsIconic($Window) } 'Tray Open did not restore Chirp.'
    [void][ChirpTests.WindowState]::PostMessage($Window, 0x10, 0, 0) # WM_CLOSE
    Wait-WindowState { ![ChirpTests.WindowState]::IsWindowVisible($Window) } 'Close did not hide Chirp in the tray.'
}

function Exit-ChirpFromTray([IntPtr]$Window, [Diagnostics.Process]$App) {
    $wasHidden = ![ChirpTests.WindowState]::IsWindowVisible($Window)
    $menu = Show-TrayMenu $Window $App
    if ($wasHidden -and [ChirpTests.WindowState]::IsWindowVisible($Window)) { throw 'The tray flyout revealed the main window.' }
    winapp ui invoke TrayExit -w $menu.hwnd --type MenuItem
    if ($LASTEXITCODE -ne 0) { throw 'Could not invoke the tray Exit command.' }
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
    foreach ($control in 'SiteCode', 'InspectSite', 'SiteQrMenu', 'WelcomeSettings') {
        winapp ui wait-for $control -a $app.Id -p IsOffscreen --value False --timeout 15000
        if ($LASTEXITCODE) { throw "Chirp did not display $control." }
    }
    foreach ($control in 'NewWindowButton', 'PasteSite', 'WelcomeExit', 'ScanSite', 'OpenSiteImage') {
        winapp ui wait-for $control -a $app.Id --gone --timeout 1000
        if ($LASTEXITCODE) { throw "Chirp still displays $control." }
    }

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
    $isolated = Join-Path ([Environment]::GetFolderPath('LocalApplicationData')) 'cn.youzifeile.Chirp\Windows\RoomSecurityV1'
    $quoted = [regex]::Escape($isolated)
    foreach ($argument in '-data', '-log-cache') {
        if ($child.CommandLine -notmatch "(?:^|\s)$argument\s+(?:\x22$quoted\x22|$quoted)(?:\s|$)") {
            throw "The protocol did not start with the isolated $argument path."
        }
    }
    if (!(Test-Path -LiteralPath (Join-Path $isolated 'identity.lock') -PathType Leaf)) {
        throw 'The isolated profile has no writer lock.'
    }
    $protocol = Get-Process -Id $child.ProcessId
    if ($ExitFromTray) { Test-TrayActivation $window $app }
    Exit-ChirpFromTray $window $app
} finally {
    $app.Refresh()
    if (!$app.HasExited -and $window) {
        try { Exit-ChirpFromTray $window $app }
        catch { Write-Warning 'Close this isolated test instance from its tray menu.' }
        if ($app.HasExited -and $app.ExitCode -ne 0) { throw "Chirp exited with code $($app.ExitCode)." }
    }
    $app.Dispose()
}
if (!$protocol.WaitForExit(5000)) { throw 'The protocol process remained after exit.' }
$protocol.Dispose()
Wait-WindowState { ![ChirpTests.WindowState]::HasIcon($window) } 'The tray icon remained after exit.'
Write-Output 'PASS Chirp displayed one login window and tray icon, restored on relaunch and removed its icon on exit.'
