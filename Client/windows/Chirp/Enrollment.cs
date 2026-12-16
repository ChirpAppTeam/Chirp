using System.Diagnostics;
using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private static readonly UTF8Encoding StrictUtf8 = new(false, true);

    private async Task<string?> RegistrationName(string title)
    {
        var nickname = Identify(new TextBox { Header = T("昵称", "Display name"), MaxLength = 160 }, "RegisterName");
        var hint = Secondary("");
        var name = Stack(nickname, hint);
        name.Spacing = 5;
        var form = Stack(Secondary((state?["site"]).Str("origin")), name,
            Line(Text(T("Chirp 会随机生成 20 位恢复密码，并将明文密码（.txt）和恢复文件（.chirpkey）保存到「文档」文件夹。",
                "Chirp will generate a random 20-character recovery password and save it as plain text (.txt) alongside your recovery file (.chirpkey) in Documents.")), DocumentIcon(true)));
        var input = Dialogs.Box(XamlRoot, title, form, T("取消", "Cancel"), T("生成离线备份", "Create offline backup"));
        void Check()
        {
            input.IsPrimaryButtonEnabled = DesktopText.ValidName(nickname.Text.Trim());
            var invalid = !input.IsPrimaryButtonEnabled && nickname.Text.Length != 0;
            hint.Text = invalid ? T("请输入 1～80 个字符的单行昵称。", "Use 1–80 characters on one line.") :
                T("这台服务器上的其他成员会看到这个昵称。", "Other members on this server can see this name.");
            hint.Style = Design(invalid ? "ChirpDanger" : "ChirpSecondary");
        }
        nickname.TextChanged += (_, _) => Check();
        Check();
        return await Dialogs.Show(input) == ContentDialogResult.Primary ? nickname.Text.Trim() : null;
    }

    private async Task<byte[]?> RecoveryPassword(string title)
    {
        var password = Identify(new PasswordBox { Header = T("恢复密码", "Recovery password"), MaxLength = 1024 }, "RecoveryPassword");
        var advice = Secondary(T("密码需为 16～1024 个 UTF-8 字节，包含首尾空格。请与恢复文件分开保管。", "Use 16–1024 UTF-8 bytes. Spaces count. Keep the password separate from the file."));
        var entry = Stack(password, advice);
        entry.Spacing = 5;
        var status = Secondary("");
        var form = Stack(Secondary((state?["site"]).Str("origin")),
            Line(Text(T("如果还能使用已登录的设备，建议优先配对。恢复需要管理员审批，也不会撤销丢失的设备。", "Pair from a signed-in device if possible. Recovery requires approval and leaves lost devices registered.")), DocumentIcon(true)),
            entry, status);
        var input = Dialogs.Box(XamlRoot, title, form, T("取消", "Cancel"), T("选择恢复文件", "Open file"));
        input.IsPrimaryButtonEnabled = false;
        status.Visibility = Visibility.Collapsed;
        password.PasswordChanged += (_, _) =>
        {
            int bytes;
            try { bytes = StrictUtf8.GetByteCount(password.Password); }
            catch (EncoderFallbackException) { bytes = 0; }
            input.IsPrimaryButtonEnabled = bytes is >= 16 and <= 1024;
            status.Text = bytes > 1024 ? T("密码过长，最多 1024 字节。", "Password too long. Use at most 1024 bytes.") :
                bytes < 16 ? T($"已输入 {bytes} 字节，至少 16 字节。", $"{bytes} bytes entered. Use at least 16.") :
                T($"{bytes} 字节", $"{bytes} bytes");
            status.Style = Design(input.IsPrimaryButtonEnabled ? "ChirpSecondary" : "ChirpDanger");
            status.Visibility = Visible(password.Password.Length != 0);
        };
        try
        {
            return await Dialogs.Show(input) == ContentDialogResult.Primary ? StrictUtf8.GetBytes(password.Password) : null;
        }
        finally { password.Password = ""; }
    }

    private StackPanel RegistrationDetails(RegistrationBackup files)
    {
        static Grid FileRow(string label, string path, string glyph, Tone tone)
        {
            var filename = Secondary(Path.GetFileName(path));
            filename.IsTextSelectionEnabled = true;
            filename.FlowDirection = FlowDirection.LeftToRight;
            var info = Stack(Text(label, 14, "ChirpHeading"), filename);
            info.Spacing = 3;
            return Line(info, Tile(glyph, tone));
        }

        var open = ActionButton(T("打开文件夹", "Open folder"), async () =>
        {
            if (!await Windows.System.Launcher.LaunchFolderPathAsync(files.Folder))
                throw new IOException("DOCUMENTS_OPEN_FAILED");
        }, glyph: "\uE8B7");
        var check = Glyph("\uE930", 15);
        check.Style = Design("ChirpMintIcon");
        var status = Line(Secondary(T("已保存到「文档」并通过校验", "Saved and verified in Documents")), check);
        status.ColumnSpacing = 6;
        var header = Stack(Heading(T("已为您生成账号离线备份密钥", "Your offline backup is ready"), 17), status);
        header.Spacing = 4;
        var saved = Inset(WithActions(header, Identify(open, "OpenRegistrationFolder"), 375), Rule(),
            FileRow(T("恢复密钥", "Recovery key"), files.KeyPath, "\uE72E", Tone.Blue),
            FileRow(T("恢复密码（明文）", "Recovery password (plain text)"), files.PasswordPath, "\uE8A5", Tone.Iris));
        saved.Padding = new Thickness(16, 14, 16, 14);
        saved.CornerRadius = new CornerRadius(14);

        var caution = Glyph("\uE7BA", 20);
        caution.Style = Design("ChirpAmberIcon");
        caution.VerticalAlignment = VerticalAlignment.Top;
        caution.Margin = new Thickness(0, 2, 0, 0);
        var warning = Stack(Identify(Text(T("请妥善保管这两份文件", "Keep both files safe"), 16, "ChirpAmberText"), "BackupWarning"),
            Text(T("这两份文件相当于传统聊天软件的账号和密码。请尽快将它们转移到安全的地方，分开保管，切勿发给他人。",
                "Together, these files act like a username and password in other chat apps. Move them to separate, secure locations as soon as possible. Never share them.")));
        warning.Spacing = 5;
        return Stack(saved, new Border
        {
            Style = Design("ChirpWaiting"), Padding = new Thickness(16, 14, 16, 14),
            CornerRadius = new CornerRadius(14), Child = Line(warning, caution)
        });
    }

    private async Task<bool> ConfirmRegistration(string title, StackPanel details)
    {
        const int delay = 5;
        var submit = T("提交注册申请", "Submit registration");
        string Countdown(int seconds) => T($"{submit}（{seconds} 秒）", $"{submit} ({seconds}s)");
        var box = Dialogs.Box(XamlRoot, title, details, T("取消", "Cancel"), Countdown(delay));
        box.IsPrimaryButtonEnabled = false;
        var elapsed = new Stopwatch();
        var timer = new DispatcherTimer { Interval = TimeSpan.FromMilliseconds(100) };
        int remaining = delay;
        box.Opened += (_, _) =>
        {
            elapsed.Start();
            timer.Start();
        };
        timer.Tick += (_, _) =>
        {
            var next = Math.Max(0, delay - (int)elapsed.Elapsed.TotalSeconds);
            if (remaining == next) return;
            remaining = next;
            box.PrimaryButtonText = remaining == 0 ? submit : Countdown(remaining);
            if (remaining != 0) return;
            timer.Stop();
            box.IsPrimaryButtonEnabled = true;
        };
        box.PrimaryButtonClick += (_, args) => args.Cancel = remaining != 0;
        try { return await Dialogs.Show(box) == ContentDialogResult.Primary; }
        finally { timer.Stop(); }
    }

    private InfoBar PendingWarning(string fingerprint) => new()
    {
        Severity = InfoBarSeverity.Warning, IsClosable = false, IsOpen = true,
        Title = T("将替换一份暂存身份", "A staged identity will be replaced"),
        Message = T("本机会删除下列设备的暂存密钥，服务器会保留设备登记。若要保留密钥，请取消并先登录。",
            "This PC will lose the staged key for the device below. Its registration stays on the server. Cancel and sign in first to keep it."),
        Content = CodeField(T("暂存设备完整指纹", "Staged device fingerprint"), fingerprint)
    };

    private Task<bool> DiscardDraft(bool exported) => Ask(T("退出本次申请？", "Discard this application?"),
        Text(exported ? T("退出后需要重新开始。刚生成的两份文件会保留，但不能用来恢复未提交的账号。请自行删除这两份文件。",
            "You'll need to start again. The two files will remain, but cannot restore an unsubmitted account. Please delete both files.") :
            T("本次资料尚未提交。退出后需要重新开始。", "Nothing has been submitted. You'll need to start again.")),
        T("退出申请", "Discard"), danger: true);

    private async Task Enroll(bool recover)
    {
        int owner = sessionNumber;
        string title = recover ? T("恢复账号", "Recover account") : T("注册账号", "Register");
        var name = recover ? "" : await RegistrationName(title);
        if (name == null) return;
        var secret = recover ? await RecoveryPassword(title) : RegistrationBackup.GeneratePassword();
        if (secret == null) return;
        byte[]? backup = null;
        RegistrationBackup? files = null;
        bool prepared = false;
        try
        {
            RequireSession(owner);
            if (recover)
            {
                backup = await ReadBackup(owner);
                if (backup is null) return;
            }
            var draft = await Rpc("prepareIdentity", new
            {
                action = recover ? "recover" : "register", name, secret, data = backup
            }) ?? throw new IOException("IDENTITY_STORE_UNAVAILABLE");
            prepared = true;
            if (!recover)
            {
                backup = draft.Data();
                draft.AsObject().Remove("data");
                var folder = Environment.GetFolderPath(Environment.SpecialFolder.MyDocuments, Environment.SpecialFolderOption.Create);
                files = new RegistrationBackup(folder, draft.Str("name"), DateTime.Today);
                await files.SaveAndVerify(backup, secret, (data, password) =>
                {
                    RequireSession(owner);
                    return Rpc("readBack", new { request = draft.Str("request"), secret = password, data });
                });
            }
            CryptographicOperations.ZeroMemory(secret);
            CryptographicOperations.ZeroMemory(backup);
            var replace = draft.Str("replace");
            var replacePending = draft.Str("replacePending");
            while (true)
            {
                RequireSession(owner);
                var details = files == null ? DeviceIdentity(draft) : RegistrationDetails(files);
                if (recover)
                {
                    details.Children.Insert(0, Pill(T("恢复文件已校验", "Recovery file verified")));
                    details.Children.Add(Secondary(T("提交后请在本机检查原申请，获批后在这里登录。向管理员核对申请编号和设备指纹，切勿提供文件或密码。", "Check the original request here and sign in here after approval. Share only the request ID and device fingerprint with the administrator, never the file or password.")));
                }
                if (replace != "")
                    details.Children.Add(Field(T("登录成功后将替换的本机身份", "Local identity replaced after successful sign-in"), replace));
                if (replacePending != "") details.Children.Add(PendingWarning(replacePending));
                var confirmed = recover
                    ? await Ask(title, details, replacePending == "" ? T("提交审批申请", "Submit for approval") :
                        T("替换并提交", "Replace and submit"), true)
                    : await ConfirmRegistration(title, details);
                if (confirmed) break;
                if (await DiscardDraft(!recover)) return;
            }
            RequireSession(owner);
            await LocalPresence();
            JsonNode? receipt;
            try { receipt = await Rpc("submitIdentity", new { request = draft.Str("request"), replace, replacePending }); }
            catch (ProtocolException e) when (e.Transient)
            {
                throw new IOException("APPLICATION_UNCONFIRMED", e);
            }
            catch (ProtocolException e) when (!recover && e.Message is "RESERVED_NICKNAME" or "INVALID")
            {
                await ReloadAccess();
                var row = state.Rows("accounts").FirstOrDefault(r => r.Bool("correctable") && r.Str("request") == draft.Str("request") &&
                    r.Str("fingerprint") == draft.Str("fingerprint"));
                if (row == null) throw;
                prepared = false;
                await SubmitMissingApplication(row);
                return;
            }
            prepared = false;
            if (receipt != null) await ShowReceipt(receipt);
        }
        finally
        {
            CryptographicOperations.ZeroMemory(secret);
            if (backup != null) CryptographicOperations.ZeroMemory(backup);
            if (sessionNumber == owner && !locking && !closed && !stopped)
            {
                if (prepared) await Rpc("cancelIdentity");
                // The request may be durably staged even if submitting timed out.
                await ReloadAccess();
            }
        }
    }
    private async Task<byte[]?> ReadBackup(int owner)
    {
        var path = await Dialogs.Open(Owner, RegistrationBackup.KeyExtension);
        RequireSession(owner);
        if (path == null) return null;
        if (!Path.GetExtension(path).Equals(RegistrationBackup.KeyExtension, StringComparison.OrdinalIgnoreCase))
            throw new IOException("RECOVERY_INVALID");
        try
        {
            var data = await Dialogs.ReadLimited(path, 4096);
            RequireSession(owner);
            if (data.Length == 0) throw new IOException("RECOVERY_INVALID");
            return data;
        }
        catch (Exception e) when (e is IOException or UnauthorizedAccessException) { throw new IOException("RECOVERY_INVALID", e); }
    }
}
