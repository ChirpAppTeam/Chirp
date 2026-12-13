using System.Security.Cryptography;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;

namespace Chirp;

public sealed partial class MainPage
{
    private bool pickingFile;
    private int cacheGeneration;
    private readonly Dictionary<ChatTimeline.Message, FileElements> fileCells = new();
    private readonly SemaphoreSlim thumbnailSlots = new(2);
    private sealed record FileElements(TextBlock Status, TextBlock Receipt, ProgressBar Progress, StackPanel Commands)
    {
        internal string LastActions = "";
        internal Image? Thumbnail;
        internal Button? OpenThumbnail;
        internal readonly TextBlock Expiry = Secondary("");
        internal readonly TextBlock Export = Text("", 13, "ChirpAccent");
        internal Button? Save;
        internal long LastExpiryTick;
    }
    private static string MimeType(string path) => Path.GetExtension(path).ToLowerInvariant() switch
    {
        ".jpg" or ".jpeg" or ".jpe" or ".jfif" or ".pjp" or ".pjpeg" => "image/jpeg",
        ".png" => "image/png", ".gif" => "image/gif", ".webp" => "image/webp",
        ".heif" => "image/heif", ".heic" or ".hif" => "image/heic", _ => "application/octet-stream"
    };
    private static bool LocalSelection(string path) =>
        Path.IsPathFullyQualified(path) && path.Length > 3 && char.IsAsciiLetter(path[0]) &&
        path[1] == ':' && path[2] == '\\' && !path.AsSpan(2).Contains(':') &&
        (File.GetAttributes(path) & (FileAttributes.Directory | FileAttributes.ReparsePoint | FileAttributes.Device)) == 0;

    private Button AttachmentPicker()
    {
        var picker = new MenuFlyout();
        void Add(string caption, string glyph, bool photos)
        {
            var item = Identify(new MenuFlyoutItem { Text = caption, Icon = Glyph(glyph) }, photos ? "ChoosePhoto" : "ChooseFile");
            item.Click += async (_, _) => await Run(() => PickFile(photos));
            picker.Items.Add(item);
        }
        Add(T("选择照片", "Choose a photo"), "\uEB9F", true);
        Add(T("选择文件", "Choose a file"), "\uE8A5", false);
        var button = new Button { Style = Design("ChirpTool"), Content = Glyph("\uE723", 19), Flyout = picker };
        Label(button, T("选择文件或照片", "Choose a file or photo"));
        return button;
    }
    private async Task PickFile(bool photos)
    {
        if (pickingFile || !ChatAccessNow.CanSend || !Online || visibleAudience == "" || chat.Pending != null || chat.SendingFile) return;
        var owner = sessionNumber;
        var entry = Entry;
        var audience = visibleAudience;
        var maintenance = (lobby?["maintenance"]).Num("revision");
        int version = cacheGeneration;
        var recipients = Recipients();
        bool Current() => version == cacheGeneration && call.Str("audience") == audience &&
            maintenance == (lobby?["maintenance"]).Num("revision") && !(lobby?["maintenance"]).Bool("active");
        void Check(bool sending = false)
        {
            RequireEntry(entry, owner);
            if ((lobby?["maintenance"]).Bool("active")) throw new IOException("MAINTENANCE");
            if (!Current()) throw new IOException("RECIPIENTS_CHANGED");
            if (sending && !ChatAccessNow.CanSend) throw new IOException("CONTENT_PAUSED");
        }
        pickingFile = true;
        UpdateComposer();
        try
        {
            Check();
            var cache = await Rpc("cache", new { entry });
            Check();
            var epoch = cache.Num("epoch");
            var path = photos
                ? await Dialogs.Open(Owner, ".jpg", ".jpeg", ".png", ".heif", ".heic", ".webp", ".gif", ".jpe", ".jfif", ".hif", ".pjp", ".pjpeg")
                : await Dialogs.Open(Owner, "*");
            if (path == null) return;
            Check();
            protocol?.Notify("logs", new { action = photos ? "selectPhoto" : "selectFile" });
            if (!LocalSelection(path)) throw new IOException("ATTACHMENT_INVALID");
            // Hold a read-only share through consent and the engine's own open.
            // The thumbnail and the encrypted stream must refer to the same file.
            using var source = new FileStream(path, FileMode.Open, FileAccess.Read, FileShare.Read);
            long size = source.Length;
            if (size > 100L * 1024 * 1024) throw new IOException("FILE_TOO_LARGE");
            if (recipients.Length == 0)
            {
                await ReadInCall(T("暂时没有接收人", "No recipients yet"),
                    Text(T("至少有一位其他正式成员后，请重新选择并发送文件。", "Choose the file again once another member has joined.")));
                return;
            }
            var mime = size <= 20L << 20 ? MimeType(path) : "application/octet-stream";
            byte[]? data = null;
            try
            {
                if (mime.StartsWith("image/", StringComparison.Ordinal))
                {
                    try { data = await Images.Thumbnail(path); }
                    catch (Exception e) when (e is not OperationCanceledException) { mime = "application/octet-stream"; }
                }
                Check();
                var details = Stack(Line(Caption(Path.GetFileName(path), Bytes(size)), Tile(data != null ? "\uEB9F" : "\uE8A5")));
                if (data is { Length: > 0 }) details.Children.Add(await Dialogs.Image(data, 132));
                Check();
                var imageSource = photos || MimeType(path).StartsWith("image/", StringComparison.Ordinal);
                if (imageSource && data == null) details.Children.Add(Secondary(T("无法生成预览，将按普通文件发送原件。", "No preview is available. The original will be sent as a file.")));
                if (imageSource) details.Children.Add(Secondary(T("原件可能包含位置、作者和拍摄时间等信息。", "The original may contain location, author or time metadata.")));
                details.Children.Add(Secondary(T("文件名和内容会发给下列设备。后来加入的成员无法领取此文件。", "The file and its name will be shared with these devices. Members who join later cannot collect it.")));
                details.Children.Add(RecipientPanel(recipients));
                var note = Secondary("");
                details.Children.Add(note);
                var confirm = recipients.Length == 1 ? T("发给这台设备", "Send to this device") :
                    T($"发给 {recipients.Length} 台设备", $"Send to {recipients.Length} devices");
                if (!await InCallDialog(T("确认发送附件", "Send attachment"), details, confirm, () =>
                {
                    var access = ChatAccessNow;
                    note.Text = !access.CanSend && !access.Switching ? T("等待安全连接，恢复后请再次核对接收设备。", "Waiting for a secure connection. Check the recipients again when it resumes.") :
                        chat.SendingFile || chat.Pending != null ? T("正在发送其他内容", "Another submission is in progress") : "";
                    note.Visibility = Visible(note.Text != "");
                }, () => ChatAccessNow.CanSend && !chat.SendingFile && chat.Pending == null, Current)) return;
                Check(true);
                await Rpc("sendFile", new { entry, audience, epoch, maintenance, path, mime, data });
            }
            finally { if (data != null) CryptographicOperations.ZeroMemory(data); }
        }
        finally
        {
            if (entry == Entry)
            {
                pickingFile = false;
                UpdateComposer();
            }
        }
    }
    private void TransferUpdated(JsonNode update)
    {
        if (chat.UpdateFile(update) is not { } row) return;
        if (fileCells.TryGetValue(row, out var view)) UpdateFileCard(row, view);
        if (update.Bool("owner")) UpdateComposer();
    }
    private FrameworkElement FileCard(ChatTimeline.Message row)
    {
        var file = row.File!;
        var name = Heading(file.Str("name"), 15);
        name.IsTextSelectionEnabled = true;
        var icon = file.Bool("image") ? "\uEB9F" : Path.GetExtension(file.Str("name")).ToLowerInvariant() switch
        {
            ".mp3" or ".m4a" or ".wav" or ".flac" or ".aac" or ".ogg" => "\uE8D6",
            ".mp4" or ".mov" or ".mkv" or ".webm" => "\uE8B2",
            ".pdf" or ".txt" or ".md" or ".json" or ".csv" or ".log" => "\uE8A5",
            _ => "\uE7C3"
        };
        var fileInfo = Stack(name, Secondary(Bytes(file.Num("size"))));
        fileInfo.Spacing = 2;
        var title = Line(fileInfo, Tile(icon, file.Bool("image") ? Tone.Iris : Tone.Amber));
        if (row.Cleared) return Stack(title, Secondary(T("本机缓存已清空", "Local cache cleared")));
        var status = Text("");
        var receipt = Secondary("");
        var progress = new ProgressBar { Maximum = 1, Height = 5 };
        Label(progress, T("附件传输进度", "File transfer progress"));
        var commands = Stack();
        var view = fileCells[row] = new FileElements(status, receipt, progress, commands);
        var box = Stack(title, status, progress, view.Expiry, receipt, commands, view.Export);
        box.Spacing = 7;
        if (file.Bool("thumbnail") && file.Bool("image"))
        {
            var thumbnail = view.Thumbnail = new Image { MaxHeight = 142, MaxWidth = 200, Stretch = Stretch.Uniform, HorizontalAlignment = HorizontalAlignment.Left };
            var open = view.OpenThumbnail = Identify(ActionButton(T("查看图片", "View image"), () => PreviewImage(row)),
                $"ChatThumbnail{row.Sequence}");
            open.Content = thumbnail;
            open.CornerRadius = new CornerRadius(9);
            open.Padding = new Thickness(3);
            Label(open, T("查看图片", "View image"));
            thumbnail.Loaded += async (_, _) =>
            {
                if (thumbnail.Source != null || !fileCells.TryGetValue(row, out var current) || current != view) return;
                await thumbnailSlots.WaitAsync();
                try
                {
                    if (row.Cleared || !thumbnail.IsLoaded || file.Str("entry") != Entry || !row.File.Bool("thumbnail")) return;
                    var image = await DecodeFile(row, true);
                    if (thumbnail.IsLoaded && !row.Cleared && file.Str("entry") == Entry && row.File.Bool("thumbnail") &&
                        fileCells.TryGetValue(row, out var active) && active == view && thumbnail.Source == null) thumbnail.Source = image;
                    else image.Dispose();
                }
                catch (Exception) { open.Visibility = Visibility.Collapsed; }
                finally { thumbnailSlots.Release(); }
            };
            thumbnail.Unloaded += (_, _) => ReleaseThumbnail(thumbnail);
            box.Children.Insert(1, open);
        }
        UpdateFileCard(row, view);
        return box;
    }
    private static void ReleaseThumbnail(Image thumbnail)
    {
        if (thumbnail.Source is SoftwareBitmapSource source)
        {
            thumbnail.Source = null;
            source.Dispose();
        }
    }
    private string TransferText(JsonNode file)
    {
        var stateName = file.Str("state");
        var phase = file.Str("phase");
        if (phase == "cancelled" && file.Str("problem") == "MAINTENANCE") return T("维护开始，已停止准备文件", "Maintenance started. Preparation stopped.");
        if (stateName == "cancelled" || phase == "cancelled") return T("发送已取消", "Upload cancelled");
        if (stateName == "expired")
            return file.Bool("cached") ? T("服务器副本已过期 · 本机可用", "Expired on server · Available locally") : T("文件已过期", "Expired");
        if (stateName == "delivered") return file.Bool("cached") ?
            T("已结束分发 · 本机可用", "Distribution ended · Available locally") : T("分发已结束", "Distribution ended");
        if (phase == "waiting" && stateName == "paused") return T("等待对方继续上传", "Waiting for sender to resume");
        if (phase == "waiting" && stateName != "completed") return T("等待上传完成", "Waiting for upload");
        if (phase is "uploading" or "downloading" && file.Num("rate") == 0) return T("优先保障通话，传输暂缓", "Transfer on hold for the call");
        return phase switch
        {
            "waiting" => T("等待下载", "Waiting to download"),
            "encrypting" => T("正在加密", "Encrypting"),
            "reserving" => T("正在预留", "Reserving space"),
            "uploading" => T("上传中", "Uploading"),
            "downloading" => T("下载中", "Downloading"),
            "confirming" => T("本机已校验 · 正在提交回执", "Verified locally · Sending receipt"),
            "paused" => file.Bool("owner") ? T("已暂停上传", "Upload paused") : T("已暂停下载", "Download paused"),
            "ready" => file.Bool("owner") ? T("已上传", "Uploaded") : T("已校验 · 本机可用", "Verified · Available locally"),
            "missed" => file.Bool("owner") ? T("未能发出，请重新选择文件。", "Not sent. Choose the file again.") :
                T("错过附件，请与发送者确认。", "Missed attachment. Check with the sender."),
            "receiptPending" => file.Bool("running") ? T("本机可用 · 正在重试回执", "Available locally · Retrying receipt") :
                T("本机可用 · 回执未确认", "Available locally · Receipt pending"),
            "cancelPending" => T("尚未确认取消", "Cancellation unconfirmed"),
            _ => T("传输中断", "Transfer interrupted")
        };
    }
    private string ReceiptSummary(JsonNode? counts) => counts == null ? "" :
        T($"已报接收 {counts.Num("Received")}  ·  等待 {counts.Num("Pending")}  ·  跳过 {counts.Num("Skipped")}",
            $"Reported {counts.Num("Received")}  ·  Pending {counts.Num("Pending")}  ·  Skipped {counts.Num("Skipped")}");
    private void RefreshFileExpiry()
    {
        if (messages is not { IsLoaded: true } || section != "stage" || stageColumns?.RightVisible != true) return;
        var now = UnixNow;
        foreach (var (row, view) in fileCells)
            if (view.LastExpiryTick != now && view.Expiry.Visibility == Visibility.Visible && row.File is { } file)
                UpdateExpiry(view, file, now);
    }
    private void UpdateExpiry(FileElements view, JsonNode file, long now)
    {
        var expires = file.Num("expires");
        view.LastExpiryTick = now;
        bool show = expires > 0 && file.Str("state") is not ("cancelled" or "delivered" or "expired") &&
            file.Str("phase") is not ("cancelled" or "missed");
        view.Expiry.Visibility = Visible(show);
        if (!show) return;
        var remaining = Math.Max(0, expires - now);
        var time = $"{remaining / 60}:{remaining % 60:00}";
        view.Expiry.Text = remaining > 0 ? T($"服务器副本还剩 {time}", $"Server copy expires in {time}") :
            T("已到有效期，等待服务器更新", "Expiry reached. Waiting for an update.");
    }
    private void UpdateExport(ChatTimeline.Message row)
    {
        if (!fileCells.TryGetValue(row, out var view)) return;
        if (view.Save != null) view.Save.IsEnabled = !row.Saving;
        view.Export.Visibility = Visible(row.Saving || row.Saved);
        view.Export.Text = row.Saving ? T("正在保存…", "Saving…") : row.Saved ?
            T("已保存到所选文件夹", "Saved to the selected folder") : "";
    }
    private void UpdateFileCard(ChatTimeline.Message row, FileElements view)
    {
        if (row.Cleared || row.File is not { } file) return;
        if (!file.Bool("thumbnail") && view.Thumbnail is { } thumbnail)
        {
            if (view.OpenThumbnail != null) view.OpenThumbnail.Visibility = Visibility.Collapsed;
            ReleaseThumbnail(thumbnail);
        }
        var phase = file.Str("phase");
        var remote = file.Str("state");
        var owner = file.Bool("owner");
        var running = file.Bool("running");
        var cached = file.Bool("cached");
        var stopped = remote is "expired" or "cancelled" or "delivered" || phase is "missed" or "cancelled" || owner && remote == "completed";
        var total = file.Num("total");
        var transferred = Math.Clamp(file.Num("progress"), 0, Math.Max(0, total));
        if (view.OpenThumbnail != null) view.OpenThumbnail.IsEnabled = cached;
        var showProgress = running && !stopped && total > 0 && phase is not ("confirming" or "receiptPending");
        view.Progress.Visibility = Visible(showProgress);
        view.Progress.IsIndeterminate = showProgress && phase is "encrypting" or "reserving";
        view.Progress.Value = total > 0 ? (double)transferred / total : 0;
        var status = TransferText(file);
        if (showProgress && !view.Progress.IsIndeterminate)
        {
            status += $"  ·  {transferred * 100 / total}%  ·  {Bytes(transferred)} / {Bytes(total)}";
            if (file.Num("rate") is > 0 and < 8388608) status += T(" · 限速", " · Limited");
        }
        if (file.Str("problem") != "" && (!stopped || phase == "missed")) status += "\n" + Error(file.Str("problem"));
        view.Status.Style = Design(phase is "failed" or "missed" or "cancelPending" ? "ChirpDanger" :
            cached && !running ? "ChirpMintText" : "ChirpBody");
        view.Status.Text = status;
        view.Receipt.Text = file.Bool("hidden") && owner ? T("服务端不再提供此回执。", "Delivery details are no longer available.") : ReceiptSummary(file["delivery"]);
        UpdateExpiry(view, file, UnixNow);
        view.Receipt.Visibility = Visible(view.Receipt.Text != "");
        string key = $"{phase}|{remote}|{cached}|{running}|{file.Bool("posted")}|{file.Bool("needsCancel")}|{file.Bool("paused")}|{file.Bool("hidden")}";
        if (view.LastActions == key) return;
        view.LastActions = key;
        view.Commands.Children.Clear();
        view.Save = null;
        var actions = Row();
        Button Command(string id, string label, Func<Task> run, bool primary = false, string? icon = null)
        {
            var button = Identify(ActionButton(label, run, primary, icon), $"ChatFile{row.Sequence}{id}");
            if (id == "Cancel") button.Style = Design("ChirpDestructiveButton");
            button.Padding = new Thickness(9, 6, 9, 6);
            actions.Children.Add(button);
            return button;
        }
        bool cancelPending = file.Bool("needsCancel");
        if (!stopped && !cancelPending)
        {
            if ((running || phase == "waiting") && (owner ? file.Bool("posted") : !cached))
                Command("Pause", T("暂停", "Pause"), () => FileAction(row, "pause"));
            if (!running && (phase is "failed" or "paused" or "receiptPending" || phase == "waiting" && remote == "completed") && (!owner || cached))
                Command("Resume", phase == "receiptPending" ? T("重试回执", "Send receipt") :
                    phase == "failed" ? T("重试", "Retry") : owner ? T("继续上传", "Resume upload") :
                    phase == "paused" ? T("继续下载", "Resume download") : T("下载", "Download"),
                    () => FileAction(row, "resume"), true);
        }
        if (owner && (!stopped || cancelPending))
            Command("Cancel", cancelPending ? T("重试取消", "Retry cancellation") : T("取消发送", "Cancel upload"), () => FileAction(row, "cancel"));
        if (cached)
        {
            if (file.Bool("image")) Command("Preview", T("预览", "Preview"), () => PreviewImage(row), icon: "\uE890");
            view.Save = Command("Save", T("另存", "Save"), () => SaveAttachment(row), icon: "\uE74E");
        }
        if (owner && file.Bool("posted") && !file.Bool("hidden"))
            Command("Delivery", T("投递回执", "Delivery"), () => Delivery(row));
        view.Commands.Children.Add(actions);
        view.Commands.Visibility = Visible(actions.Children.Count != 0);
        UpdateExport(row);
    }
    private void CheckFile(ChatTimeline.Message row)
    {
        if (row.Cleared || row.Snapshot.Str("entry") != Entry || Entry == "" || !Online) throw new OperationCanceledException();
    }
    private async Task FileAction(ChatTimeline.Message row, string action)
    {
        CheckFile(row);
        if (action == "cancel" && !row.File.Bool("needsCancel") &&
            !await InCallDialog(T("取消发送？", "Cancel upload?"),
                Stack(Heading(row.File.Str("name"), 16), Text(T("已经交付的文件、缩略图和密钥无法收回。", "Already delivered file data, thumbnails and keys cannot be withdrawn."))),
                T("取消发送", "Cancel upload"), canConfirm: () => !row.Cleared &&
                    row.File.Str("state") is not ("expired" or "completed" or "cancelled" or "delivered"),
                danger: true, dismiss: T("保留传输", "Keep upload"))) return;
        CheckFile(row);
        await Rpc("fileAction", new { entry = Entry, id = row.FileID, action });
    }
    private async Task Delivery(ChatTimeline.Message row)
    {
        CheckFile(row);
        var result = await Rpc("delivery", new { entry = Entry, id = row.FileID });
        CheckFile(row);
        if (result == null) return;
        TransferUpdated(result);
        var summary = Text("");
        var progress = new ProgressBar { Maximum = 1 };
        Label(progress, T("接收端已报告的比例", "Share of recipients reporting receipt"));
        await ReadInCall(T("投递回执", "Delivery receipts"), Stack(Heading(result.Str("name"), 17), progress, summary,
            Secondary(T("回执由接收端自报，无法证明文件已被打开。", "Recipients report delivery themselves. A receipt does not show whether anyone opened the file."))), () =>
        {
            var counts = row.File?["delivery"];
            var total = counts.Num("Received") + counts.Num("Skipped") + counts.Num("Pending");
            progress.Visibility = Visible(total > 0);
            progress.Value = total > 0 ? (double)counts.Num("Received") / total : 0;
            summary.Text = row.File.Bool("hidden") ? T("服务端不再提供此回执。", "Delivery details are no longer available.") :
                counts == null ? T("尚无回执", "No receipts yet") : ReceiptSummary(counts);
        });
    }
    private async Task<SoftwareBitmapSource> DecodeFile(ChatTimeline.Message row, bool thumb)
    {
        CheckFile(row);
        var file = row.File!;
        long size = thumb ? 6144 : file.Num("size");
        if (size is <= 0 or > 20971520) throw new IOException("ATTACHMENT_INVALID");
        var bytes = new byte[(int)size];
        try
        {
            var used = 0;
            for (int index = 0; ; index++)
            {
                CheckFile(row);
                var part = await Rpc("preview", new { entry = Entry, id = row.FileID, thumb, index });
                var data = part.Data();
                try
                {
                    if (data.Length == 0 || data.Length > bytes.Length - used ||
                        !part.Bool("done") && (thumb || data.Length != 262144)) throw new IOException("ATTACHMENT_INVALID");
                    data.CopyTo(bytes, used);
                    used += data.Length;
                }
                finally { CryptographicOperations.ZeroMemory(data); }
                if (part.Bool("done")) break;
            }
            CheckFile(row);
            if (used != size && !thumb) throw new IOException("ATTACHMENT_INVALID");
            var actual = thumb ? bytes[..used] : bytes;
            try
            {
                using var bitmap = await Images.AttachmentImage(actual, thumb ? 256 : 2048);
                CheckFile(row);
                var image = new SoftwareBitmapSource();
                try
                {
                    await image.SetBitmapAsync(bitmap);
                    CheckFile(row);
                    if (!row.File.Bool(thumb ? "thumbnail" : "cached")) throw new OperationCanceledException();
                    return image;
                }
                catch { image.Dispose(); throw; }
            }
            finally { if (thumb) CryptographicOperations.ZeroMemory(actual); }
        }
        finally { CryptographicOperations.ZeroMemory(bytes); }
    }
    private async Task PreviewImage(ChatTimeline.Message row)
    {
        CheckFile(row);
        // Count the user action once, independent of thumbnail rendering
        // and the number of records required to display the original.
        protocol?.Notify("logs", new { action = "previewAttachment" });
        SoftwareBitmapSource bitmap;
        try { bitmap = await DecodeFile(row, false); }
        catch (Exception e) when (e is not OperationCanceledException && e is not ProtocolException)
        { throw new IOException("ATTACHMENT_INVALID", e); }
        var preview = new Image { Source = bitmap, Stretch = Stretch.Uniform };
        try
        {
            CheckFile(row);
            Label(preview, row.File.Str("name"));
            var viewport = Identify(new ScrollViewer
            {
                Content = preview, ZoomMode = ZoomMode.Enabled, MinZoomFactor = 1, MaxZoomFactor = 6,
                Height = Math.Clamp(XamlRoot.Size.Height - 365, 130, 520),
                HorizontalScrollMode = ScrollMode.Enabled, VerticalScrollMode = ScrollMode.Enabled,
                HorizontalScrollBarVisibility = ScrollBarVisibility.Auto, VerticalScrollBarVisibility = ScrollBarVisibility.Auto,
                HorizontalContentAlignment = HorizontalAlignment.Center, VerticalContentAlignment = VerticalAlignment.Center
            }, "ImagePreview");
            viewport.SizeChanged += (_, args) =>
            {
                preview.Width = Math.Max(1, args.NewSize.Width - 2);
                preview.Height = Math.Max(1, args.NewSize.Height - 2);
            };
            var scale = Secondary("100%");
            Task Zoom(float amount)
            {
                float zoom = Math.Clamp(amount, 1f, 6f);
                var ratio = zoom / Math.Max(1f, viewport.ZoomFactor);
                double Center(double offset, double size) => Math.Max(0, (offset + size * .5) * ratio - size * .5);
                viewport.ChangeView(Center(viewport.HorizontalOffset, viewport.ViewportWidth),
                    Center(viewport.VerticalOffset, viewport.ViewportHeight), zoom, true);
                return Task.CompletedTask;
            }
            var smaller = Tool("\uE71F", T("缩小", "Zoom out"), () => Zoom(viewport.ZoomFactor / 2));
            var larger = Tool("\uE8A3", T("放大", "Zoom in"), () => Zoom(viewport.ZoomFactor * 2));
            var fit = ActionButton(T("适合窗口", "Fit"), () => Zoom(1));
            void Sync()
            {
                scale.Text = viewport.ZoomFactor.ToString("P0", DisplayCulture);
                fit.IsEnabled = smaller.IsEnabled = viewport.ZoomFactor > 1;
                larger.IsEnabled = viewport.ZoomFactor < 6;
            }
            viewport.ViewChanged += (_, _) => Sync();
            preview.DoubleTapped += (_, args) => { args.Handled = true; _ = Zoom(viewport.ZoomFactor > 1 ? 1 : 2); };
            Sync();
            await InCallDialog(row.File.Str("name"), Stack(viewport, Row(smaller, scale, larger, fit)), "",
                current: () => !row.Cleared && row.File.Bool("cached"));
        }
        finally { preview.Source = null; bitmap.Dispose(); }
    }
    private async Task SaveAttachment(ChatTimeline.Message row)
    {
        CheckFile(row);
        if (!await InCallDialog(T("另存到文件夹", "Save to folder"), Stack(Heading(row.File.Str("name"), 17),
            Text(T("将保存解密后的文件。请检查目标文件夹和云同步设置，打开前确认来源可信。不会覆盖同名文件。", "This saves a decrypted copy. Check the folder and cloud sync. Verify the source before opening. Existing files are never replaced."))),
            T("选择文件夹", "Choose folder"), current: () => !row.Cleared && row.File.Bool("cached"))) return;
        CheckFile(row);
        protocol?.Notify("logs", new { action = "prepareExport" });
        var path = await Dialogs.Folder(Owner);
        CheckFile(row);
        if (path == null) return;
        row.Saving = true;
        row.Saved = false;
        UpdateExport(row);
        try
        {
            var saved = await Rpc("saveFile", new { entry = Entry, id = row.FileID, path });
            CheckFile(row);
            row.Saved = true;
            Notice(T($"已保存 {saved.Str("name")}", $"Saved {saved.Str("name")}"), InfoBarSeverity.Success);
        }
        finally { row.Saving = false; UpdateExport(row); }
    }
    private async Task CacheOptions()
    {
        protocol?.Notify("logs", new { action = "cacheSettings" });
        var owner = sessionNumber;
        var entry = Entry;
        if (entry == "") { Notice(T("当前没有房间缓存。", "No active room cache.")); return; }
        var info = await Rpc("cache", new { entry });
        RequireEntry(entry, owner);
        var summary = T($"预留 {Bytes(info.Num("reserved"))} / 512 MiB · {info.Num("count")} 项",
            $"Reserved {Bytes(info.Num("reserved"))} / 512 MiB · {info.Num("count")} items");
        var bar = new ProgressBar { Maximum = 536870912, Value = info.Num("reserved") };
        Label(bar, summary);
        var warning = T("清空会停止全部附件传输，聊天中的原文件将无法再次打开。文字、通话和已另存的文件保留。离开房间也会清空缓存。",
            "Clearing stops all transfers and removes access to these attachments. Messages, the call and exported files remain. Leaving also clears this cache.");
        var usage = T($"磁盘已用 {Bytes(info.Num("written"))}  ·  传输中 {info.Num("active")} 项",
            $"{Bytes(info.Num("written"))} on disk  ·  {info.Num("active")} active");
        if (!await InCallDialog(T("附件缓存", "Attachment cache"), Stack(
            Line(Caption(RoomName(call.Str("room")), usage), Thumbnail(SceneFor(call.Str("room")), 48)),
            Inset(Text(summary, 14, "ChirpHeading"), bar), Text(warning)),
            T("清空缓存", "Clear cache"), danger: true)) return;
        RequireEntry(entry, owner);
        await Rpc("clearCache", new { entry });
        Notice(T("附件缓存已清空", "Attachment cache cleared"), InfoBarSeverity.Success);
    }
    private void CacheCleared()
    {
        cacheGeneration++;
        chat.ClearAttachments();
        fileCells.Clear();
        foreach (var row in visibleCells.Keys.Where(x => x.Cleared).ToArray()) Repaint(row);
        UpdateComposer();
    }
    private void ClearTransferUI()
    {
        cacheGeneration++;
        pickingFile = false;
        fileCells.Clear();
    }
}
