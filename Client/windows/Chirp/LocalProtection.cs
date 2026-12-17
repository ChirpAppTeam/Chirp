using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private static int unlockVersion;
    private bool prompting;
    private readonly DispatcherTimer helloWatch = new() { Interval = TimeSpan.FromMilliseconds(120) };
    private nint WindowHandle => WinRT.Interop.WindowNative.GetWindowHandle(Owner);
    internal static void InterruptUnlock() => Interlocked.Increment(ref unlockVersion);
    internal static void LeftForeground()
    {
        if (App.Page is { } page) page.DispatcherQueue.TryEnqueue(UpdateUnlockActivity);
    }
    internal static void UpdateUnlockActivity()
    {
        if (App.Page is { prompting: true } page && !page.Owner.HasHelloForeground()) InterruptUnlock();
    }

    internal bool HelloPrompt => prompting;
    private void UpdateShield()
    {
        var covered = lockedByOS || locking || prompting;
        ShieldText.Text = lockedByOS ? T("Windows 已锁定", "Windows is locked") :
            locking ? T("正在关闭当前会话", "Closing the current session") :
            T("等待 Windows Hello 验证", "Waiting for Windows Hello");
        // Collapsing the workspace also removes its controls from tab
        // navigation and accessibility. ContentDialog is a separate popup.
        WorkspaceRoot.Visibility = Visible(!covered);
        Shield.Visibility = Visible(covered);
        Dialogs.Cover(XamlRoot, covered);
    }
    internal void InterruptSession()
    {
        if (closed || stopped) return;
        DisarmLaunch();
        InterruptUnlock();
        RevokeEntryMic();
        MuteLocally();
        if (!locking && protocol != null) _ = EndSession("lock");
    }
    internal static void SessionLockChanged(bool locked)
    {
        if (App.Page is not { } page || page.closed) return;
        page.lockedByOS = locked;
        page.UpdateShield();
        if (locked)
        {
            page.InterruptSession();
        }
        else
        {
            if (!page.locking && !page.stopped && protocol != null && page.state is null)
                _ = page.Run(async () => page.AcceptState(await page.Rpc("state")));
        }
    }

    private async Task EndSession(string command)
    {
        if (locking || closed || stopped) return;
        locking = true;
        UpdateShield();
        if (command != "logout") pendingCallback = "";
        LinkNotice.IsOpen = false;
        ResetSession();
        JsonNode? next = null;
        try
        {
            if (protocol == null) throw new IOException("PROTOCOL_STOPPED");
            next = await protocol.Send(command, command == "erase" ? new { action = "erase-all-local-identities" } : null);
        }
        catch (Exception e)
        {
            // Never restore a previous UI if the credential store could not be locked.
            EngineStopped(e.Message);
            if (protocol != null) protocol.Notify("shutdown", new { });
        }
        finally
        {
            locking = false;
            UpdateShield();
        }
        if (closed || stopped) return;
        if (!lockedByOS) AcceptState(next);
        if (command == "erase")
        {
            applicationReceipts.Clear();
            await RemoveLoginKey();
        }
    }

    private async Task RemoveLoginKey()
    {
        var hwnd = WindowHandle;
        try { await Task.Run(() => new WindowsHelloLoginKey(Storage).Delete(hwnd)); }
        catch (CryptographicException) { Notice(Error("HELLO_KEY_DELETE_FAILED"), InfoBarSeverity.Warning); }
    }
    private async Task WithHello(string op)
    {
        if (prompting || locking || lockedByOS || !Owner.AtFront()) throw new OperationCanceledException();
        var version = Volatile.Read(ref unlockVersion);
        var owner = sessionNumber;
        var hwnd = WindowHandle;
        var key = new WindowsHelloLoginKey(Storage);
        var enabling = op == "enable";
        var prompt = enabling ? T("启用 Chirp 登录保护", "Enable Chirp sign-in protection") :
            op == "disable" ? T("关闭 Chirp 登录保护", "Disable Chirp sign-in protection") :
            T("确认使用这台电脑上的 Chirp 身份", "Confirm use of your Chirp identity on this PC");
        void Check()
        {
            RequireSession(owner);
            if (version != Volatile.Read(ref unlockVersion) || !Owner.HasHelloForeground()) throw new OperationCanceledException();
        }
        async Task ForegroundAfterPrompt()
        {
            // The credential window can briefly outlive the native call.
            // Wait for this very window to be restored before using the result.
            for (int attempts = 0; attempts < 20; attempts++)
            {
                Check();
                if (Owner.AtFront()) return;
                await Task.Delay(40);
            }
            throw new OperationCanceledException();
        }
        byte[]? secret = null;
        prompting = true;
        UpdateShield();
        helloWatch.Tick += CheckForeground;
        helloWatch.Start();
        try
        {
            JsonNode? wrapped;
            if (enabling)
            {
                var publicKey = await Task.Run(() => key.Enroll(hwnd));
                Check();
                wrapped = await Rpc("prepareHello", new { data = publicKey });
            }
            else wrapped = await Rpc("helloBox");
            Check();
            var cipher = wrapped.Data();
            try { secret = await Task.Run(() => key.Unlock(hwnd, prompt, cipher)); }
            finally { CryptographicOperations.ZeroMemory(cipher); }
            await ForegroundAfterPrompt();
            var reply = op switch
            {
                "enable" or "disable" => await Rpc("setHello", new { enabled = enabling, secret }),
                "unlock" or "resumeIdle" or "checkHello" => await Rpc(op, new { secret }),
                _ => throw new InvalidOperationException()
            };
            // A foreground change while the native prompt was returning must
            // not reveal the store, even if the engine already decrypted it.
            if (op is "unlock" or "resumeIdle" && (version != Volatile.Read(ref unlockVersion) || !Owner.AtFront()))
            {
                await EndSession("lock");
                return;
            }
            if (op == "checkHello")
            {
                Check();
                if (!Owner.AtFront()) throw new OperationCanceledException();
            }
            else AcceptState(reply);
            if (op == "disable") await RemoveLoginKey();
        }
        catch (ProtocolException) when (op == "resumeIdle")
        {
            if (version != Volatile.Read(ref unlockVersion) || !Owner.AtFront())
                await EndSession("lock");
            else
            {
                var recovered = await Rpc("state");
                if (version != Volatile.Read(ref unlockVersion) || !Owner.AtFront()) await EndSession("lock");
                else AcceptState(recovered);
            }
            throw;
        }
        finally
        {
            if (secret != null) CryptographicOperations.ZeroMemory(secret);
            prompting = false;
            helloWatch.Stop();
            helloWatch.Tick -= CheckForeground;
            UpdateShield();
        }
        static void CheckForeground(object? sender, object args) => UpdateUnlockActivity();
    }
    private Task LocalPresence() => state.Bool("hello") ? WithHello("checkHello") : Task.CompletedTask;
    private async Task ToggleProtection()
    {
        var on = state.Bool("hello");
        if (!await Ask(T("Windows Hello 登录保护", "Windows Hello sign-in protection"),
            Text(on ? T("关闭后，此 Windows 用户无需再次验证即可使用本机保存的所有身份。", "This Windows user will be able to open all saved identities without a new verification.") :
                T("为所有服务器的本机身份加锁。请先确认有其他设备或可用的恢复文件。重置 Windows Hello 可能导致本机身份无法解锁。", "Lock identities for all servers on this PC. First check that you have another device or a working recovery file. Resetting Windows Hello can make local identities inaccessible.")),
            on ? T("验证并关闭", "Verify and disable") : T("验证并启用", "Verify and enable"), true)) return;
        await WithHello(on ? "disable" : "enable");
        if (section == "settings") Navigate("settings", true);
    }
    private async Task ConfirmLogout()
    {
        if (!Online) return;
        var owner = sessionNumber;
        var detail = Stack(Text(section == "settings" ? SettingsSignOutHint :
            T("本机将保留账号身份，并关闭启动时自动登录。", "Your identity stays on this PC. Automatic sign-in on launch will be turned off.")));
        if (call != null) detail.Children.Insert(0, Text(LeaveWarning()));
        var title = call == null ? T("退出登录？", "Sign out?") : T("离房并退出登录？", "Leave and sign out?");
        if (!await Ask(title, detail, T("退出登录", "Sign out"), danger: true)) return;
        RequireSession(owner);
        await EndSession("logout");
    }
    private bool CanEraseAccounts => state != null && !Online && !locking && !lockedByOS && !prompting &&
        !resumingSaved && !state.Bool("reconnecting") && !state.Bool("expired") && exchange == null && call == null;

    private async Task EraseAll()
    {
        if (!CanEraseAccounts) return;
        var owner = sessionNumber;
        var entry = new TextBox { Header = T("请输入 Chirp 确认清空", "Type Chirp to confirm"), MaxLength = 5 };
        var warning = Text(T("这会清空本机上所有服务器的身份、连接记录、待审申请和待领取的配对。未激活的注册可能无法恢复。服务器上的设备登记、另存的文件和诊断日志仍会保留。",
            "This deletes local identities, connection records, applications and pending pairings for all servers on this PC. An unactivated account may be lost. Registered devices, exported files and diagnostics are kept."));
        var box = Dialogs.Box(XamlRoot, T("清空本机所有账号", "Clear all local accounts"), Stack(warning, entry),
            T("取消", "Cancel"), T("永久清空", "Clear permanently"), false, danger: true);
        box.IsPrimaryButtonEnabled = false;
        entry.TextChanged += (_, _) => box.IsPrimaryButtonEnabled = entry.Text == "Chirp";
        if (await Dialogs.Show(box) != ContentDialogResult.Primary || entry.Text != "Chirp") return;
        RequireSession(owner);
        if (CanEraseAccounts) await EndSession("erase");
    }
}
