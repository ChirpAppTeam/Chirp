using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private readonly RoomHistory roomHistory = new();
    private RoomSecurity securityView = RoomSecurity.Pending;
    private SecurityStrip? announcement;
    private Action? verificationProgressChanged;
    private sealed record SecurityStrip(Border Bar, FontIcon Icon, TextBlock Title);

    private string DeviceDescription(JsonNode person)
    {
        var trust = Trust(person.Str("trust"));
        var siteName = person.Str("name");
        if (siteName == "") return trust;
        return IdentityDirectory.PrivateLabel(person) != ""
            ? T($"私人备注 · {trust} · 站点昵称 {siteName}", $"Private label · {trust} · Site name {siteName}")
            : T($"站点昵称 · {trust}", $"Site name · {trust}");
    }

    private string PairText(PairStatus status) => status switch
    {
        PairStatus.Complete => T("已双向核验", "Mutually verified"),
        PairStatus.CheckDevice => T("待你核验", "Needs your verification"),
        PairStatus.WaitingForPeer => T("你已核验，等待对方核验", "Verified here, waiting for them"),
        PairStatus.Incomplete => T("尚未完成", "Incomplete"),
        _ => T("等待确认", "Awaiting confirmation")
    };

    private string SecurityTitle => securityView.Level switch
    {
        "unsafe" => T("安全异常", "Security issue"),
        "solo" => T("仅你一人", "Only you"),
        "limited" => T("安全等级受限", "Limited security"),
        "verified" => T("安全等级已就绪", "Security ready"),
        _ when roomHistory.Changed => T("名单已变，正在确认", "Members changed"),
        _ => T("正在确认核验状态", "Checking verification")
    };

    private string SecurityCount => securityView.Total == 0 ? "" :
        T($"已核验 {securityView.Done}/{securityView.Total} 对", $"{securityView.Done}/{securityView.Total} pairs verified");

    private string SecurityAdvice() => securityView.Level switch
    {
        "unsafe" => T("无法确认成员身份、授权或核验报告。请停止交流，离开后检查设备和授权。",
            "A device, authorization or verification report couldn’t be validated. Stop sharing, leave and check devices and access."),
        "solo" => T("其他人加入后，你们可以在这里核对安全码，确认彼此的身份。",
            "Once someone joins, you can compare security codes here to confirm each other’s identity."),
        "limited" => (HasPermit ? T("通话已端到端加密。", "The call is end-to-end encrypted. ") : "") +
            T("部分成员尚未互验。请先核对安全码，再谈敏感内容。",
              "Avoid sensitive topics until everyone has compared security codes."),
        "verified" => T("所有成员都已互相核验当前设备，无需再次核验。", "Everyone has verified each other’s current devices. No further checks are needed."),
        _ when roomHistory.Changed => T("成员名单已变。确认核验结果前，请避免交流敏感内容。",
            "Room membership has changed. Avoid sensitive topics until verification is confirmed."),
        _ => T("正在等待核验结果。确认前请避免交流敏感内容。", "Waiting for verification results. Avoid sensitive topics for now.")
    };

    private string SecurityGlyph => securityView.Level switch
    {
        "unsafe" => "\uE783", "verified" => "\uEA18", "limited" => "\uE7BA",
        "solo" => "\uE77B", _ => roomHistory.Changed ? "\uE7BA" : "\uE823"
    };

    private static void Announce(TextBlock element, string message)
    {
        if (element.Text == message) return;
        element.Text = message;
        if (element.IsLoaded)
            FrameworkElementAutomationPeer.FromElement(element)?.RaiseAutomationEvent(AutomationEvents.LiveRegionChanged);
    }

    private SecurityStrip BuildSecurityStrip()
    {
        var title = Identify(Heading("", 14), "RoomSecurity");
        AutomationProperties.SetLiveSetting(title, AutomationLiveSetting.Polite);
        var icon = Glyph("", 16);
        var action = T("查看安全状态", "View security status");
        var progress = Identify(ActionButton(action, ShowSecurity), "VerificationProgress");
        progress.Style = Design("ChirpSecurityAction");
        var caption = (TextBlock)progress.Content;
        var link = Line(caption, trailing: Glyph("\uE76C", 12));
        progress.Content = link;
        ToolTipService.SetToolTip(progress, action);
        var line = Line(title, icon, progress);
        var bar = new Border
        {
            Child = line, HorizontalAlignment = HorizontalAlignment.Stretch,
            CornerRadius = new CornerRadius(0), Padding = new Thickness(20, 5, 10, 5)
        };
        bar.SizeChanged += (_, args) =>
        {
            var width = args.NewSize.Width / systemUI.TextScaleFactor;
            var narrow = width < (english ? 370 : 300);
            line.ColumnSpacing = narrow ? 7 : 10;
            caption.Text = narrow ? T("安全状态", "Security") : action;
            caption.Visibility = Visible(width >= (english ? 290 : 235));
            link.ColumnSpacing = caption.Visibility == Visibility.Visible ? 6 : 0;
        };
        return new(bar, icon, title);
    }

    private JsonNode? displayedSecurity;
    private long nextEvidence;
    private void RefreshSecurity()
    {
        var view = displayedSecurity = CurrentCall;
        var now = AudioService.Now;
        securityView = RoomSecurity.Read(view, now);
        roomHistory.Observe(sessionNumber, view, securityView);
        nextEvidence = long.MaxValue;
        void Check(long until)
        {
            if (until > now) nextEvidence = Math.Min(nextEvidence, until);
        }
        Check(view.Num("deadline"));
        Check(view.Num("roundDeadline"));
        Check(view.Num("authorizationDeadline"));
        Check((view?["security"]).Num("deadline"));
        foreach (var p in view.Rows("peers"))
        {
            Check(p.Num("verificationDeadline"));
            Check(p.Num("audioDeadline"));
        }
        var limited = view.Bool("formal") && securityView.Level == "limited";
        // The return shortcut scopes the standard button palette to yellow.
        var style = Design(limited ? "DefaultButtonStyle" : "AccentButtonStyle");
        if (ReturnCall.Style != style) ReturnCall.Style = style;
        verificationProgressChanged?.Invoke();
    }

    private void RenderSecurity()
    {
        if (announcement is not { } ui) return;
        ui.Bar.Visibility = Visible(call.Bool("formal"));
        if (!call.Bool("formal")) return;
        StyleSecurity(ui);
        if (ui.Bar.IsLoaded && Dialogs.NoticeFor(XamlRoot) == null) Announce(ui.Title, SecurityTitle);
        else ui.Title.Text = SecurityTitle;
    }

    private void StyleSecurity(SecurityStrip ui)
    {
        var tone = securityView.Level switch
        {
            "limited" => "Amber", "unsafe" => "Rose", "verified" => "Mint",
            "pending" when roomHistory.Changed => "Amber", _ => ""
        };
        if (ui.Icon.Glyph == SecurityGlyph && ui.Title.Tag as string == tone) return;
        ui.Title.Tag = tone;
        ui.Bar.Style = Design(tone == "" ? "ChirpInset" : $"Chirp{tone}Tile");
        ui.Title.Style = Design(tone == "" ? "ChirpHeading" : $"Chirp{tone}Text");
        ui.Icon.Style = Design(tone == "" ? "ChirpQuietIcon" : $"Chirp{tone}Icon");
        ui.Icon.Glyph = SecurityGlyph;
    }

    private FrameworkElement VerificationRow(JsonNode peer, string name, PairStatus state, CheckAction kind, Func<Task> select)
    {
        var id = peer.Str("id");
        var status = kind switch
        {
            CheckAction.Accept => T("邀请你核验", "Invited you to verify"),
            CheckAction.Resume => T("核验进行中", "Verification in progress"),
            _ => PairText(state)
        };
        var detail = Identify(Secondary(status), "PairState_" + id);
        var text = Stack(Heading(name, 15), detail);
        text.Spacing = 2;
        var profile = Line(text, Portrait(peer, 36));
        profile.ColumnSpacing = 10;
        var device = DeviceDescription(peer) + " · " + Short(peer.Str("fingerprint"));
        ToolTipService.SetToolTip(profile, device);
        var action = Identify(CheckButton(peer, kind, select), "ProgressCheck_" + id);
        action.Visibility = Visible(CanCheck(peer));
        action.MinWidth = 112;
        action.Padding = new Thickness(12, 6, 12, 6);
        AutomationProperties.SetHelpText(action, $"{status} · {device}");
        return WithActions(profile, action, english ? 320 : 265);
    }

    private static void AddVerificationRow(StackPanel list, FrameworkElement row)
    {
        if (list.Children.Count != 0) list.Children.Add(Rule());
        list.Children.Add(row);
    }

    private async Task ShowSecurity()
    {
        if (!call.Bool("formal") || roomDialog != null) return;
        var owner = sessionNumber;
        var entry = Entry;
        var title = Identify(Heading("", 17), "ProgressLevel");
        var count = Identify(Secondary(""), "VerificationCount");
        AutomationProperties.SetLiveSetting(title, AutomationLiveSetting.Polite);
        AutomationProperties.SetLiveSetting(count, AutomationLiveSetting.Polite);
        var icon = Glyph("", 18);
        var advice = Identify(Secondary(""), "VerificationAdvice");
        var summary = Stack(WithActions(Line(title, icon), count, english ? 300 : 240), advice);
        summary.Spacing = 6;
        var card = new Border
        {
            Child = summary, HorizontalAlignment = HorizontalAlignment.Stretch,
            Padding = new Thickness(14, 12, 14, 12), CornerRadius = new CornerRadius(12)
        };
        var overview = new SecurityStrip(card, icon, title);
        var mine = Identify(Stack(), "MyVerification");
        var verified = Stack();
        var verifiedTitle = Text("", 14, "ChirpHeading");
        var verifiedGroup = Identify(Disclosure(verifiedTitle, verified, ""), "VerifiedMembers");
        var others = Identify(Stack(), "OtherPairs");
        var othersTitle = Text("", 14, "ChirpHeading");
        var othersGroup = Identify(Disclosure(othersTitle, others, ""), "OtherPairsSummary");
        var panel = Stack(card, mine, verifiedGroup, othersGroup);
        var box = Dialogs.Box(XamlRoot, T("房间安全状态", "Room security status"), panel, T("关闭", "Close"),
            minWidth: 448, compactPadding: true);
        box.StretchCloseButton = true;
        roomDialog = box;
        Func<Task>? selected = null;
        Task Select(Func<Task> command)
        {
            selected = command;
            box.Hide();
            return Task.CompletedTask;
        }
        string stamp = "";
        var seenInvites = new HashSet<string>();
        bool ready = false;
        void Update()
        {
            if (Entry != entry || sessionNumber != owner || !call.Bool("formal"))
            {
                if (box.IsLoaded) box.Hide();
                return;
            }
            StyleSecurity(overview);
            count.Style = advice.Style = title.Style;
            advice.FontWeight = Microsoft.UI.Text.FontWeights.Normal;
            Announce(title, SecurityTitle);
            Announce(count, SecurityCount);
            count.Visibility = Visible(securityView.Total > 0);
            advice.Text = SecurityAdvice();
            var incoming = IdentityDirectory.Invitations(call, lobby);
            var view = securityView;
            var next = VerificationStamp(incoming);
            if (stamp == next) return;
            stamp = next;
            var focused = FocusedItem(panel);
            mine.Children.Clear();
            verified.Children.Clear();
            others.Children.Clear();
            if (!ready && view.Level == "verified") verifiedGroup.IsExpanded = othersGroup.IsExpanded = false;
            ready = view.Level == "verified";
            verifiedGroup.Visibility = Visibility.Collapsed;
            othersGroup.Visibility = Visible(view.Others.Length > 0);
            mine.Visibility = Visibility.Visible;
            if (view.Level == "unsafe")
            {
                mine.Children.Add(Identify(DestructiveButton(T("离开房间", "Leave room"), () => Select(Leave)), "SecurityLeave"));
                return;
            }

            // Distinguish duplicate display names without putting device IDs on every row.
            var duplicates = call.Rows("peers").GroupBy(MemberName).Where(g => g.Count() > 1)
                .Select(g => g.Key).ToHashSet();
            string Person(JsonNode p) => duplicates.Contains(MemberName(p))
                ? MemberName(p) + " · " + Short(p.Str("fingerprint"), 8) : MemberName(p);

            var tasks = Stack();
            tasks.Spacing = 10;
            int completed = 0;
            var members = view.Mine.Select(pair => pair.Second);
            // A valid invitation can precede the first set of pair reports.
            if (view.Mine.Length == 0)
                members = IdentityDirectory.RoomTargets(call).Where(p =>
                    Resumable(p) || IdentityDirectory.InvitationFor(incoming, p) != null);
            var rows = members.Select(peer =>
            {
                var invite = IdentityDirectory.InvitationFor(incoming, peer);
                return (peer, invite, kind: CheckActionFor(peer, invite));
            });
            foreach (var (peer, invite, kind) in rows.OrderBy(row => row.kind))
            {
                // Invitations and resumable checks must never disappear inside a closed group.
                var status = view.With(peer.Str("id"))?.Status ?? PairStatus.Pending;
                bool fold = status == PairStatus.Complete && kind == CheckAction.Repeat;
                if (fold) completed++;
                var row = VerificationRow(peer, Person(peer), status, kind, () => Select(() => CheckMember(peer, invite)));
                if (kind == CheckAction.Accept && seenInvites.Add(invite.Str("id")))
                    row.Loaded += (_, _) => row.StartBringIntoView();
                AddVerificationRow(fold ? verified : tasks, row);
            }
            if (tasks.Children.Count > 0) mine.Children.Add(tasks);
            else if (view.AllMine && !ready)
                mine.Children.Add(Identify(Text(T("你已与所有成员完成核验", "You’ve verified with everyone.")), "MyVerificationComplete"));
            else mine.Visibility = Visibility.Collapsed;
            verifiedTitle.Text = T($"已核验成员（{completed}）", $"Verified members ({completed})");
            AutomationProperties.SetName(verifiedGroup, verifiedTitle.Text);
            verifiedGroup.Visibility = Visible(completed > 0);
            if (focused.Length > 0) RestoreItem(panel, focused);
            if (view.Others.Length == 0) return;
            var incomplete = view.Others.Count(p => p.Status == PairStatus.Incomplete);
            var pending = view.Others.Count(p => p.Status == PairStatus.Pending);
            var heading = T("其他成员之间", "Other members");
            if (incomplete > 0) heading += T($" · {incomplete} 对未完成", $" · {incomplete} incomplete");
            if (pending > 0) heading += T($" · {pending} 对待确认", $" · {pending} pending");
            if (incomplete + pending == 0) heading += T(" · 已全部核验", " · All verified");
            othersTitle.Text = heading;
            AutomationProperties.SetName(othersGroup, heading);
            foreach (var pair in view.Others.OrderBy(p => p.Status == PairStatus.Complete))
                AddVerificationRow(others, WithActions(Text($"{Person(pair.First)}  /  {Person(pair.Second)}"),
                    Secondary(PairText(pair.Status)), 260));
        }
        try
        {
            Update();
            verificationProgressChanged = Update;
            await Dialogs.Show(box);
            RequireEntry(entry, owner);
        }
        finally { verificationProgressChanged = null; if (roomDialog == box) roomDialog = null; }
        if (selected != null) await selected();
    }
}
