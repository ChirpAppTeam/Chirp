using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private static ProgressRing RotationRing(double size) => new()
    {
        Style = Design("ChirpRotationRing"), IsIndeterminate = false, IsActive = true,
        Minimum = 0, Maximum = 1, Width = size, Height = size, IsHitTestVisible = false, IsTabStop = false
    };

    private RotationPresentation? RefreshRotation(long now)
    {
        var view = RotationPresentation.Read(call, now, routeSuspended || call.Bool("interrupted"));
        if (stageCountdown is { } ring)
        {
            // Keep the button available while the next valid schedule is pending.
            var fraction = view?.CountdownFraction;
            ring.IsIndeterminate = !fraction.HasValue;
            if (fraction.HasValue) ring.Value = fraction.Value;
        }
        return view;
    }

    private string RotationTime(long milliseconds) => milliseconds is > 0 and < 253402300800000
        ? DateTimeOffset.FromUnixTimeMilliseconds(milliseconds).ToLocalTime().ToString("yyyy-MM-dd  HH:mm:ss", DisplayCulture) : "—";

    private Task RoundDetails()
    {
        var subtitle = Secondary("");
        var title = Heading("", 26);
        var lease = Text("", 13, "ChirpAccent");
        subtitle.Style = title.Style = lease.Style = Design("ChirpOnCover");
        title.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
        var heading = Stack(subtitle, title, lease);
        heading.Spacing = 6;
        heading.VerticalAlignment = VerticalAlignment.Center;
        var banner = Cover(SceneFor(call.Str("room")), heading, 112);
        banner.CornerRadius = new CornerRadius(8);
        banner.SizeChanged += (_, args) => heading.Margin = new Thickness(0, 0, args.NewSize.Width * .31, 0);
        var stateHint = Secondary("");

        var ring = Identify(RotationRing(64), "RotationCountdown");
        var seconds = Text("", 21, "ChirpAccent");
        var unit = Secondary(T("秒", "sec"), 12);
        // The progress ring already announces the remaining time as one phrase.
        AutomationProperties.SetAccessibilityView(seconds, AccessibilityView.Raw);
        AutomationProperties.SetAccessibilityView(unit, AccessibilityView.Raw);
        seconds.HorizontalAlignment = unit.HorizontalAlignment = HorizontalAlignment.Center;
        var digits = Stack(seconds, unit);
        digits.Spacing = 0;
        var center = new Viewbox
        {
            Child = digits, MaxWidth = 44, MaxHeight = 42, IsHitTestVisible = false,
            StretchDirection = StretchDirection.DownOnly
        };
        var countdown = new Grid { Children = { ring, center } };
        var switching = Tile("\uE72C");
        switching.HorizontalAlignment = HorizontalAlignment.Center;
        var clock = new Grid { Width = 64, Children = { countdown, switching } };
        var estimate = Text("", 14, "ChirpAccent");
        var schedule = Secondary("");
        var next = Stack(Heading(T("下次换钥", "Next key rotation"), 16), estimate, schedule);
        next.Spacing = 4;
        next.VerticalAlignment = VerticalAlignment.Center;
        var upcoming = Identify(Line(next, clock), "NextRotation");
        var progress = Heading("", 15);
        var readiness = new ProgressBar();
        var confirmations = new ProgressBar();
        var readyValue = Text("", 13);
        var confirmedValue = Text("", 13);
        StackPanel Report(string label, TextBlock value, ProgressBar bar) => Stack(Line(Secondary(label), trailing: value), bar);
        var reports = Identify(Stack(progress, Report(T("就绪报告", "Ready reports"), readyValue, readiness),
            Report(T("密钥确认", "Key confirmations"), confirmedValue, confirmations),
            Secondary(T("这里显示服务器已收到的报告数。每台设备还需独立核验切换决定。",
                "These are reports received by the server. Each device still checks the switch independently."))), "RotationReports");
        static Grid History(string name, string glyph, Tone tone, TextBlock description, TextBlock time)
        {
            var copy = Stack(Heading(name, 16), description, time);
            copy.Spacing = 3;
            var icon = Tile(glyph, tone);
            icon.HorizontalAlignment = HorizontalAlignment.Center;
            return Line(copy, new Grid { Width = 64, Children = { icon } });
        }
        var switched = Secondary("");
        var reason = Text("");
        var last = Identify(History(T("上次换钥", "Last rotation"), "\uE8D7", Tone.Iris, reason, switched), "LastRotation");
        var established = Secondary("");
        var origin = Text("");
        var start = Identify(History(T("建立安全连接", "Secure connection established"), "\uE71B", Tone.Mint, origin, established), "RotationEstablished");
        var details = Stack(upcoming, reports, Rule(), last, start);
        var coverage = Stack(Heading(T("端到端加密范围", "End-to-end encryption"), 16),
            Text(T("语音、文字和附件内容", "Voice, text and attachment contents")),
            Secondary(T("语音通过组内认证。发言提示不能单独证明说话人的身份。",
                "Voice is authenticated within the group. A speaking indicator alone cannot establish who is talking.")));
        coverage.Spacing = 4;
        var encryption = Identify(Stack(coverage, Pill("Chirp V6 · MLS", Tone.Mint)), "EncryptionCoverage");
        var panel = Identify(Stack(banner, stateHint, details, Rule(), encryption), "RotationDetails");

        void UpdateReport(ProgressBar bar, TextBlock caption, string name, long value, long count, bool current)
        {
            bar.Maximum = Math.Max(1, count);
            bar.Value = current ? Math.Clamp(value, 0, count) : 0;
            caption.Text = current ? $"{value} / {count}" : "—";
            AutomationProperties.SetName(bar, name + "  " + (current ? caption.Text : T("同步中", "Updating")));
        }
        return ReadInCall(T("房间与换钥", "Room and keys"), panel, () =>
        {
            var now = AudioService.Now;
            var view = RefreshRotation(now);
            var status = call.Str("status");
            var lifetime = Math.Max(0, call.Num("deadline") - now) / 1000d;
            lease.Text = HasPermit ? T($"内容许可有效 · 余 {lifetime:0.0} 秒", $"Content permitted · {lifetime:0.0}s left") : Phase(call);
            details.Visibility = Visible(view != null);
            stateHint.Visibility = Visible(view == null);
            if (view is not { } timeline)
            {
                subtitle.Text = T("加密与换钥", "Encryption and keys");
                (title.Text, stateHint.Text) = status switch
                {
                    "verification" => (T("等待核验", "Waiting for verification"),
                        T("设备核验完成并建立安全连接后，将显示换钥明细。", "Details appear after verification and a secure connection.")),
                    "reserving" or "queued" or "preparing" or "checking" => (T("正在建立连接", "Connecting"),
                        T("正在为当前成员建立安全连接，新密钥尚未启用。", "Preparing the secure connection for current members. The new keys are not active yet.")),
                    _ => (T("暂未同步", "Awaiting an update"), T("等待下一份有效的换钥信息。", "Waiting for the next valid rotation update."))
                };
                return;
            }
            var sample = timeline.Sample;
            var number = sample.Num("Number");
            var members = sample.Num("Members");
            var interval = sample.Num("Interval") / 1000;
            subtitle.Text = timeline.Previous ? T("上次确认的密钥", "Last confirmed keys") : T("本机当前密钥", "Current local keys");
            title.Text = T($"第 {number} 轮 · {members} 人", $"Round {number} · {members} members");
            var fraction = timeline.CountdownFraction;
            countdown.Visibility = Visible(fraction.HasValue);
            estimate.Visibility = switching.Visibility = Visible(!fraction.HasValue);
            if (fraction.HasValue)
            {
                seconds.Text = timeline.Seconds.ToString(DisplayCulture);
                ring.Value = fraction.Value;
                AutomationProperties.SetName(ring, T($"距下次换钥约 {timeline.Seconds} 秒", $"Next key rotation in about {timeline.Seconds}s"));
            }
            else estimate.Text = timeline.Previous ? T("正在换钥，等待新许可", "Switching keys. Waiting for a new permit.") :
                T("等待切换", "Waiting for the switch");
            schedule.Text = T($"服务器计划每 {interval} 秒换钥一次", $"Scheduled every {interval} seconds");
            reports.Visibility = Visible(timeline.Reports);
            long target = sample.Num("TargetCount"), ready = sample.Num("Ready"), accepted = sample.Num("Accepted");
            progress.Text = !timeline.ConfirmedCounts ? T("正在同步换钥进度", "Updating rotation progress") :
                accepted == target ? T("已收齐确认，等待切换", "Confirmations complete. Waiting to switch.") :
                sample.Bool("VerifyReady") ? T("等待设备确认新密钥", "Waiting for key confirmations") :
                ready == target ? T("已收齐就绪报告", "All readiness reports received") :
                sample.Str("CandidateKind") == "add" ? T("正在为新成员准备密钥", "Preparing keys for a new member") :
                T("正在准备新密钥", "Preparing new keys");
            UpdateReport(readiness, readyValue, T("就绪报告", "Ready reports"), ready, target, timeline.ConfirmedCounts);
            UpdateReport(confirmations, confirmedValue, T("密钥确认", "Key confirmations"), accepted, target, timeline.ConfirmedCounts);
            last.Visibility = Visible(number > 1);
            reason.Text = sample.Str("Reason") switch
            {
                "initial_connection" => T("启用首轮密钥", "First keys activated"),
                "members_changed" => T("房间成员变化", "Membership changed"),
                "scheduled_rotation" => T("例行换钥", "Scheduled rotation"),
                _ => T("恢复通信换钥", "Recovery rotation")
            };
            switched.Text = RotationTime(sample.Num("Switched"));
            established.Text = RotationTime(sample.Num("Established"));
            origin.Text = number == 1 ? reason.Text : T("成员变化后重新计轮", "Counting restarts when membership changes");
        });
    }
}
