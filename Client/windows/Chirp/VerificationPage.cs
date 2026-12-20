using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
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
        internal ActionDialog? Dialog;
        internal StackPanel? Body;
        internal TaskCompletionSource<bool>? Resume;
        internal bool Comparing, Confirming, Received;
        internal TextBlock? RoomStep;
        internal string RoomToken = "";
        internal JsonNode? Binding;
        internal TextBlock? Security;
        internal bool Invalid;
    }
    private Exchange? exchange;
    private string shownInvitation = "";

    private readonly InvitationAlerts invitationAlerts = new();
    private Action? refreshReview;

    private void UpdateInvitations()
    {
        var inRoom = Online && section == "stage";
        var list = inRoom ? IdentityDirectory.Invitations(call, lobby) : [];
        if (playingCues && playingInvitation != "" && !list.Any(i => i.Str("id") == playingInvitation))
        {
            StopCurrentCue();
            if (cues.Count != 0) _ = PlayCues(cueGeneration);
        }
        VerificationNotice.IsOpen = inRoom && exchange?.Resume != null;
        refreshReview?.Invoke();
        verificationProgressChanged?.Invoke();
        if (exchange == null && Invitation.IsOpen && list.Any(i => i.Str("id") == shownInvitation)) return;
        shownInvitation = "";
        Invitation.IsOpen = false;
        Invitation.ActionButton = null;
        if (exchange != null || list.FirstOrDefault(invitationAlerts.First) is not { } row) return;
        shownInvitation = row.Str("id");
        var name = MemberName(row);
        Invitation.Message = T($"{name} 邀请你核验", $"{name} invited you to verify");
        Invitation.ActionButton = Identify(InvitationButton(T("查看邀请", "Review invite"), () => ReviewInvitation(row)), "ReviewInvitation");
        Invitation.IsOpen = true;
        NoticeList.ChangeView(null, 0, null, true);
        InvitationSound(row);
    }

    private string VerificationStamp(JsonNode[] incoming) =>
        $"{Entry}|{RoomSecurity.Active(call)}|{securityView.Level}|{securityView.Total}|{exchange != null}|{exchange?.Resume != null}|" +
        string.Join('|', incoming.Select(i => i.Str("id"))) + "|" +
        string.Join('|', call.Rows("peers").Select(p => $"{p.Str("id")}:{p.Str("verification")}:{p.Str("trust")}:{p.Str("name")}:{IdentityDirectory.PrivateLabel(p)}")) +
        "|" + string.Join('|', securityView.Mine.Concat(securityView.Others).Select(p =>
            $"{p.First.Str("id")}/{p.Second.Str("id")}/{p.Status}"));

    private bool Resumable(JsonNode peer) => exchange is { Resume: not null, Binding: { } row } flow &&
        !flow.Invalid && flow.Until > AudioService.Now && row.Str("peerEntry") == peer.Str("id") &&
        row.Str("verification") == peer.Str("verification") && IdentityDirectory.SameDevice(row, peer);
    private bool CanCheck(JsonNode peer) => (exchange == null || Resumable(peer)) && IdentityDirectory.Target(call, peer) != null;

    private enum CheckAction { Accept, Resume, Start, Repeat }

    private CheckAction CheckActionFor(JsonNode peer, JsonNode? invite)
    {
        if (Resumable(peer)) return CheckAction.Resume;
        if (invite != null) return CheckAction.Accept;
        return securityView.With(peer.Str("id"))?.Status switch
        {
            PairStatus.CheckDevice => CheckAction.Start,
            PairStatus.WaitingForPeer or PairStatus.Complete or PairStatus.Pending => CheckAction.Repeat,
            _ => peer.Str("trust") == "verified" ? CheckAction.Repeat : CheckAction.Start
        };
    }

    private Button InvitationButton(string caption, Func<Task> action)
    {
        var button = ActionButton(caption, action);
        button.Resources.MergedDictionaries.Add(new ResourceDictionary { Source = new Uri("ms-appx:///AttentionButton.xaml") });
        button.FontWeight = Microsoft.UI.Text.FontWeights.SemiBold;
        return button;
    }

    private Button CheckButton(JsonNode peer, CheckAction kind, Func<Task> action)
    {
        var caption = kind switch
        {
            CheckAction.Accept => T("接受邀请", "Accept invite"),
            CheckAction.Resume => T("继续核验", "Resume"),
            CheckAction.Repeat => T("重新发起核验", "Verify again"),
            _ => T("发起核验", "Verify")
        };
        var button = kind == CheckAction.Accept ? InvitationButton(caption, action) :
            ActionButton(caption, action, kind != CheckAction.Repeat);
        if (kind == CheckAction.Repeat) button.Style = Design("ChirpRecheckButton");
        AutomationProperties.SetName(button, $"{MemberName(peer)} · {caption}");
        return button;
    }

    private async Task CheckMember(JsonNode peer, JsonNode? invitation)
    {
        if (section != "stage" || !CanCheck(peer)) throw new IOException("VERIFICATION_ENDED");
        if (Resumable(peer)) { exchange!.Resume!.TrySetResult(true); return; }
        if (invitation != null)
        {
            await ReviewInvitation(invitation);
            return;
        }
        var token = peer.Str("verification");
        if (IdentityDirectory.Invitations(call, lobby).Any(i => i.Str("verification") == token))
            throw new IOException("BUSY");
        await StartVerification(new { action = "friend", account = peer.Str("account"), device = peer.Str("device"),
            fingerprint = peer.Str("fingerprint"), verification = token }, peer);
    }

    private static object InviteAction(JsonNode row, string action) => new
    {
        action, id = row.Str("id"), account = row.Str("account"), device = row.Str("device"), fingerprint = row.Str("fingerprint"),
        verification = row.Str("verification")
    };
    private async Task ReviewInvitation(JsonNode row, bool crossed = false)
    {
        if (exchange != null) throw new IOException("BUSY");
        bool Current() => section == "stage" && IdentityDirectory.ValidInvitation(call, row) &&
            (crossed || IdentityDirectory.Invitations(call, lobby).Any(i => IdentityDirectory.SameBinding(i, row)));
        if (!Current()) throw new IOException("VERIFICATION_ENDED");
        invitationAlerts.First(row);
        var details = DeviceFields(row);
        details.Children.Add(CodeField(T("邀请编号", "Invitation ID"), row.Str("id")));
        var panel = Stack(MemberHeading(row, Secondary(T("邀请你核对设备", "Wants to verify a device")), PlatformBadge(row)),
            Text(T("只接受你认识的人的邀请。接受后，请和对方核对三组数字。",
                "Only accept if you know this person. You’ll compare three groups of numbers together.")),
            VerificationDetails(details));
        var box = Dialogs.Box(XamlRoot, T("接受核验邀请？", "Accept invitation?"),
            panel, T("稍后", "Later"), T("接受邀请", "Accept"), false);
        box.SecondaryButtonText = T("拒绝", "Decline");
        Identify(box, "InvitationReview");
        void Recheck()
        {
            if (box.IsLoaded && !Current()) box.Hide();
        }
        box.Opened += (_, _) => Recheck();
        ContentDialogResult choice;
        refreshReview = Recheck;
        try { choice = await Dialogs.Show(box); }
        finally { refreshReview = null; }
        if (choice != ContentDialogResult.None && !Current()) throw new IOException("VERIFICATION_ENDED");
        switch (choice)
        {
            case ContentDialogResult.Primary:
                await StartVerification(InviteAction(row, "accept"), row);
                break;
            case ContentDialogResult.Secondary:
                await Rpc("startSAS", InviteAction(row, "decline"));
                break;
        }
    }
    private async Task ReceivePairingCode()
    {
        var input = new TextBox
        {
            Header = T("粘贴链接", "Paste a link"), MaxLength = 4096, IsSpellCheckEnabled = false, IsTextPredictionEnabled = false,
            PlaceholderText = "chirp://pair?…"
        };
        Identify(input, "PairCode");
        var scan = false;
        var import = false;
        var panel = Stack(Line(Text(T("只读取你本人新设备上的配对码。批准后，新设备能登录你的账号。",
            "Use a code from your own new device only. Approval lets it sign in to your account.")), Tile("\uE8EA", Tone.Iris)), input);
        var box = Dialogs.Box(XamlRoot, T("授权新设备", "Authorize new device"),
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
        if (value != null) await InspectPairingCode(value);
    }
    private async Task InspectPairingCode(string link)
    {
        if (!link.StartsWith("chirp://pair?", StringComparison.Ordinal)) throw new IOException("WRONG_CODE_KIND");
        var peer = await Rpc("inspectPeer", new { link }) ?? throw new IOException("WRONG_CODE_KIND");
        if (peer.Str("purpose") != "issuer") throw new IOException("WRONG_CODE_KIND");
        var panel = Stack(Heading(MemberName(me), 18), CodeField(T("本人的账号", "Your account"), CurrentUser),
            CodeField(T("新设备候选摘要", "New device candidate digest"), peer.Str("fingerprint")),
            Text(T("请确认设备由你本人控制。接下来需要在两台设备上核对数字。", "Make sure this is your device. Both devices will ask you to compare digits.")));
        if (await Ask(T("核对新设备", "Check new device"), panel, T("开始核验", "Verify"), true))
            await StartVerification(new { action = "issuer", link });
    }
    private async Task SavePairingCode(string code, Exchange source)
    {
        var owner = sessionNumber;
        var path = await Dialogs.Save(Owner, "Chirp-pair.png", ".png");
        RequireSession(owner);
        if (source != exchange || source.Comparing || source.Final != null || source.Until <= AudioService.Now) return;
        if (path == null) return;
        if (!Path.GetExtension(path).Equals(".png", StringComparison.OrdinalIgnoreCase)) throw new IOException("FILE_WRITE_FAILED");
        await SaveNew(path, Dialogs.QrBytes(code));
        Notice(T("二维码已保存", "QR code saved"), InfoBarSeverity.Success);
    }

    private Expander VerificationDetails(FrameworkElement details) =>
        DetailSection(T("设备信息与指纹", "Device and fingerprint"), "\uE946", details, "VerificationDetails");
    private string VerificationStep(Exchange flow) => flow.Confirming ? T("等待对方确认", "Waiting for confirmation") :
        flow.Comparing ? T("请核对三组数字", "Compare all three groups") :
        flow.Received ? T("正在准备数字…", "Getting numbers ready…") : T("等待对方接受邀请", "Waiting for them to accept");

    private void UpdateRoomStep(Exchange flow)
    {
        if (flow.RoomStep == null || flow.Dialog == null) return;
        Announce(flow.RoomStep, VerificationStep(flow));
        AutomationProperties.SetName(flow.Dialog, flow.RoomStep.Text);
    }

    private void RoomVerificationHeader(Exchange flow, TextBlock time, Action<bool> dismiss)
    {
        var dialog = flow.Dialog!;
        var heading = flow.RoomStep = Identify(Heading(VerificationStep(flow), 20), "VerificationStep");
        var security = flow.Security = Identify(Secondary(""), "VerificationSecurity");
        AutomationProperties.SetLiveSetting(heading, AutomationLiveSetting.Polite);
        AutomationProperties.SetLiveSetting(security, AutomationLiveSetting.Polite);
        var minimize = Identify(QuietButton(T("收起", "Hide"), () =>
        {
            dismiss(true);
            return Task.CompletedTask;
        }, "\uE921"), "MinimizeVerification");
        Label(minimize, T("收起核验，稍后继续", "Hide and resume later"));
        var cancel = Identify(Tool("\uE711", T("取消核验", "Cancel verification"), () =>
        {
            dismiss(false);
            return Task.CompletedTask;
        }), "CancelVerification");
        var actions = new StackPanel { Orientation = Orientation.Horizontal, Children = { minimize, cancel } };
        var person = MemberHeading(flow.Binding!, security, actions);
        var clock = Line(time, Glyph("\uE823", 14));
        clock.ColumnSpacing = 6;
        clock.VerticalAlignment = VerticalAlignment.Center;
        var step = WithActions(heading, clock, english ? 320 : 256);
        var header = Stack(person, Rule(), step);
        header.Margin = new Thickness(3, 0, 5, 0);
        header.SizeChanged += (_, args) =>
        {
            var compact = args.NewSize.Width < 370 * systemUI.TextScaleFactor;
            heading.FontSize = compact ? 17 : 20;
            header.Spacing = compact ? 6 : 12;
        };
        dialog.Title = header;
        AutomationProperties.SetName(dialog, heading.Text);
        RefreshVerificationControls();
    }

    private Button ResumeButton(Exchange flow) =>
        Identify(ActionButton(T("继续核验", "Resume verification"), () =>
        {
            if (flow == exchange && !flow.Invalid && flow.Until > AudioService.Now && flow.Final == null && CanShowDialog && Dialogs.NoticeFor(XamlRoot) == null)
                flow.Resume?.TrySetResult(true);
            return Task.CompletedTask;
        }), "ResumeVerification");

    private async Task StartVerification(object args, JsonNode? roomTarget = null)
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
            while (started.Bool("busy"))
            {
                if (!await Ask(T("核验邀请", "Verification invitation"), Text(T("对方正忙，请稍后再邀请。", "They’re busy. Try again later.")),
                    T("重新邀请", "Invite again"), true)) return;
                RequireSession(flow.Owner);
                if (flow != exchange) return;
                if (roomTarget != null && IdentityDirectory.Target(call, roomTarget) == null)
                    throw new IOException("VERIFICATION_ENDED");
                started = await Rpc("startSAS", args) ?? throw new IOException("VERIFICATION_ENDED");
            }
            if (started["incoming"] is { } invitation)
            {
                if (roomTarget == null || invitation.Str("source") != "room" ||
                    invitation.Str("verification") != roomTarget.Str("verification") || !IdentityDirectory.SameDevice(roomTarget, invitation))
                    throw new IOException("VERIFICATION_ENDED");
                exchange = null;
                RefreshLobby(true);
                RefreshStage();
                try { await ReviewInvitation(invitation, crossed: true); }
                finally { UpdateInvitations(); }
                return;
            }
            flow.Id = started.Str("id");
            flow.Until = started.Num("deadline");
            var purpose = started.Str("purpose");
            flow.RoomToken = started.Str("verification");
            if (roomTarget != null)
            {
                if (purpose != "friend" || started.Str("source") != "room" || started.Str("verification") != roomTarget.Str("verification") ||
                    !IdentityDirectory.SameDevice(roomTarget, started) || !IdentityDirectory.ValidInvitation(call, started) ||
                    roomTarget.Str("source") == "room" && !IdentityDirectory.SameBinding(roomTarget, started))
                    throw new IOException("VERIFICATION_ENDED");
                flow.Binding = started;
            }
            else if (purpose is not ("candidate" or "issuer") || started.Str("source") != purpose ||
                started.Str("entry") != "" || started.Str("verification") != "")
                throw new IOException("VERIFICATION_ENDED");
            var boundEntry = started.Str("entry");
            flow.Received = started.Bool("accepted");
            var title = boundEntry != "" ? VerificationStep(flow) : purpose == "candidate" ?
                T("配对这台电脑", "Pair this PC") : T("授权新设备", "Authorize new device");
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
                var saveButton = ActionButton(T("保存配对码为 PNG", "Save code as PNG"), () => SavePairingCode(code, flow), glyph: "\uE74E");
                saveButton.HorizontalAlignment = HorizontalAlignment.Center;
                body.Children.Add(saveButton);
                body.Children.Add(CodeField(T("本机候选摘要", "This device's candidate digest"), started.Str("fingerprint"), centerContent: true));
            }
            else if (boundEntry != "")
            {
                var details = DeviceFields(started);
                details.Children.Add(CodeField(T("邀请编号", "Invitation ID"), flow.Id));
                body.Children.Add(WithActions(Secondary(T("双方准备好后，就可以核对数字。",
                    "You’ll see the numbers when you’re both ready.")), PlatformBadge(started), 260));
                body.Children.Add(VerificationDetails(details));
            }
            else
            {
                body.Children.Add(Caption(T("等待对方加入", "Waiting for the other device"),
                    T("请保持双方在线，直到完成核验。", "Keep both devices online until verification finishes.")));
            }
            body.Children.Add(new ProgressBar { IsIndeterminate = true });
            // Leave room for two rows of six digest groups even with short scan instructions.
            var minimizeRequested = false;
            var dialog = flow.Dialog = Dialogs.Box(XamlRoot, title, body, boundEntry == "" ? T("取消核验", "Cancel verification") : "",
                minWidth: pairingThisPC ? 424 : Dialogs.DefaultMinWidth, compactPadding: boundEntry != "");
            if (boundEntry != "")
            {
                Identify(dialog, "RoomVerification");
                dialog.StretchTitle = true;
                RoomVerificationHeader(flow, ttl, minimize =>
                {
                    if (exchange != flow || !dialog.IsLoaded || flow.Invalid || flow.Final != null) return;
                    minimizeRequested = minimize;
                    dialog.Hide();
                });
            }
            else TimedTitle(dialog, title, ttl);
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
                ttl.Text = boundEntry != "" ? T($"剩余 {clock}", $"{clock} left") :
                    T($"核验剩余 {clock}", $"Verification · {clock} left");
                if (flow.Resume != null)
                {
                    VerificationNotice.Message = $"{VerificationStep(flow)}  ·  {ttl.Text}";
                }
                if (left == 0 || !flow.Confirming && (flow.Invalid || boundEntry != "" && boundEntry != Entry))
                {
                    flow.Resume?.TrySetResult(false);
                    if (dialog.IsLoaded) dialog.Hide();
                }
            }
            timer.Tick += (_, _) => Countdown();
            timer.Start();
            if (flow.Early != null) VerificationEvent(flow.Early);
            while (flow.Final == null && flow == exchange && !flow.Invalid && AudioService.Now < flow.Until)
            {
                if (boundEntry != "") RequireEntry(boundEntry, flow.Owner);
                Countdown();
                minimizeRequested = false;
                await Dialogs.Show(dialog, reusable: boundEntry != "");
                if (flow.Final != null || !minimizeRequested || boundEntry == "") break;
                RequireEntry(boundEntry, flow.Owner);
                var resume = flow.Resume = new(TaskCreationOptions.RunContinuationsAsynchronously);
                UpdateProgress();
                VerificationNotice.ActionButton = ResumeButton(flow);
                Countdown();
                UpdateInvitations();
                RefreshStage();
                NoticeList.ChangeView(null, 0, null, true);
                var reopen = await resume.Task;
                if (exchange != flow) return;
                ClearVerificationNotice();
                flow.Resume = null;
                RefreshStage();
                UpdateProgress();
                if (!reopen) break;
            }
            timer.Stop();
            RequireSession(flow.Owner);
            var last = flow.Final;
            if (last == null && AudioService.Now >= flow.Until) throw new IOException("VERIFICATION_EXPIRED");
            if (last == null && flow.Invalid) throw new IOException("VERIFICATION_ENDED");
            if (last?.Bool("saved") == true && last.Str("stage") != "complete")
            {
                Notice(T("本机已保存核验结果。", "Verification saved on this PC.") + " " + Error(last.Str("error")), InfoBarSeverity.Warning);
                return;
            }
            if (last is null) return;
            if (last.Str("stage") == "failed") throw new IOException(last.Str("error"));
            if (last.Str("stage") != "complete") return;
            if (purpose == "issuer")
                await Read(T("已签发设备证书", "Device certificate issued"), Stack(Text(T("请确认新机已保存，并在个人设备里核对以下指纹。", "Check that the new device saved its certificate. Review its fingerprint in My devices.")),
                    CodeField(T("新设备编号", "New device ID"), (last["result"]).Str("id")),
                    CodeField(T("设备指纹", "Device fingerprint"), (last["result"]).Str("fingerprint"))));
            else if (boundEntry != "" && last.Bool("saved"))
                Notice(T("本机已保存核验结果。双方的结果都送达后，房间进度会更新。", "Saved on this PC. Room progress updates when both results arrive."), InfoBarSeverity.Informational);
            else if (boundEntry == "")
                Notice(T("配对完成，请在本机登录。", "Paired. Sign in on this PC."), InfoBarSeverity.Success);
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
                    try { await Rpc("cancelSAS", new { id = flow.Id, verification = flow.RoomToken }); }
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
    private void RefreshVerificationControls()
    {
        if (exchange is not { Binding: { } row, Security: { } text } flow) return;
        var valid = IdentityDirectory.ValidInvitation(call, row);
        // A rebuild can briefly have no active group. The engine will
        // recheck both positions before confirming or saving.
        var ended = Entry != row.Str("entry") || call.Str("room") != row.Str("room") ||
            (call?["security"]).Str("session") != row.Str("session") || !valid && RoomSecurity.Active(call);
        if (ended && !flow.Confirming)
        {
            flow.Invalid = true;
            flow.Resume?.TrySetResult(false);
            if (flow.Dialog?.IsLoaded == true) flow.Dialog.Hide();
            return;
        }
        if (ended)
        {
            // Hide the digits while waiting for the submitted save's final result.
            flow.Invalid = true;
            flow.Body?.Children.Clear();
            Announce(text, T("核验对象已离开，正在确认本机结果。", "The original check ended. Checking the local result."));
            return;
        }
        var warning = MicLive && !audio.Listen ? T(" · 开麦未收听", " · Mic on, not listening") :
            CanMute && !MicLive ? MicPendingText : "";
        text.Style = Design(securityView.Level switch
        {
            "unsafe" => "ChirpDanger", "limited" => "ChirpAmberText", "verified" => "ChirpMintText",
            "pending" when roomHistory.Changed => "ChirpAmberText", _ => "ChirpSecondary"
        });
        var roomStatus = securityView.Level == "limited" ? T("房间尚未全员核验", "Room not fully verified") : SecurityTitle;
        Announce(text, roomStatus + warning);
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
    private bool CompactVerification => XamlRoot.Size.Height < 525 * systemUI.TextScaleFactor;

    private FrameworkElement VerificationDigits(string code)
    {
        var groups = code.Split('-');
        if (groups.Length != 3 || groups.Any(g => g.Length != 4 || !g.All(char.IsAsciiDigit))) return Mono(code);
        var panel = Identify(new Grid { ColumnSpacing = 10 }, "VerificationDigits");
        for (int i = 0; i < groups.Length; i++)
        {
            panel.RowDefinitions.Add(new RowDefinition { Height = GridLength.Auto });
            panel.ColumnDefinitions.Add(new ColumnDefinition());
            var text = Identify(Mono(groups[i]), $"VerificationGroup_{i + 1}");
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
        void FitDigits()
        {
            // At the minimum window size the three groups still fit on one
            // line with smaller gutters. Stack whole groups for larger text.
            var compact = panel.ActualWidth < 300 * systemUI.TextScaleFactor || CompactVerification;
            var narrow = panel.ActualWidth < 265 * systemUI.TextScaleFactor;
            panel.ColumnSpacing = compact ? 6 : 10;
            panel.RowSpacing = narrow ? 8 : 0;
            for (int i = 0; i < groups.Length; i++)
            {
                var tile = (Border)panel.Children[i];
                tile.Padding = compact ? new Thickness(4) : new Thickness(8, 12, 8, 12);
                Grid.SetColumn(tile, narrow ? 0 : i);
                Grid.SetColumnSpan(tile, narrow ? 3 : 1);
                Grid.SetRow(tile, narrow ? i : 0);
            }
        }
        panel.SizeChanged += (_, _) => FitDigits();
        FitToViewport(panel, _ => FitDigits());
        return panel;
    }

    private void VerificationEvent(JsonNode? update)
    {
        if (update is null || exchange is not { } flow || flow.Owner != sessionNumber) return;
        if (flow.Id != "" && update.Str("id") != flow.Id) return;
        if (flow.Dialog == null || flow.Body == null) { flow.Early = update; return; }
        if (flow.Binding != null && !IdentityDirectory.SameBinding(flow.Binding, update)) return;
        if (flow.Binding == null && update.Str("source") is not ("candidate" or "issuer")) return;
        if (update.Str("stage") != "compare")
        {
            flow.Final = update;
            flow.Resume?.TrySetResult(false);
            if (flow.Dialog.IsLoaded) flow.Dialog.Hide();
            return;
        }
        if (flow.Comparing || flow.Invalid || AudioService.Now >= flow.Until) return;
        flow.Comparing = true;
        var id = flow.Id;
        var code = update.Str("code");
        var replace = update.Str("replace");
        var replacePending = update.Str("replacePending");
        var issuing = update.Str("purpose") == "issuer";
        var inRoom = flow.Binding != null;
        var body = flow.Body;
        body.Spacing = inRoom ? 12 : 9;
        body.Children.Clear();
        if (inRoom)
        {
            UpdateRoomStep(flow);
            var guide = Text("");
            var privacy = Secondary(T("房内其他人也能听到，建议当面或通过其他可信渠道核对。",
                "Others in the room can hear you. Compare in person or over a separate trusted channel if possible."));
            body.Children.Add(guide);
            body.Children.Add(VerificationDigits(code));
            body.Children.Add(privacy);
            FitToViewport(guide, _ =>
            {
                var compact = CompactVerification;
                body.Spacing = compact ? 5 : 12;
                privacy.Visibility = Visible(!compact);
                guide.Text = compact
                    ? T("房内其他人也能听到。核对时别漏读开头的 0。",
                        "Others can hear you. Read leading zeros too.")
                    : T("一人读，另一人逐组核对。开头的 0 也要读。",
                        "One person reads, the other checks each group. Read any leading zeros.");
            });
        }
        else
        {
            body.Children.Add(Heading(T("请逐组核对数字", "Compare all three groups"), 18));
            body.Children.Add(Secondary(T("包括开头的零。数字不同或无法当面或通过可信渠道比对，请取消。", "Include leading zeros. Cancel if the numbers differ or you can't compare in person or over a trusted channel.")));
            body.Children.Add(VerificationDigits(code));
        }
        var details = inRoom ? DeviceFields(update) : issuing ? Stack(CodeField(T("将授权的账号", "Account to authorize"), CurrentUser),
            CodeField(T("新设备候选摘要", "New device candidate digest"), update.Str("fingerprint"))) : DeviceIdentity(update);
        if (inRoom)
        {
            details.Children.Insert(0, Text(T("数字不同就选「数字不一致」，通话会继续。暂时无法核对时可以先收起。",
                "If any digit differs, choose “Numbers differ”. The call continues. You can hide this check and come back later.")));
        }
        else body.Children.Add(new Expander
        {
            Header = issuing ? T("授权本人新设备", "Authorize my new device") : MemberName(update),
            Content = details, HorizontalAlignment = HorizontalAlignment.Stretch
        });
        if (replace != "") body.Children.Add(Field(T("配对后成功登录将替换此本机身份", "A successful sign-in will replace this identity"), replace));
        if (replacePending != "") body.Children.Add(PendingWarning(replacePending));
        var label = new TextBox { Header = T("好友备注（仅自己可见）", "Private friend label"), MaxLength = 160,
            CornerRadius = new CornerRadius(9), MinHeight = 40 };
        if (inRoom)
        {
            label.Text = IdentityDirectory.VerificationLabel(directory, update);
            body.Children.Add(LabelGuide(label, update, inRoom: true));
        }
        Identify(label, "PrivateLabel");
        var confirm = ActionButton(replacePending == "" ? T("三组数字一致，确认", "All three groups match") :
            T("数字一致，替换暂存身份", "Numbers match, replace staged identity"), async () =>
        {
            if (flow != exchange || flow.Final != null || flow.Confirming || AudioService.Now >= flow.Until) return;
            string note = label.Text.Trim();
            if (inRoom && !DesktopText.ValidLabel(note)) throw new IOException("INVALID_LABEL");
            label.IsEnabled = false;
            try
            {
                await LocalPresence();
                if (exchange != flow || flow.Resume != null || flow.Final != null || flow.Invalid || AudioService.Now >= flow.Until || !flow.Dialog.IsLoaded) return;
                if (inRoom && !IdentityDirectory.ValidInvitation(call, update)) throw new IOException("VERIFICATION_ENDED");
                flow.Confirming = true;
                try { await Rpc("confirmSAS", new { id, verification = flow.RoomToken, code, label = note, replace, replacePending }); }
                catch { flow.Confirming = false; throw; }
            }
            finally { if (!flow.Confirming) label.IsEnabled = true; }
            if (flow != exchange || flow.Final != null || flow.Invalid) return;
            // Keep the digits visible for the other party until both tags arrive.
            body.Children.Clear();
            if (inRoom) body.Children.Add(WithActions(Secondary(T("你已确认，请等对方核对完毕。",
                "You confirmed. Give them time to finish checking.")), PlatformBadge(update), 250));
            body.Children.Add(VerificationDigits(code));
            if (inRoom) UpdateRoomStep(flow);
            else body.Children.Add(Text(T("已确认，等待另一台设备完成核验。", "Confirmed. Waiting for the other device.")));
            body.Children.Add(new ProgressBar { IsIndeterminate = true });
        }, true, inRoom ? "\uE73E" : null);
        if (inRoom)
        {
            void ValidateLabel() => confirm.IsEnabled = label.IsEnabled && DesktopText.ValidLabel(label.Text.Trim());
            label.TextChanged += (_, _) => ValidateLabel();
            label.IsEnabledChanged += (_, _) => ValidateLabel();
            ValidateLabel();
            var mismatch = Identify(DestructiveButton(T("数字不一致", "Numbers differ"), async () =>
            {
                if (exchange != flow || flow.Final != null || flow.Confirming || flow.Invalid || AudioService.Now >= flow.Until || !flow.Dialog.IsLoaded) return;
                flow.Confirming = true;
                try { await Rpc("mismatchSAS", new { id, verification = flow.RoomToken }); }
                catch { flow.Confirming = false; throw; }
            }, "\uE711"), "MismatchVerification");
            var actions = AccessPair(mismatch, Identify(confirm, "ConfirmVerification"));
            actions.ColumnDefinitions[1].Width = new GridLength(1.45, GridUnitType.Star);
            FitToViewport(actions, _ =>
            {
                mismatch.MinHeight = confirm.MinHeight = CompactVerification ? 38 : 46;
                mismatch.Padding = confirm.Padding = CompactVerification ? new Thickness(6, 5, 6, 5) : new Thickness(8, 9, 8, 9);
            });
            body.Children.Add(actions);
            body.Children.Add(VerificationDetails(details));
        }
        else
        {
            body.Children.Add(PairingClock());
            body.Children.Add(Identify(NeedsTime(WideAccessButton(confirm)), "ConfirmVerification"));
        }
        if (body.IsLoaded) Reveal(body, 6, 180);
    }
}
