using System.Text;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private sealed class Exchange(int owner)
    {
        internal int Owner { get; } = owner;
        internal string Id = "";
        internal long Until;
        internal JsonNode? Early, Final;
        internal ContentDialog? Dialog;
        internal StackPanel? Body;
        internal TaskCompletionSource<bool>? Resume;
        internal bool Comparing, Confirming;
    }
    private Exchange? exchange;
    private string shownInvitation = "";

    private void UpdateInvitations()
    {
        var list = lobby.Rows("invitations").ToArray();
        if (!Online || list.Length == 0) FriendsItem.InfoBadge = null;
        else if (FriendsItem.InfoBadge is { } badge) badge.Value = list.Length;
        else FriendsItem.InfoBadge = new InfoBadge { Value = list.Length };
        var row = list.FirstOrDefault();
        if (!Online || row == null || exchange != null)
        {
            shownInvitation = "";
            Invitation.IsOpen = false;
            Invitation.ActionButton = null;
            return;
        }
        if (shownInvitation == row.Str("id")) return;
        shownInvitation = row.Str("id");
        Invitation.Message = T($"{MemberName(row)} 邀请你核验设备", $"{MemberName(row)} invited you to verify a device");
        Invitation.ActionButton = Identify(ActionButton(T("查看", "Review"), () => ReviewInvitation(row)), "ReviewInvitation");
        Invitation.IsOpen = true;
    }
    private static object InviteAction(JsonNode row, string action) => new
    {
        action, id = row.Str("id"), account = row.Str("account"), device = row.Str("device"), fingerprint = row.Str("fingerprint"),
        verification = row.Str("verification")
    };
    private async Task ReviewInvitation(JsonNode row)
    {
        if (exchange != null) throw new IOException("BUSY");
        // Bind an invitation opened from the global notice to the same
        // room request as one opened from the Friends list.
        if (row.Str("verification") == "" &&
            RoomVerificationTargets().FirstOrDefault(p => IdentityDirectory.SameDevice(p, row)) is { } match)
        {
            row = row.DeepClone();
            row["verification"] = match.Str("verification");
        }
        var panel = DeviceIdentity(row);
        panel.Children.Add(CodeField(T("邀请编号", "Invitation ID"), row.Str("id")));
        if (row.Str("verification") != "") panel.Children.Insert(0, Pill(T("当前房间待核验", "Room verification")));
        panel.Children.Insert(0, Text(T("只接受来自熟人的邀请，双方还要核对三组数字。", "Only accept invitations from people you know. Both of you will compare three groups of digits.")));
        var box = Dialogs.Box(XamlRoot, T("好友核验邀请", "Verification invitation"), panel, T("稍后", "Later"), T("开始核验", "Verify"), false);
        box.SecondaryButtonText = T("拒绝", "Decline");
        switch (await Dialogs.Show(box))
        {
            case ContentDialogResult.Primary:
                await StartVerification(InviteAction(row, "accept"));
                break;
            case ContentDialogResult.Secondary:
                await Rpc("startSAS", InviteAction(row, "decline"));
                break;
        }
    }
    private async Task ReceiveCode(bool pairing)
    {
        var input = new TextBox
        {
            Header = T("粘贴链接", "Paste a link"), MaxLength = 4096, IsSpellCheckEnabled = false, IsTextPredictionEnabled = false,
            PlaceholderText = pairing ? "chirp://pair?…" : "chirp://verify?…"
        };
        Identify(input, pairing ? "PairCode" : "VerificationCode");
        var scan = false;
        var import = false;
        var panel = Stack(Line(Text(pairing ?
            T("只读取你本人新设备上的配对码。批准后，新设备能登录你的账号。", "Use a code from your own new device only. Approval lets it sign in to your account.") :
            T("请使用朋友在「我的核验码」中提供的二维码。", "Use the QR code from your friend's My verification code screen.")),
            Tile(pairing ? "\uE8EA" : "\uE716", pairing ? Tone.Iris : Tone.Mint)), input);
        var box = Dialogs.Box(XamlRoot, pairing ? T("授权新设备", "Authorize new device") : T("核验好友设备", "Verify a friend's device"),
            panel, T("取消", "Cancel"), T("查看", "Review"));
        input.TextChanged += (_, _) => box.IsPrimaryButtonEnabled = !string.IsNullOrWhiteSpace(input.Text);
        box.IsPrimaryButtonEnabled = false;
        panel.Children.Add(Divider(T("或使用二维码", "Or use a QR code")));
        panel.Children.Add(AccessPair(
            Identify(ActionButton(T("用摄像头扫描", "Scan with camera"), () =>
            {
                scan = true;
                box.Hide();
                return Task.CompletedTask;
            }, glyph: "\uE722"), "ScanPeerCode"),
            Identify(ActionButton(T("导入图片", "Open image"), () =>
            {
                import = true;
                box.Hide();
                return Task.CompletedTask;
            }, glyph: "\uEB9F"), "OpenPeerImage")));
        var choice = await Dialogs.Show(box);
        var value = scan ? await CameraCode() : import ? await ImageCode() :
            choice == ContentDialogResult.Primary ? input.Text.Trim() : null;
        if (value == null) return;
        if (!value.StartsWith(pairing ? "chirp://pair?" : "chirp://verify?", StringComparison.Ordinal))
            throw new IOException("WRONG_CODE_KIND");
        await InspectPeer(value);
    }
    private async Task InspectPeer(string link)
    {
        var peer = await Rpc("inspectPeer", new { link }) ?? throw new IOException("WRONG_CODE_KIND");
        var pairing = peer.Str("purpose") == "issuer";
        var panel = pairing ? Stack(Heading(MemberName(me), 18), CodeField(T("本人的账号", "Your account"), CurrentUser),
            CodeField(T("新设备候选摘要", "New device candidate digest"), peer.Str("fingerprint")),
            Text(T("请确认设备由你本人控制。接下来需要在两台设备上核对数字。", "Make sure this is your device. Both devices will ask you to compare digits."))) : DeviceIdentity(peer);
        if (await Ask(pairing ? T("核对新设备", "Check new device") : T("核对好友", "Check friend"), panel, T("开始核验", "Verify"), true))
            await StartVerification(new { action = peer.Str("purpose"), link });
    }
    private async Task VerifyPerson(JsonNode person, bool byAccount = false)
    {
        var account = person.Str("account");
        var device = byAccount ? "" : person.Str("device").Length > 0 ? person.Str("device") : person.Str("id");
        var fingerprint = byAccount ? "" : person.Str("fingerprint");
        var verification = person.Str("verification");
        if (verification.Length > 0)
        {
            var matching = lobby.Rows("invitations").Where(row => IdentityDirectory.SameDevice(person, row)).ToArray();
            if (matching.Length == 1)
            {
                var incoming = matching[0].DeepClone();
                incoming["verification"] = verification;
                await ReviewInvitation(incoming);
                return;
            }
        }
        var panel = byAccount ? Stack(Line(Caption(MemberName(person), T("邀请对方当前登录的设备", "Invite the currently signed-in device")), Portrait(person)),
            CodeField(T("账号编号", "Account ID"), account)) : DeviceIdentity(person);
        if (await Ask(T("发起好友核验", "Verify a friend"), panel, T("发送邀请", "Invite"), true))
            await StartVerification(new { action = "friend", account, device, fingerprint, verification });
    }
    private async Task SaveCode(string code, bool pairing, Exchange? source = null)
    {
        var owner = sessionNumber;
        var path = await Dialogs.Save(Owner, pairing ? "Chirp-pair.png" : "Chirp-verify.png", ".png");
        RequireSession(owner);
        if (source != null && (source != exchange || source.Comparing || source.Final != null || source.Until <= AudioService.Now)) return;
        if (path == null) return;
        if (!Path.GetExtension(path).Equals(".png", StringComparison.OrdinalIgnoreCase)) throw new IOException("FILE_WRITE_FAILED");
        await SaveNew(path, Dialogs.QrBytes(code));
        Notice(T("二维码已保存", "QR code saved"), InfoBarSeverity.Success);
    }

    private async Task StartVerification(object args)
    {
        if (exchange != null) throw new IOException("BUSY");
        var flow = exchange = new Exchange(sessionNumber);
        UpdateInvitations();
        RefreshLobby(true);
        RefreshStage();
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(500) };
        try
        {
            var started = await Rpc("startSAS", args) ?? throw new IOException("VERIFICATION_ENDED");
            while (started["conflict"] != null)
            {
                var reason = started.Num("conflict") == 0
                    ? T("对方正在核验其他设备。可以稍后重新发送邀请。", "The other person is busy verifying a device. You can try again later.")
                    : T("有多份匹配的邀请。请回到核验请求核对邀请编号，或稍后重试。", "Several invitations match. Check the invitation ID in Requests or try again later.");
                if (!await Ask(T("核验邀请", "Verification invitation"), Text(reason), T("重新邀请", "Invite again"), true)) return;
                RequireSession(flow.Owner);
                if (flow != exchange) return;
                started = await Rpc("startSAS", args) ?? throw new IOException("VERIFICATION_ENDED");
            }
            if (started["incoming"] is { } invitation)
            {
                exchange = null;
                UpdateInvitations();
                RefreshLobby(true);
                await ReviewInvitation(invitation);
                return;
            }
            flow.Id = started.Str("id");
            flow.Until = started.Num("deadline");
            var purpose = started.Str("purpose");
            var title = purpose switch
            {
                "candidate" => T("配对这台电脑", "Pair this PC"),
                "issuer" => T("授权新设备", "Authorize new device"),
                _ => T("核验好友设备", "Verify a friend's device")
            };
            var ttl = Secondary("");
            var body = flow.Body = Stack();
            var pairingThisPC = purpose == "candidate";
            if (pairingThisPC)
            {
                var code = started.Str("qr");
                var image = await Dialogs.Qr(code);
                RequireSession(flow.Owner);
                Label(image, T("本机配对码", "Pairing code for this device"));
                var instructions = Secondary(T("打开本人已登录设备上的「授权新设备」扫描。", "Scan with Authorize new device on your signed-in device."));
                instructions.TextAlignment = TextAlignment.Center;
                body.Children.Add(QrSurface(image, instructions));
                var saveButton = ActionButton(T("保存配对码为 PNG", "Save code as PNG"), () => SaveCode(code, true, flow), glyph: "\uE74E");
                saveButton.HorizontalAlignment = HorizontalAlignment.Center;
                body.Children.Add(saveButton);
                body.Children.Add(CodeField(T("本机候选摘要", "This device's candidate digest"), started.Str("fingerprint"), centerContent: true));
            }
            else
            {
                var received = started.Bool("accepted");
                body.Children.Add(Caption(received ? T("已接受邀请，正在核验", "Invitation accepted") : T("等待对方加入", "Waiting for the other device"),
                    T("请保持双方在线，直到完成核验。", "Keep both devices online until verification finishes.")));
                if (purpose == "friend")
                {
                    var account = Short(started.Str("account"));
                    var invitationId = Short(flow.Id);
                    body.Children.Add(Card(Caption(T($"对方账号 {account}", $"Account {account}"),
                        T($"邀请编号 {invitationId}", $"Invitation ID {invitationId}"))));
                    if (!received)
                        body.Children.Add(Secondary(T("等待回应期间无法核验其他设备，取消即可撤回邀请。", "You can verify one device at a time. Cancel to withdraw this invitation.")));
                }
            }
            body.Children.Add(new ProgressBar { IsIndeterminate = true });
            // Leave room for two rows of six digest groups even with short scan instructions.
            var dialog = flow.Dialog = Dialogs.Box(XamlRoot, title, body, T("取消核验", "Cancel verification"),
                minWidth: pairingThisPC ? 424 : Dialogs.DefaultMinWidth);
            TimedTitle(dialog, title, ttl);
            var boundEntry = started.Str("entry");
            var boundToken = started.Str("verification");
            if (boundEntry != "") dialog.SecondaryButtonText = T("收起核验", "Keep in background");
            dialog.Opened += (_, _) =>
            {
                if (exchange != flow || flow.Final != null || AudioService.Now >= flow.Until) dialog.Hide();
            };
            void Countdown()
            {
                var now = AudioService.Now;
                var left = Math.Max(0, flow.Until - now);
                var clock = PanelTime(left);
                ttl.Style = Design(left <= 30000 ? "ChirpDanger" : "ChirpSecondary");
                ttl.Text = T($"核验剩余 {clock}", $"Verification · {clock} left");
                if (boundToken != "" && boundEntry == Entry && IdentityDirectory.RoomExpiry(call, now - roomSnapshotAt, boundToken) is long remaining)
                    ttl.Text += T($"  ·  入房申请剩余 {PanelTime(remaining)}", $"  ·  Join request expires in {PanelTime(remaining)}");
                if (flow.Resume != null)
                {
                    var phase = flow.Confirming ? T("等待对方确认", "Waiting for confirmation") :
                        flow.Comparing ? T("请核对三组数字", "Ready to compare digits") : T("等待对方加入", "Waiting for the other device");
                    VerificationNotice.Message = $"{phase}  ·  {ttl.Text}";
                }
                if (left == 0 || boundEntry != "" && boundEntry != Entry)
                {
                    flow.Resume?.TrySetResult(false);
                    if (dialog.IsLoaded) dialog.Hide();
                }
            }
            timer.Tick += (_, _) => Countdown();
            timer.Start();
            if (flow.Early != null) VerificationEvent(flow.Early);
            while (flow.Final == null && flow == exchange && AudioService.Now < flow.Until)
            {
                if (boundEntry != "") RequireEntry(boundEntry, flow.Owner);
                Countdown();
                var choice = await Dialogs.Show(dialog, reusable: boundEntry != "");
                if (flow.Final != null || choice != ContentDialogResult.Secondary || boundEntry == "") break;
                RequireEntry(boundEntry, flow.Owner);
                var resume = flow.Resume = new(TaskCreationOptions.RunContinuationsAsynchronously);
                UpdateProgress();
                VerificationNotice.ActionButton = Identify(ActionButton(T("继续核验", "Resume verification"), () =>
                {
                    if (flow == exchange && flow.Final == null && CanShowDialog && Dialogs.NoticeFor(XamlRoot) == null)
                        resume.TrySetResult(true);
                    return Task.CompletedTask;
                }), "ResumeVerification");
                VerificationNotice.IsOpen = true;
                Countdown();
                NoticeList.ChangeView(null, 0, null, true);
                var reopen = await resume.Task;
                if (exchange != flow) return;
                ClearVerificationNotice();
                flow.Resume = null;
                UpdateProgress();
                if (!reopen) break;
            }
            timer.Stop();
            RequireSession(flow.Owner);
            var last = flow.Final;
            if (last == null && AudioService.Now >= flow.Until) throw new IOException("VERIFICATION_ENDED");
            if (last is null) return;
            if (last.Str("stage") == "failed") throw new IOException(last.Str("error"));
            if (last.Str("stage") != "complete") return;
            if (purpose == "issuer")
                await Read(T("已签发设备证书", "Device certificate issued"), Stack(Text(T("请确认新机已保存，并在个人设备里核对以下指纹。", "Check that the new device saved its certificate. Review its fingerprint in My devices.")),
                    CodeField(T("新设备编号", "New device ID"), (last["result"]).Str("id")),
                    CodeField(T("设备指纹", "Device fingerprint"), (last["result"]).Str("fingerprint"))));
            else Notice(purpose == "friend" ? T("已核验并保存此设备", "Verified and saved this device") :
                T("配对完成，请在本机登录。", "Paired. Sign in on this PC."), InfoBarSeverity.Success);
        }
        finally
        {
            timer.Stop();
            if (exchange == flow)
            {
                exchange = null;
                ClearVerificationNotice();
                UpdateInvitations();
                RefreshLobby(true);
                RefreshStage();
                UpdateProgress();
                if (flow.Id != "" && flow.Final is null && flow.Owner == sessionNumber)
                {
                    try { await Rpc("cancelSAS", new { id = flow.Id }); }
                    catch (ProtocolException e) when (e.Message == "VERIFICATION_ENDED") { }
                    // Confirmation might already have released the issuer to sign.
                    if (!Online) await ReloadAccess();
                    else if (flow.Confirming) await Refresh();
                }
                if (flow.Confirming && flow.Owner == sessionNumber && Online && section == "profile")
                    _ = Run(LoadDevices, false);
            }
        }
    }
    private void ClearVerificationNotice()
    {
        VerificationNotice.IsOpen = false;
        VerificationNotice.ActionButton = null;
        VerificationNotice.Message = "";
    }
    private void CancelVerificationUI()
    {
        var flow = exchange;
        exchange = null;
        flow?.Resume?.TrySetResult(false);
        if (flow?.Dialog is { IsLoaded: true } box) box.Hide();
        ClearVerificationNotice();
        shownInvitation = "";
    }
    private FrameworkElement VerificationDigits(string code)
    {
        var groups = code.Split('-');
        if (groups.Length != 3 || groups.Any(g => g.Length != 4 || !g.All(char.IsAsciiDigit))) return Mono(code);
        var panel = Identify(new Grid { ColumnSpacing = 10 }, "VerificationDigits");
        for (int i = 0; i < groups.Length; i++)
        {
            panel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            panel.ColumnDefinitions.Add(new ColumnDefinition());
            var text = Mono(groups[i]);
            text.FontSize = 28;
            text.FontWeight = Microsoft.UI.Text.FontWeights.Bold;
            text.CharacterSpacing = 65;
            text.TextWrapping = TextWrapping.NoWrap;
            text.HorizontalAlignment = HorizontalAlignment.Center;
            var spoken = string.Join(" ", groups[i].ToCharArray());
            AutomationProperties.SetName(text, T($"第 {i + 1} 组，{spoken}", $"Group {i + 1}, {spoken}"));
            var tile = Inset(text);
            tile.Padding = new Thickness(8, 12, 8, 12);
            Grid.SetColumn(tile, i);
            panel.Children.Add(tile);
        }
        panel.SizeChanged += (_, args) =>
        {
            var narrow = args.NewSize.Width < 300 * systemUI.TextScaleFactor;
            panel.RowSpacing = narrow ? 8 : 0;
            for (int i = 0; i < groups.Length; i++)
            {
                var tile = (Border)panel.Children[i];
                Grid.SetColumn(tile, narrow ? 0 : i);
                Grid.SetColumnSpan(tile, narrow ? 3 : 1);
                Grid.SetRow(tile, narrow ? i : 0);
            }
        };
        return panel;
    }

    private void VerificationEvent(JsonNode? update)
    {
        if (update is null || exchange is not { } flow || flow.Owner != sessionNumber) return;
        if (flow.Id != "" && update.Str("id") != flow.Id) return;
        if (flow.Dialog == null || flow.Body == null) { flow.Early = update; return; }
        if (update.Str("stage") != "compare")
        {
            flow.Final = update;
            flow.Resume?.TrySetResult(false);
            if (flow.Dialog.IsLoaded) flow.Dialog.Hide();
            return;
        }
        if (flow.Comparing) return;
        flow.Comparing = true;
        var id = flow.Id;
        var code = update.Str("code");
        var replace = update.Str("replace");
        var replacePending = update.Str("replacePending");
        var friend = update.Str("purpose") == "friend";
        var issuing = update.Str("purpose") == "issuer";
        var body = flow.Body;
        body.Spacing = 9;
        body.Children.Clear();
        body.Children.Add(Heading(T("请逐组核对数字", "Compare all three groups"), 18));
        body.Children.Add(Secondary(T("包括开头的零。数字不同或无法当面或通过可信渠道比对，请取消。", "Include leading zeros. Cancel if the numbers differ or you can't compare in person or over a trusted channel.")));
        body.Children.Add(VerificationDigits(code));
        var details = issuing ? Stack(CodeField(T("将授权的账号", "Account to authorize"), CurrentUser),
            CodeField(T("新设备候选摘要", "New device candidate digest"), update.Str("fingerprint"))) : DeviceIdentity(update);
        body.Children.Add(new Expander
        {
            Header = issuing ? T("授权本人新设备", "Authorize my new device") : MemberName(update),
            Content = details, HorizontalAlignment = HorizontalAlignment.Stretch
        });
        if (replace != "") body.Children.Add(Field(T("配对后成功登录将替换此本机身份", "A successful sign-in will replace this identity"), replace));
        if (replacePending != "") body.Children.Add(PendingWarning(replacePending));
        var label = new TextBox { Header = T("私人备注", "Private label"), MaxLength = 64 };
        if (friend)
        {
            label.Text = directory.Rows("friends").FirstOrDefault(f => f.Str("fingerprint") == update.Str("fingerprint")).Str("label");
            body.Children.Add(label);
            body.Children.Add(LabelGuide(label, update.Str("name")));
        }
        Identify(label, "PrivateLabel");
        var confirm = ActionButton(replacePending == "" ? T("三组数字一致，确认", "All three groups match") :
            T("数字一致，替换暂存身份", "Numbers match, replace staged identity"), async () =>
        {
            if (flow != exchange || flow.Final != null || flow.Confirming || AudioService.Now >= flow.Until) return;
            string note = label.Text.Trim();
            if (friend && !DesktopText.ValidLabel(note)) throw new IOException("INVALID_LABEL");
            label.IsEnabled = false;
            try
            {
                await LocalPresence();
                if (exchange != flow || flow.Resume != null || flow.Final != null || AudioService.Now >= flow.Until || !flow.Dialog.IsLoaded) return;
                flow.Confirming = true;
                try { await Rpc("confirmSAS", new { id, code, label = note, replace, replacePending }); }
                catch { flow.Confirming = false; throw; }
            }
            finally { if (!flow.Confirming) label.IsEnabled = true; }
            if (flow != exchange || flow.Final != null) return;
            // Keep the digits visible for the other party until both tags arrive.
            body.Children.Clear();
            body.Children.Add(VerificationDigits(code));
            body.Children.Add(Text(T("已确认，等待另一台设备完成核验。", "Confirmed. Waiting for the other device.")));
            body.Children.Add(new ProgressBar { IsIndeterminate = true });
        }, true);
        if (friend)
        {
            void ValidateLabel() => confirm.IsEnabled = label.IsEnabled && DesktopText.ValidLabel(label.Text.Trim());
            label.TextChanged += (_, _) => ValidateLabel();
            label.IsEnabledChanged += (_, _) => ValidateLabel();
            ValidateLabel();
        }
        else body.Children.Add(PairingClock());
        WideAccessButton(confirm);
        body.Children.Add(Identify(friend ? confirm : NeedsTime(confirm), "ConfirmVerification"));
        if (body.IsLoaded) Reveal(body, 6, 180);
    }
}
