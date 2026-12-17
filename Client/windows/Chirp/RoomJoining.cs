using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private sealed record JoiningPanel(ScrollViewer View, TextBlock Title, TextBlock Hint, TextBlock Time,
        ProgressRing Spinner);

    private JoiningPanel BuildJoiningPanel()
    {
        var art = new Viewbox { Child = Illustration(Gull.Friends, 144) };
        var title = Identify(Heading("", 23), "JoinInstruction");
        AutomationProperties.SetLiveSetting(title, AutomationLiveSetting.Polite);
        var hint = Identify(Secondary("", 15), "JoinHint");
        var time = Identify(Secondary(""), "JoinTime");
        title.TextAlignment = hint.TextAlignment = time.TextAlignment = TextAlignment.Center;
        var copy = Stack(title, hint, time);
        copy.Spacing = 7;
        var spinner = new ProgressRing { Width = 30, Height = 30 };
        AutomationProperties.SetAccessibilityView(spinner, AccessibilityView.Raw);
        var cancel = Identify(QuietButton(T("取消加入", "Cancel joining"), Leave), "LeaveButton");
        cancel.HorizontalAlignment = HorizontalAlignment.Center;
        var body = Stack(art, copy, spinner, cancel);
        body.VerticalAlignment = VerticalAlignment.Center;
        body.MaxWidth = 460;
        var view = Scroll(new Grid { Children = { body } });
        view.VerticalContentAlignment = VerticalAlignment.Stretch;
        view.SizeChanged += (_, args) =>
        {
            var height = args.NewSize.Height;
            art.Visibility = Visible(height >= 310);
            art.Width = art.Height = Math.Clamp(height * .26, 76, 144);
            body.Spacing = height < 380 ? 10 : 18;
            body.Margin = new Thickness(18, 12, 18, height < 380 ? 12 : 36);
        };
        return new(view, title, hint, time, spinner);
    }

    private bool WaitingExpired => !call.Bool("formal") && call.Rows("waiting").Any(w =>
        w.Bool("self") && w.Str("id") == Entry && w.Num("remaining") <= AudioService.Now - roomSnapshotAt);

    private void RefreshJoiningPanel(JoiningPanel panel)
    {
        var request = call.Rows("waiting").FirstOrDefault(w => w.Bool("self") && w.Str("id") == Entry);
        var left = request.Num("remaining") - (AudioService.Now - roomSnapshotAt);
        var expired = WaitingExpired;
        var title = expired ? T("入房申请已过期", "Request expired") :
            call.Bool("retrying") || request.Bool("retrying") ? T("正在重试加入…", "Retrying…") : Phase(request ?? call);
        Announce(panel.Title, title);
        panel.Hint.Text = expired ? T("请回到房间列表重新加入。", "Join again from the room list.") :
            T("候场时无法收听或收发消息。", "Audio and messages are unavailable while waiting.") +
            (CanMute ? T("正式加入且语音就绪后将开麦。", " Your mic will turn on once admitted and connected.") :
                T("正式加入后麦克风将保持静音。", " Your mic will stay muted once admitted."));
        var timed = request.Bool("expiring") && !expired;
        panel.Time.Visibility = Visible(timed);
        if (timed) panel.Time.Text = T($"位置保留 {PanelTime(left)}", $"Place held for {PanelTime(left)}");
        panel.Spinner.IsActive = !expired;
        panel.Spinner.Visibility = Visible(!expired);
    }
}
