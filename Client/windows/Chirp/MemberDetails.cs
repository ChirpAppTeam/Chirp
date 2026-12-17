using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private Button MemberInfoButton(string id, string name, JsonNode? message = null)
    {
        var host = new Border();
        var flyout = new Flyout
        {
            Content = host, FlyoutPresenterStyle = Design("ChirpMemberFlyout"),
            ShouldConstrainToRootBounds = false
        };
        var size = message == null ? 32 : 28;
        var info = new Button
        {
            Style = Design("ChirpTool"), Content = Glyph("\uE946", size / 2), ContextFlyout = flyout,
            Width = size, Height = size, MinHeight = size
        };
        info.Click += (_, _) => { if (info.IsLoaded) flyout.ShowAt(info); };
        Label(info, name + " · " + (message == null ? T("成员信息", "Member details") :
            T("发送时的设备与接收范围", "Devices and recipients at send time")));

        // Rebuild only on open. Chat cells can be recycled, and the roster can
        // change while a card stays visible or its details are open.
        DispatcherTimer? timer = null;
        flyout.Opening += (_, _) =>
        {
            var entry = Entry;
            var owner = sessionNumber;
            bool InRoom() => owner == sessionNumber && entry != "" && entry == Entry && Online &&
                section == "stage" && call.Bool("formal") && info.IsLoaded;
            JsonNode? Peer() => !InRoom() ? null : message != null ? ChatAccess.CurrentAuthor(call, message) :
                call.Rows("peers").FirstOrDefault(p => p.Str("id") == id && p.Bool("formal") && p.Bool("confirmed"));

            var live = Peer();
            var panel = Identify(Stack(), "MemberDetails");
            var scroll = Scroll(panel);
            scroll.Width = Math.Clamp(XamlRoot.Size.Width - 72, 160, 336);
            scroll.MaxHeight = Math.Clamp(XamlRoot.Size.Height - 84, 220, 560);
            host.Child = scroll;
            var refresh = BuildMemberDetails(panel, live, message, Peer, flyout);
            refresh(live);
            timer?.Stop();
            timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
            timer.Tick += (_, _) =>
            {
                var current = Peer();
                if (!InRoom() || (message == null && live != null && current == null)) flyout.Hide();
                else refresh(current);
            };
            timer.Start();
        };
        flyout.Closed += (_, _) =>
        {
            timer?.Stop();
            timer = null;
            host.Child = null;
        };
        info.Unloaded += (_, _) => flyout.Hide();
        return info;
    }

    private static Expander DetailSection(string title, string icon, FrameworkElement content, string id)
    {
        var mark = Glyph(icon);
        mark.Style = Design("ChirpQuietIcon");
        var header = Line(Text(title), mark);
        header.ColumnSpacing = 10;
        return Identify(Disclosure(header, content, title), id);
    }

    private Grid MemberHeading(JsonNode person, TextBlock status, FrameworkElement trailing)
    {
        var name = Heading(MemberName(person), 18);
        name.MaxLines = 2;
        name.TextTrimming = TextTrimming.CharacterEllipsis;
        ToolTipService.SetToolTip(name, name.Text);
        var profile = Stack(name, status);
        profile.Spacing = 3;
        return Line(WithActions(profile, trailing, 212), Portrait(person, 48));
    }

    private void ShowMemberTrust(TextBlock text, JsonNode member)
    {
        var trust = member.Str("trust");
        text.Style = Design(trust switch
        {
            "verified" => "ChirpMintText", "blocked" => "ChirpDanger",
            "newDevice" or "seen" => "ChirpAmberText", _ => "ChirpSecondary"
        });
        text.Text = trust switch
        {
            "self" => T("我的设备", "My device"),
            "verified" => T("你已核验这台设备", "Verified by you"),
            "seen" => T("你还未核验", "Not yet verified"),
            _ => Trust(trust)
        };
    }

    private Action<JsonNode?> BuildMemberDetails(StackPanel panel, JsonNode? live, JsonNode? message,
        Func<JsonNode?> peer, Flyout flyout)
    {
        var person = message == null ? live : message["author"];
        var checkHost = new Grid();
        var description = Secondary("");
        if (message != null) panel.Children.Add(Secondary(T("发送时的设备", "Device at send time")));
        if (person != null)
        {
            ShowMemberTrust(description, person);
            panel.Children.Add(MemberHeading(person, description, PlatformBadge(person)));
        }
        else panel.Children.Add(Secondary(T("暂无设备信息", "Device details unavailable")));

        Expander? identity = null;
        if (person != null)
        {
            var fields = DeviceFields(person, includeFingerprint: false);
            if (person.Str("fingerprint") != "")
                fields.Children.Insert(0, Identify(CodeField(T("设备指纹", "Device fingerprint"), person.Str("fingerprint")), "MemberFingerprint"));
            if (person.Str("name") is { Length: > 0 } nickname)
                fields.Children.Insert(0, Caption(T("站点昵称", "Site nickname"), nickname, 14));
            identity = DetailSection(T("设备指纹与账号", "Device and account"), "\uE946", fields, "MemberIdentity");
        }
        // Message identity and audience always come from the original snapshot.
        // Only the separate call controls follow the current roster.
        if (message != null)
        {
            if (identity != null) panel.Children.Add(identity);
            var audience = message.Rows("audience").ToArray();
            var label = T($"接收范围 · {audience.Length} 人", $"Recipients · {audience.Length}");
            panel.Children.Add(DetailSection(label, "\uE716", RecipientPanel(audience), "MessageDevices"));
        }
        Action<JsonNode>? refreshAudio = null;
        var current = Stack();
        if (live != null && !live.Bool("self"))
        {
            if (message != null) current.Children.Add(Heading(T("当前通话", "Current call"), 15));
            current.Children.Add(checkHost);
            var audioPanel = MemberAudio(live.Str("id"), peer);
            refreshAudio = audioPanel.Refresh;
            current.Children.Add(audioPanel.View);
            panel.Children.Add(current);
        }
        if (message == null && identity != null) panel.Children.Add(identity);

        // Keep the exact invite bound to the button. A queued Review click
        // must never become a new outgoing verification after an update.
        (string Token, string Invitation, CheckAction Action) shown = default;
        void Refresh(JsonNode? member)
        {
            if (refreshAudio == null) return;
            current.Visibility = Visible(member != null);
            if (member == null) return;
            refreshAudio(member);
            if (message == null) ShowMemberTrust(description, member);
            var invite = IdentityDirectory.InvitationFor(IdentityDirectory.Invitations(call, lobby), member);
            var kind = CheckActionFor(member, invite);
            checkHost.Visibility = Visible(CanCheck(member));
            var key = (member.Str("verification"), invite.Str("id"), kind);
            if (shown == key) return;
            shown = key;
            checkHost.Children.Clear();
            var check = Identify(CheckButton(member, kind, () =>
            {
                flyout.Hide();
                return CheckMember(member, invite);
            }), "CheckDevice_" + member.Str("id"));
            checkHost.Children.Add(WideAccessButton(check, 40));
        }
        return Refresh;
    }
}
