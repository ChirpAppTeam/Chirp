using System.Text;
using System.Text.Json.Nodes;
using DispatcherQueuePriority = Microsoft.UI.Dispatching.DispatcherQueuePriority;
using Microsoft.UI.Input;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Windows.System;
using Windows.UI.Core;

namespace Chirp;

public sealed partial class MessageCell : ContentControl
{
    private ChatTimeline.Message? current;
    public MessageCell()
    {
        DataContextChanged += (_, _) => Bind();
        Loaded += (_, _) => Bind();
        Unloaded += (_, _) => Release();
    }
    private void Release()
    {
        if (current != null) App.Page?.RecycleMessage(current, this);
        current = null;
        Content = null;
    }
    private void Bind()
    {
        if (!IsLoaded || current == DataContext) return;
        Release();
        if (DataContext is ChatTimeline.Message message && App.Page is { } page)
        {
            current = message;
            page.RealizeMessage(message, this);
        }
    }
}

public sealed partial class MainPage
{
    private readonly ChatTimeline chat = new();
    private readonly Dictionary<ChatTimeline.Message, MessageCell> visibleCells = new();
    private readonly Dictionary<ChatTimeline.Message, Button> restoreButtons = new();
    private int UnreadCount => chat.Unread;
    private TextBox? composer;
    private TextBlock? audienceLine, bytesLine, recentHint;
    private Button? sendText, attach, latest, reviewAudience, cancelUpload;
    private StackPanel? emptyTranscript;
    private ListView? messages;
    private ScrollViewer? chatScroll;
    private long extentChanged, enteringSequence = -1;
    private bool followLatest = true, scrolling, composing, submitting, compactChat;
    private int compositionTicket;
    private string visibleAudience = "", visibleRound = "";
    private ChatAccess ChatAccessNow => ChatAccess.Read(call, AudioService.Now, readiness.Recovering || routeSuspended);
    private bool ChatVisible => Online && section == "stage" && stageColumns?.RightVisible == true &&
        messages is { IsLoaded: true, ActualHeight: > 0 } && Owner.AtFront() && Dialogs.NoticeFor(XamlRoot) == null;

    private Grid ChatView()
    {
        var list = messages = Identify(ListBoxView(T("本次房间聊天", "Room messages")), "ChatMessages");
        list.ItemTemplate = (DataTemplate)Application.Current.Resources["ChirpMessage"];
        list.ItemsSource = chat.Items;
        var icon = Illustration(Gull.Mail, 124);
        var prompt = Heading(T("聊点什么吧", "Start a conversation"), 17);
        var detail = Secondary(T("只显示本次入房后的消息。", "Only messages from this visit appear here."));
        prompt.TextAlignment = detail.TextAlignment = TextAlignment.Center;
        var empty = emptyTranscript = Identify(Stack(icon, prompt, detail), "ChatEmpty");
        empty.VerticalAlignment = VerticalAlignment.Center;
        empty.HorizontalAlignment = HorizontalAlignment.Center;
        empty.IsHitTestVisible = false;
        empty.MaxWidth = 258;
        empty.Margin = new Thickness(12, 0, 12, 0);
        empty.Visibility = Visible(chat.Items.Count == 0);
        var transcript = new Grid { Children = { list, empty } };
        transcript.SizeChanged += (_, args) =>
        {
            icon.Visibility = Visible(args.NewSize.Height >= 206);
            detail.Visibility = Visible(args.NewSize.Height >= 96);
            prompt.Visibility = Visible(args.NewSize.Height >= 42);
        };
        list.Loaded += (_, _) =>
        {
            if (list != messages) return;
            ObserveScroll();
            QueueLatest();
            CheckRead();
        };
        list.SizeChanged += (_, args) => { if (args.NewSize.Height > 0 && list == messages) QueueLatest(); };
        recentHint = Secondary("");
        latest = Identify(Tool("\uE74B", T("回到最新", "Latest"), () =>
        {
            followLatest = true;
            QueueLatest();
            return Task.CompletedTask;
        }), "ChatLatest");
        cancelUpload = Identify(Tool("\uE711", T("取消当前上传", "Cancel current upload"), () =>
            chat.ActiveUpload is { } row ? FileAction(row, "cancel") : Task.CompletedTask), "ChatCancelUpload");
        var heading = Stack(Heading(T("聊天", "Chat"), 18), recentHint);
        heading.Spacing = 2;
        var tools = Row(latest, cancelUpload,
            Identify(Tool("\uE838", T("附件缓存", "Attachment cache"), CacheOptions), "ChatCache"));
        tools.VerticalAlignment = VerticalAlignment.Center;
        var input = composer = new TextBox
        {
            Text = chat.Draft, TextWrapping = TextWrapping.Wrap, AcceptsReturn = true, MaxHeight = 104,
            PlaceholderText = T("发送消息", "Write a message"), MinHeight = 42, IsSpellCheckEnabled = false, IsTextPredictionEnabled = false
        };
        Identify(input, "ChatComposer");
        Label(input, T("房间消息。Enter 发送，Shift+Enter 换行。", "Room message. Enter to send, Shift+Enter for a new line."));
        input.BeforeTextChanging += (_, args) =>
        {
            if (input != composer) return;
            if (DesktopText.FitsDraft(DesktopText.WireText(args.NewText))) return;
            args.Cancel = true;
            chat.RejectEdit();
            UpdateComposer();
        };
        input.TextChanged += (_, _) =>
        {
            if (input != composer) return;
            // Sending and restoring update the model before the editor.
            // Only a user's edit across the empty boundary is a draft event.
            var wasEmpty = chat.Draft.Length == 0;
            if (chat.Edit(input.Text, visibleAudience) && wasEmpty != (chat.Draft.Length == 0))
                protocol?.Notify("logs", new { action = wasEmpty ? "compose" : "discardDraft" });
            UpdateComposer();
        };
        input.TextCompositionStarted += (_, _) =>
        {
            if (input != composer) return;
            compositionTicket++;
            composing = true;
            UpdateComposer();
        };
        input.TextCompositionEnded += (_, _) =>
        {
            if (input != composer) return;
            var ticket = compositionTicket;
            DispatcherQueue.TryEnqueue(() =>
            {
                if (input != composer || ticket != compositionTicket) return;
                composing = false;
                UpdateComposer();
            });
        };
        input.PreviewKeyDown += async (_, args) =>
        {
            static bool Down(VirtualKey key) => InputKeyboardSource.GetKeyStateForCurrentThread(key).HasFlag(CoreVirtualKeyStates.Down);
            if (args.Key != VirtualKey.Enter || composing || input != composer || Down(VirtualKey.Shift) ||
                Down(VirtualKey.Control) || Down(VirtualKey.Menu) || Down(VirtualKey.LeftWindows) || Down(VirtualKey.RightWindows)) return;
            args.Handled = true;
            if (!args.KeyStatus.WasKeyDown) await Run(PostText);
        };
        audienceLine = Text("", 13, "ChirpAccent");
        var audience = reviewAudience = Identify(ActionButton(T("核对接收设备", "Check recipients"), ShowAudience), "ChatRecipients");
        var recipients = Line(audienceLine, Glyph("\uE716", 15), Glyph("\uE76C", 11));
        recipients.ColumnSpacing = 8;
        audience.Content = recipients;
        audience.Style = Design("ChirpQuietButton");
        audience.HorizontalAlignment = HorizontalAlignment.Stretch;
        audience.HorizontalContentAlignment = HorizontalAlignment.Stretch;
        attach = AttachmentPicker();
        sendText = ActionButton(T("发送", "Send"), PostText, true, "\uE724");
        sendText.MinHeight = 42;
        sendText.Padding = new Thickness(14, 6, 14, 6);
        Identify(attach, "ChooseAttachment");
        Identify(sendText, "SendMessage");
        bytesLine = Secondary("", 12);
        bytesLine.Margin = new Thickness(6, 3, 0, 2);
        var entry = Line(input, attach, sendText);
        entry.ColumnSpacing = 8;
        var editor = Stack(entry, bytesLine);
        editor.Spacing = 4;
        var topRule = Rule();
        var body = Split(topRule, transcript, Rule());
        body.RowSpacing = 5;
        var page = new Grid { RowSpacing = 6, ColumnSpacing = 6, Padding = new Thickness(16, 15, 16, 14) };
        page.ColumnDefinitions.Add(new ColumnDefinition());
        page.ColumnDefinitions.Add(new ColumnDefinition { Width = GridLength.Auto });
        foreach (var control in new FrameworkElement[] { heading, body, audience, editor })
        {
            Grid.SetRow(control, page.RowDefinitions.Count);
            page.RowDefinitions.Add(new RowDefinition
            {
                Height = control == body ? new GridLength(1, GridUnitType.Star) : GridLength.Auto
            });
            if (control != heading) Grid.SetColumnSpan(control, 2);
            page.Children.Add(control);
        }
        Grid.SetColumn(tools, 1);
        page.Children.Add(tools);
        page.SizeChanged += (_, args) =>
        {
            if (input != composer) return;
            var scale = systemUI.TextScaleFactor;
            // In a narrow window the tab already displays the title and unread count.
            var shortWindow = args.NewSize.Height < (stageColumns?.Wide == false ? 385 : 280) * scale;
            compactChat = shortWindow || args.NewSize.Height < 355 * scale;
            input.MaxHeight = Math.Max(20 * scale + 18, shortWindow ? 44 : compactChat ? 64 : 104);
            input.PlaceholderText = args.NewSize.Width < 265 * scale ? T("消息", "Message") : T("发送消息", "Write a message");
            page.Padding = compactChat ? new Thickness(10, 6, 10, 8) : new Thickness(16, 15, 16, 14);
            page.RowSpacing = shortWindow ? 2 : 6;
            heading.Visibility = topRule.Visibility = Visible(!shortWindow);
            Grid.SetColumnSpan(audience, shortWindow ? 1 : 2);
            Grid.SetRow(tools, shortWindow ? 2 : 0);
            UpdateComposer();
        };
        return page;
    }

    private void ObserveScroll()
    {
        var scroll = messages == null ? null : FindScroll(messages);
        if (scroll == chatScroll) return;
        if (chatScroll != null)
        {
            chatScroll.ViewChanging -= ScrollChanging;
            chatScroll.ViewChanged -= ScrollChanged;
            chatScroll.UnregisterPropertyChangedCallback(ScrollViewer.ScrollableHeightProperty, extentChanged);
        }
        chatScroll = scroll;
        if (scroll == null) return;
        scroll.ViewChanging += ScrollChanging;
        scroll.ViewChanged += ScrollChanged;
        extentChanged = scroll.RegisterPropertyChangedCallback(ScrollViewer.ScrollableHeightProperty, (_, _) => QueueLatest());
    }
    private void ScrollChanging(object? sender, ScrollViewerViewChangingEventArgs args)
    {
        if (!scrolling && sender is ScrollViewer s)
            followLatest = s.ScrollableHeight - args.FinalView.VerticalOffset <= 16;
    }
    private void ScrollChanged(object? sender, ScrollViewerViewChangedEventArgs args)
    {
        if (!args.IsIntermediate) CheckRead();
    }
    private void QueueLatest()
    {
        if (!followLatest || scrolling || messages is not { IsLoaded: true } list || chat.Items.Count == 0) return;
        scrolling = DispatcherQueue.TryEnqueue(DispatcherQueuePriority.Low, () =>
        {
            if (list != messages) return;
            try
            {
                if (!followLatest || chat.Items.Count == 0 || !list.IsLoaded) return;
                ObserveScroll();
                // ScrollIntoView can align a tall attachment to its top after ChangeView,
                // hiding the actions and making the client think the reader scrolled up.
                if (chatScroll is { } scroll) scroll.ChangeView(null, scroll.ScrollableHeight, null, true);
                else list.ScrollIntoView(chat.Items[^1], ScrollIntoViewAlignment.Default);
            }
            finally
            {
                scrolling = false;
                DispatcherQueue.TryEnqueue(DispatcherQueuePriority.Low, CheckRead);
            }
        });
    }
    private void CheckRead()
    {
        if (messages == null || chat.Items.Count == 0) return;
        if (ChatVisible && chatScroll is { } scroll && scroll.ScrollableHeight - scroll.VerticalOffset <= 12 &&
            messages.ContainerFromItem(chat.Items[^1]) is FrameworkElement { IsLoaded: true, ActualHeight: > 0 } last)
        {
            var y = last.TransformToVisual(messages).TransformPoint(new Windows.Foundation.Point()).Y;
            if (y < messages.ActualHeight && y + last.ActualHeight > 0)
            {
                followLatest = true;
                if (UnreadCount > 0)
                {
                    chat.MarkRead(chat.Items[^1]);
                    UpdateDock();
                }
            }
        }
        UpdateLatest();
    }
    private void UpdateLatest()
    {
        if (latest == null || recentHint == null) return;
        if (emptyTranscript != null) emptyTranscript.Visibility = Visible(chat.Items.Count == 0);
        latest.Visibility = Visible(UnreadCount > 0 || !followLatest);
        recentHint.Text = UnreadCount > 0 ? T($"{UnreadCount} 条未读", $"{UnreadCount} unread") :
            chat.Trimmed ? T("仅保留最近 1000 条", "Last 1,000 only") : T("离房即清空", "Cleared on leaving");
    }
    private JsonNode[] Recipients() => call.Rows("peers").Where(p => !p.Bool("self")).ToArray();
    private StackPanel RecipientPanel(IEnumerable<JsonNode> rows)
    {
        var panel = Stack();
        foreach (var person in rows)
        {
            var info = Stack(CodeField(T("账号编号", "Account ID"), person.Str("account")),
                CodeField(T("设备编号", "Device ID"), person.Str("device")),
                CodeField(T("完整指纹", "Full fingerprint"), person.Str("fingerprint")));
            var name = MemberName(person);
            var fingerprint = Short(person.Str("fingerprint"));
            var header = Line(Caption(name, fingerprint, 15), Portrait(person, 32));
            panel.Children.Add(Disclosure(header, info, name + " · " + fingerprint));
        }
        if (panel.Children.Count == 0) panel.Children.Add(Secondary(T("当前只有自己，后来加入的人收不到这条消息。", "Only you are here. People who join later won't receive this message.")));
        return panel;
    }
    private Task ShowAudience()
    {
        var hash = visibleAudience;
        if (hash == "" || ChatAccessNow.Audience != hash) throw new IOException("CONTENT_PAUSED");
        return InCallDialog(T("当前接收设备", "Current recipients"), RecipientPanel(Recipients()), "",
            current: () => call.Str("audience") == hash && ChatAccessNow.Audience == hash);
    }
    private void UpdateComposer()
    {
        if (composer == null || audienceLine == null || sendText == null || attach == null || bytesLine == null) return;
        var recipients = Recipients();
        var access = ChatAccessNow;
        visibleAudience = access.Audience;
        visibleRound = access.Round;
        bool maintenance = (lobby?["maintenance"]).Bool("active");
        var first = string.Join(T("、", ", "), recipients.Take(3).Select(MemberName));
        var target = visibleAudience == "" ? T("等待已核验的接收范围", "Waiting for a verified audience") :
            recipients.Length == 0 ? T("仅自己", "Only you") :
            recipients.Length == 1 ? T("发给 1 台设备", "To 1 device") :
            T($"发给 {recipients.Length} 台设备", $"To {recipients.Length} devices");
        var detail = visibleAudience == "" || recipients.Length == 0 ? target :
            target + "  ·  " + first + (recipients.Length > 3 ? "…" : "");
        audienceLine.Text = compactChat && systemUI.TextScaleFactor > 1.25 ? target : detail;
        audienceLine.MaxLines = compactChat ? 1 : 2;
        audienceLine.TextTrimming = TextTrimming.CharacterEllipsis;
        if (reviewAudience != null)
        {
            reviewAudience.IsEnabled = visibleAudience != "";
            AutomationProperties.SetName(reviewAudience, T("核对接收设备，", "Check recipients, ") + detail);
            ToolTipService.SetToolTip(reviewAudience, detail);
        }
        if (composer.IsEnabled != access.CanEdit) composer.IsEnabled = access.CanEdit;
        sendText.IsEnabled = access.CanSend && chat.CanSend && !submitting && !composing;
        attach.IsEnabled = access.CanSend && !pickingFile && !maintenance && !chat.SendingFile && chat.Pending == null;
        if (cancelUpload != null) cancelUpload.Visibility = Visible(chat.SendingFile);
        RefreshFileExpiry();
        foreach (var (row, button) in restoreButtons) button.IsEnabled = !composing && chat.CanRestore(row, Entry);
        var warning = chat.Rejected ? T("超出 4096 字节。已保留原稿，请先编辑再发送。", "Over 4096 bytes. Edit the retained draft before sending.") :
            !string.IsNullOrWhiteSpace(chat.Draft) && !DesktopText.CanSend(chat.Draft) ? T("请移除文本中的控制字符。", "Remove control characters before sending.") :
            chat.Draft != "" && access.CanSend && chat.DraftAudience != visibleAudience ? T("接收范围有变化，发送前请重新核对。", "Recipients changed. Review before sending.") :
            !access.CanSend && !access.Switching ? T("可以继续编辑，安全连接就绪后即可发送。", "Keep editing. Sending resumes when the secure connection is ready.") :
            maintenance ? T("维护中，暂停发送新附件。", "New attachments are paused for maintenance.") :
            recipients.Length == 0 && chat.Draft == "" ? T("其他成员加入后即可发送附件。", "Send attachments once another member joins.") : "";
        int bytes = Encoding.UTF8.GetByteCount(chat.Draft);
        bytesLine.Text = warning != "" ? warning :
            T($"Shift+Enter 换行   ·   {bytes}/4096 字节", $"Shift+Enter for a new line   ·   {bytes}/4096 bytes");
        bytesLine.Visibility = Visible(!compactChat || warning != "" || bytes > 3500);
        UpdateLatest();
    }
    private async Task PostText()
    {
        if (submitting || composing || !chat.CanSend || !ChatAccessNow.CanSend || !Online || visibleRound != Group) return;
        var audience = visibleAudience;
        var entry = Entry;
        var text = chat.Draft;
        var recipients = Recipients();
        var owner = sessionNumber;
        submitting = true;
        UpdateComposer();
        try
        {
            if (chat.DraftAudience != audience && !await InCallDialog(T("接收范围已变化", "Recipients changed"),
                Stack(RecipientPanel(recipients), Text(text)), T("发给上述设备", "Send to these devices"),
                canConfirm: () => ChatAccessNow.CanSend && chat.CanSend && text == chat.Draft,
                current: () => call.Str("audience") == audience)) return;
            RequireEntry(entry, owner);
            if (!ChatAccessNow.CanSend || audience == "" || audience != call.Str("audience") || text != chat.Draft)
                throw new IOException("RECIPIENTS_CHANGED");
            var round = Group;
            var author = call.Rows("peers").Single(p => p.Bool("self"));
            var snapshot = new JsonObject
            {
                ["entry"] = entry, ["hash"] = audience, ["text"] = text, ["self"] = true, ["sender"] = entry,
                ["author"] = ChatTimeline.SnapshotIdentity(author),
                ["name"] = MemberName(me), ["sentAt"] = DateTimeOffset.Now.ToUnixTimeMilliseconds(),
                ["audience"] = new JsonArray(recipients.Select(ChatTimeline.SnapshotIdentity).ToArray())
            };
            var row = chat.Begin(snapshot);
            if (row == null) return;
            if (ChatVisible) enteringSequence = row.Sequence;
            if (composer != null) composer.Text = "";
            followLatest = true;
            UpdateComposer();
            QueueLatest();
            var succeeded = false;
            try
            {
                await Rpc("chat", new { entry, group = round, audience, text });
                succeeded = true;
            }
            finally
            {
                if (chat.Finish(row, succeeded)) Repaint(row);
            }
        }
        finally
        {
            if (Entry == entry)
            {
                submitting = false;
                UpdateComposer();
                if (ChatVisible && sendText?.FocusState != FocusState.Unfocused) composer?.Focus(FocusState.Keyboard);
            }
        }
    }
    private void AppendMessage(JsonNode row)
    {
        if (chat.Receive(row) is not { } message) return;
        if (message.Own) followLatest = true;
        if (followLatest && ChatVisible) enteringSequence = message.Sequence;
        UpdateComposer();
        UpdateDock();
        QueueLatest();
    }
    internal void RecycleMessage(ChatTimeline.Message row, MessageCell cell)
    {
        if (visibleCells.TryGetValue(row, out var current) && current == cell)
        {
            visibleCells.Remove(row);
            restoreButtons.Remove(row);
            fileCells.Remove(row);
        }
    }
    internal void RealizeMessage(ChatTimeline.Message row, MessageCell cell)
    {
        if (row.Snapshot.Str("entry") != Entry || closed) return;
        visibleCells[row] = cell;
        var snapshot = row.Snapshot;
        var continuation = chat.IsContinuation(row);
        var who = row.Own ? T("我", "You") : snapshot["author"] is { } sender ? MemberName(sender) : snapshot.Str("name");
        if (!row.Own && snapshot["author"].Str("fingerprint") is { Length: > 0 } fp) who += "  ·  " + Short(fp);
        var time = DateTimeOffset.FromUnixTimeMilliseconds(snapshot.Num("sentAt")).ToLocalTime().ToString("HH:mm", DisplayCulture);
        var when = row.Status switch
        {
            ChatTimeline.Delivery.Pending => T("发送中", "Sending"),
            ChatTimeline.Delivery.Failed => T("未确认发送", "Unconfirmed"),
            _ => time
        };
        var info = Tool("\uE946", T("发送时的设备", "Devices at send time"), () =>
        {
            var panel = RecipientPanel(snapshot.Rows("audience"));
            panel.Children.Insert(0, Heading(T("接收范围", "Recipients"), 16));
            if (snapshot["author"] is { } author) panel.Children.Insert(0, DeviceIdentity(author));
            return ReadInCall(T("发送时的设备", "Devices at send time"), panel);
        });
        Identify(info, $"ChatDevices{row.Sequence}");
        info.Width = info.MinHeight = info.Height = 28;
        info.Content = Glyph("\uE946", 14);
        var body = Stack();
        bool onColor = row.Own && row.File == null && row.Status != ChatTimeline.Delivery.Failed;
        if (row.File != null) body.Children.Add(FileCard(row));
        else
        {
            var text = Text(snapshot.Str("text"), 15, onColor ? "ChirpOnCover" : "ChirpBody");
            text.IsTextSelectionEnabled = true;
            body.Children.Add(text);
            if (row.Status == ChatTimeline.Delivery.Failed)
            {
                var restore = restoreButtons[row] = ActionButton(T("恢复到草稿", "Restore draft"), () =>
                {
                    if (!composing && composer != null && chat.Restore(row, Entry))
                    {
                        protocol?.Notify("logs", new { action = "restoreDraft" });
                        composer.Text = chat.Draft;
                        composer.SelectionStart = composer.Text.Length;
                        composer.Focus(FocusState.Programmatic);
                    }
                    else Notice(T("请先处理当前草稿。", "Finish the current draft first."));
                    return Task.CompletedTask;
                });
                restore.IsEnabled = !composing && chat.CanRestore(row, Entry);
                Identify(restore, $"ChatRestore{row.Sequence}");
                var restoreHint = T("只放回当前房间的空草稿，不会自动发送。", "Restore into an empty draft without sending.");
                AutomationProperties.SetHelpText(restore, restoreHint);
                ToolTipService.SetToolTip(restore, restoreHint);
                body.Children.Add(restore);
            }
        }
        body.Spacing = 8;
        var bubble = new Border
        {
            Style = Design(onColor ? "ChirpOutgoing" : "ChirpIncoming"),
            HorizontalAlignment = row.Own ? HorizontalAlignment.Right : HorizontalAlignment.Left, Child = body
        };
        if (continuation) bubble.CornerRadius = row.Own ? new CornerRadius(16, 6, 6, 16) : new CornerRadius(6, 16, 16, 6);
        if (!row.Own) bubble.Margin = new Thickness(36, 0, 0, 0);
        if (row.Own && !onColor) bubble.CornerRadius = new CornerRadius(16, 5, 16, 16);
        StackPanel message;
        if (continuation && row.File == null && row.Status is ChatTimeline.Delivery.Incoming or ChatTimeline.Delivery.Sent)
        {
            // Only identical signed author snapshots can share a byline. Each
            // message retains its own time, recipients and accessible identity.
            var stamp = Line(Secondary(time, 12), trailing: Glyph("\uE946", 13));
            stamp.ColumnSpacing = 5;
            info.Width = double.NaN;
            info.Content = stamp;
            info.Padding = new Thickness(6, 0, 6, 0);
            info.VerticalAlignment = VerticalAlignment.Bottom;
            Label(info, $"{who}  ·  {time}  ·  " + T("发送时的设备", "Devices at send time"));
            FrameworkElement leading = info;
            if (!row.Own)
            {
                // The first byline may already have scrolled out of view.
                leading = Portrait(snapshot["author"], 24);
                leading.Margin = new Thickness(2, 0, 6, 0);
                bubble.Margin = default;
            }
            var inline = Line(bubble, leading, row.Own ? null : info);
            inline.ColumnSpacing = 4;
            message = Stack(inline);
        }
        else
        {
            var byline = row.Status == ChatTimeline.Delivery.Failed
                ? Text(who + "   ·   " + when, 13, "ChirpDanger")
                : Secondary(who + "   ·   " + when);
            var header = Line(byline, row.Own ? null : Portrait(snapshot["author"], 28), info);
            header.ColumnSpacing = 8;
            header.HorizontalAlignment = row.Own ? HorizontalAlignment.Right : HorizontalAlignment.Left;
            message = Stack(header, bubble);
        }
        message.MaxWidth = 510;
        message.Spacing = 4;
        message.HorizontalAlignment = row.Own ? HorizontalAlignment.Right : HorizontalAlignment.Left;
        message.Margin = new Thickness(row.Own ? 22 : 0, continuation ? 0 : 3, row.Own ? 0 : 22, 0);
        cell.Content = message;
        if (row.Sequence == enteringSequence)
        {
            // Consume once, so recycled cells and receipt updates do not move.
            enteringSequence = -1;
            if (followLatest && ChatVisible) Reveal(message, 6, 175);
        }
    }
    private void Repaint(ChatTimeline.Message row)
    {
        if (visibleCells.TryGetValue(row, out var cell)) RealizeMessage(row, cell);
    }
    private void DropChatView()
    {
        if (messages != null) messages.ItemsSource = null;
        messages = null;
        enteringSequence = -1;
        ObserveScroll();
        composer = null;
        sendText = attach = latest = reviewAudience = cancelUpload = null;
        emptyTranscript = null;
        bytesLine = recentHint = audienceLine = null;
        visibleCells.Clear();
        restoreButtons.Clear();
        fileCells.Clear();
        compositionTicket++;
        composing = scrolling = false;
    }
    private void ClearTranscript()
    {
        DropChatView();
        chat.Clear();
        ClearTransferUI();
        submitting = false;
        followLatest = true;
        visibleAudience = visibleRound = "";
    }
}
