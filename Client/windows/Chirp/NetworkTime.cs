using System.Text.Json.Nodes;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    // The protocol process owns the sample and rechecks it at each
    // sensitive step, including after a potentially long Hello prompt.
    private JsonNode? clockStatus;
    private readonly List<WeakReference<Button>> timedActions = [];
    private WeakReference<InfoBar>? pairingTime;
    private bool ClockReady => clockStatus.Str("status") == "ready";

    private Button NeedsTime(Button control)
    {
        timedActions.RemoveAll(item => !item.TryGetTarget(out _));
        timedActions.Add(new(control));
        control.IsEnabled = ClockReady;
        return control;
    }

    private InfoBar PairingClock()
    {
        var notice = new InfoBar { IsClosable = false };
        pairingTime = new(notice);
        UpdateClockNotice(notice, true);
        return notice;
    }

    private void ShowClock(JsonNode? value)
    {
        clockStatus = value;
        launch.Clock(value.Str("status"));
        foreach (var item in timedActions)
            if (item.TryGetTarget(out var control)) control.IsEnabled = ClockReady;
        RefreshClock();
    }
    private void RefreshClock()
    {
        UpdateClockNotice(ClockNotice, !closed && !stopped && !locking && !lockedByOS &&
            (Online ? section == "profile" : state != null && !state.Bool("corrupt")));
        if (pairingTime?.TryGetTarget(out var notice) == true) UpdateClockNotice(notice, true);
    }
    private void UpdateClockNotice(InfoBar bar, bool visible)
    {
        bar.IsOpen = visible && !ClockReady;
        if (!bar.IsOpen) return;
        var status = clockStatus.Str("status");
        long tenths = clockStatus.Num("offsetTenths");
        string seconds = Math.Abs(tenths / 10d).ToString("F1", DisplayCulture);
        bar.Severity = status is "offset" or "unavailable" ? InfoBarSeverity.Warning : InfoBarSeverity.Informational;
        bar.Message = status switch
        {
            "offset" => T($"本机时间比网络时间{(tenths < 0 ? "慢" : "快")}约 {seconds} 秒。请同步时钟，偏差在 2 秒内即可登录或授权设备。",
                $"Your clock is about {seconds} s {(tenths < 0 ? "behind" : "ahead")}. Sync it to within 2 seconds to sign in or pair devices."),
            "unavailable" => T("暂时无法校时。请确认网络允许 NTP（UDP 123）。登录与设备授权将等待校时成功，应用会自动重试。",
                "Can't check the clock. Allow NTP (UDP 123) for sign-in and pairing. Chirp will retry automatically."),
            _ => T("正在核对系统时间…", "Checking system time…")
        };
        var key = status + Language;
        if (!Equals(bar.Tag, key))
        {
            bar.Tag = key;
            bar.Content = status == "offset" ? Identify(new HyperlinkButton
            {
                Content = T("打开日期和时间设置", "Open Date & time settings"),
                NavigateUri = new Uri("ms-settings:dateandtime")
            }, "OpenTimeSettings") : null;
            bar.ActionButton = status == "checking" ? null : Identify(ActionButton(T("重新校验", "Check again"),
                async () => await Rpc("retryClock")), "RetryNetworkClock");
        }
        if (bar.ActionButton != null) bar.ActionButton.IsEnabled = clockStatus.Bool("retry");
    }
}
