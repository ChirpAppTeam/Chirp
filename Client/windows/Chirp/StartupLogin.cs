using System.Text.Json.Nodes;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    // Only an untouched launch can use the saved choice. A protocol link,
    // a user edit or a lock permanently disarms it for this process.
    private readonly LaunchLogin launch = new();
    internal void DisarmLaunch() => launch.Disarm();
    private bool resumingSaved, cancelledSaved;
    private string LaunchLabel => T("下次自动登录", "Sign in automatically next time");

    private void TryLaunchLogin()
    {
        if (state == null || state.Bool("locked") || closed || !loaded || stopped || locking || lockedByOS ||
            Online || !state.Bool("restore") || state["lastLogin"] is not { } row) return;
        if (launch.Take(AudioService.Now, ClockReady && pendingCallback == "" && !resumingSaved &&
            !prompting && !accessBusy && Owner.AtFront() && Dialogs.NoticeFor(XamlRoot) == null))
            _ = Run(() => AtAccess(() => ContinueSaved(row, true)));
    }

    private async Task ContinueSaved(JsonNode row, bool automatic)
    {
        DisarmLaunch();
        if (resumingSaved || !ClockReady || !Owner.AtFront()) return;
        if (!automatic) await LocalPresence();
        if (state?["lastLogin"] != row || !Owner.AtFront()) return;
        var owner = sessionNumber;
        resumingSaved = true;
        cancelledSaved = false;
        EntryNotice.Message = T($"正在恢复「{MemberName(row)}」的登录…", $"Signing in as {MemberName(row)}…");
        EntryNotice.ActionButton = ActionButton(T("取消", "Cancel"), CancelSavedLogin);
        EntryNotice.IsOpen = true;
        try
        {
            var result = await Rpc("resumeSaved", row.Selector(enabled: automatic));
            if (!cancelledSaved) AcceptState(result);
        }
        catch (ProtocolException) when (cancelledSaved) { }
        catch (ProtocolException e) when (e.Message == "DENIED")
        {
            Notice(T("无法继续登录。请检查其他设备的登录状态，或点击「切换服务器或账号」重新连接。",
                "Couldn't sign in. Check other devices or select “Switch server or account” to reconnect."), InfoBarSeverity.Warning);
        }
        finally
        {
            if (owner == sessionNumber)
            {
                EntryNotice.IsOpen = false;
                EntryNotice.ActionButton = null;
            }
            resumingSaved = false;
        }
    }
    private async Task CancelSavedLogin()
    {
        if (!resumingSaved || cancelledSaved) return;
        cancelledSaved = true;
        EntryNotice.Message = T("正在取消…", "Cancelling…");
        AcceptState(await Rpc("stopReconnect"));
    }

    private ToggleSwitch LaunchOption()
    {
        var toggle = Switch(LaunchLabel, state.Bool("restore"));
        Identify(toggle, "LaunchLogin");
        toggle.Toggled += async (_, _) =>
        {
            if (!toggle.IsEnabled || !Online || state.Bool("restore") == toggle.IsOn) return;
            toggle.IsEnabled = false;
            try
            {
                await Run(async () =>
                {
                    if (toggle.IsOn) await LocalPresence();
                    AcceptState(await Rpc("setLaunch", new { enabled = toggle.IsOn }));
                });
            }
            finally
            {
                toggle.IsOn = state.Bool("restore");
                toggle.IsEnabled = true;
            }
        };
        return toggle;
    }
}
