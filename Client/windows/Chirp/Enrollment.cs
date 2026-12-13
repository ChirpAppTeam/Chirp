using System.Security.Cryptography;
using System.Text;
using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private const string RecoveryExtension = ".chirpkey";
    private static readonly UTF8Encoding StrictUtf8 = new(false, true);

    private StackPanel RegistrationStep(int number)
    {
        string title = number switch
        {
            1 => T("填写资料", "Account details"),
            2 => T("保存并校验", "Save and verify"),
            _ => T("提交申请", "Submit application")
        };
        var progress = new ProgressBar { Maximum = 3, Value = number };
        Label(progress, T($"第 {number} 步，共 3 步", $"Step {number} of 3"));
        var icon = Tile(number switch { 1 => "\uE8FA", 2 => "\uE74E", _ => "\uE73E" });
        return Stack(Line(Heading(title, 18), icon, Pill($"{number} / 3")), progress);
    }

    private InfoBar PendingWarning(string fingerprint) => new()
    {
        Severity = InfoBarSeverity.Warning, IsClosable = false, IsOpen = true,
        Title = T("将替换一份暂存身份", "A staged identity will be replaced"),
        Message = T("本机将失去下列设备的暂存密钥，站点上的登记会保留。若要保留密钥，请取消并先登录。",
            "This PC will lose the staged key for the device below. Its registration stays on the site. Cancel and sign in first to keep it."),
        Content = CodeField(T("暂存设备完整指纹", "Staged device fingerprint"), fingerprint)
    };

    private Task<bool> DiscardDraft(bool exported) => Ask(T("退出本次申请？", "Discard this application?"),
        Text(exported ? T("退出后需要重新开始。已导出的恢复文件仍在保存位置，不能用它激活未提交的账号。",
            "You'll need to start again. Your exported file will remain, but it cannot activate an unsubmitted account.") :
            T("本次资料尚未提交。退出后需要重新开始。", "Nothing has been submitted. You'll need to start again.")),
        T("退出申请", "Discard"), danger: true);

    private async Task Enroll(bool recover)
    {
        int owner = sessionNumber;
        string title = recover ? T("恢复账号", "Recover account") : T("注册账号", "Register");
        var nickname = Identify(new TextBox { Header = T("昵称", "Display name"), MaxLength = 160 }, "RegisterName");
        var password = Identify(new PasswordBox { Header = T("恢复密码", "Recovery password"), MaxLength = 1024 }, "RecoveryPassword");
        var repeat = Identify(new PasswordBox { Header = T("再输入一次", "Repeat password"), MaxLength = 1024 }, "RecoveryConfirmation");
        var advice = Secondary(T("密码需为 16～1024 个 UTF-8 字节，包含首尾空格。请与恢复文件分开保管。", "Use 16–1024 UTF-8 bytes. Spaces count. Keep the password separate from the file."));
        var form = Stack(Secondary((state?["site"]).Str("origin")));
        if (recover)
            form.Children.Add(Line(Text(T("如果还能使用已登录的设备，建议优先配对。恢复需要管理员审批，也不会撤销丢失的设备。", "Pair from a signed-in device if possible. Recovery requires approval and leaves lost devices registered.")), DocumentIcon(true)));
        else
        {
            form.Children.Add(RegistrationStep(1));
            var name = Stack(nickname, Secondary(T("站点内的其他成员会看到这个昵称。", "Other members of this site can see this name.")));
            name.Spacing = 5;
            form.Children.Add(name);
        }
        var entry = Stack(password, advice);
        entry.Spacing = 5;
        form.Children.Add(entry);
        if (!recover) form.Children.Add(repeat);
        var status = Secondary("");
        form.Children.Add(status);
        var input = Dialogs.Box(XamlRoot, title, form, T("取消", "Cancel"),
            recover ? T("选择恢复文件", "Open file") : T("创建恢复文件", "Create file"));
        void Check()
        {
            int bytes;
            try { bytes = StrictUtf8.GetByteCount(password.Password); }
            catch (EncoderFallbackException) { bytes = 0; }
            var nameOK = recover || DesktopText.ValidName(nickname.Text.Trim());
            var match = recover || password.Password == repeat.Password;
            status.Text = !nameOK && nickname.Text.Length != 0 ? T("请输入 1～80 个字符的单行昵称。", "Use 1–80 characters on one line.") :
                bytes > 1024 ? T("密码过长，最多 1024 字节。", "Password too long. Use at most 1024 bytes.") :
                password.Password.Length > 0 && bytes < 16 ? T($"已输入 {bytes} 字节，至少 16 字节。", $"{bytes} bytes entered. Use at least 16.") :
                !match && repeat.Password.Length != 0 ? T("两次密码输入不同。", "The passwords differ.") : T($"{bytes} 字节", $"{bytes} bytes");
            var invalid = !nameOK && nickname.Text.Length != 0 || bytes > 1024 || password.Password.Length > 0 && bytes < 16 ||
                !match && repeat.Password.Length != 0;
            status.Style = Design(invalid ? "ChirpDanger" : "ChirpSecondary");
            status.Visibility = Visible(invalid || bytes != 0);
            input.IsPrimaryButtonEnabled = nameOK && bytes is >= 16 and <= 1024 && match;
        }
        password.PasswordChanged += (_, _) => Check();
        repeat.PasswordChanged += (_, _) => Check();
        nickname.TextChanged += (_, _) => Check();
        Check();
        byte[]? secret = null, backup = null;
        bool prepared = false;
        try
        {
            if (await Dialogs.Show(input) != ContentDialogResult.Primary) return;
            RequireSession(owner);
            secret = StrictUtf8.GetBytes(password.Password);
            password.Password = repeat.Password = "";
            if (recover)
            {
                backup = await ReadBackup(owner);
                if (backup is null) return;
            }
            var draft = await Rpc("prepareIdentity", new
            {
                action = recover ? "recover" : "register", name = recover ? "" : nickname.Text.Trim(), secret, data = backup
            }) ?? throw new IOException("IDENTITY_STORE_UNAVAILABLE");
            prepared = true;
            if (!recover)
            {
                backup = draft.Data();
                draft.AsObject().Remove("data");
                if (!await VerifySavedBackup(owner, draft, backup, secret)) return;
            }
            CryptographicOperations.ZeroMemory(secret);
            CryptographicOperations.ZeroMemory(backup);
            var replace = draft.Str("replace");
            var replacePending = draft.Str("replacePending");
            while (true)
            {
                RequireSession(owner);
                var details = DeviceIdentity(draft);
                details.Children.Insert(0, Pill(T("恢复文件已校验", "Recovery file verified")));
                if (!recover) details.Children.Insert(0, RegistrationStep(3));
                details.Children.Add(Secondary(T("提交后请在本机检查原申请，获批后在这里登录。向管理员核对申请编号和设备指纹，切勿提供文件或密码。", "Check the original request here and sign in here after approval. Share only the request ID and device fingerprint with the administrator, never the file or password.")));
                if (replace != "")
                    details.Children.Add(Field(T("登录成功后将替换的本机身份", "Local identity replaced after successful sign-in"), replace));
                if (replacePending != "") details.Children.Add(PendingWarning(replacePending));
                if (await Ask(title, details, replacePending == "" ? T("提交审批申请", "Submit for approval") :
                    T("替换并提交", "Replace and submit"), true)) break;
                if (await DiscardDraft(!recover)) return;
            }
            RequireSession(owner);
            await LocalPresence();
            JsonNode? receipt;
            try { receipt = await Rpc("submitIdentity", new { request = draft.Str("request"), replace, replacePending }); }
            catch (ProtocolException e) when (!recover && e.Message is "RESERVED_NICKNAME" or "INVALID")
            {
                await ReloadAccess();
                var row = state.Rows("accounts").FirstOrDefault(r => r.Bool("correctable") && r.Str("request") == draft.Str("request") &&
                    r.Str("fingerprint") == draft.Str("fingerprint"));
                if (row == null) throw;
                prepared = false;
                await CheckApplication(row, true);
                return;
            }
            prepared = false;
            if (receipt != null) await ShowReceipt(receipt);
        }
        finally
        {
            password.Password = repeat.Password = "";
            if (secret != null) CryptographicOperations.ZeroMemory(secret);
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
        var path = await Dialogs.Open(Owner, RecoveryExtension);
        RequireSession(owner);
        if (path == null) return null;
        if (!Path.GetExtension(path).Equals(RecoveryExtension, StringComparison.OrdinalIgnoreCase))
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
    private async Task<bool> VerifySavedBackup(int owner, JsonNode draft, byte[] data, byte[] secret)
    {
        var safe = string.Concat(draft.Str("name").EnumerateRunes().Take(44).Select(r =>
            Rune.IsLetterOrDigit(r) || r.Value is '-' or '_' ? r.ToString() : "_"));
        var filename = FormattableString.Invariant($"{safe}_Windows_{DateTime.Today:yyyy-MM-dd}{RecoveryExtension}");
        bool saved = false;
        string issue = "";
        while (true)
        {
            RequireSession(owner);
            var panel = Stack(RegistrationStep(2), Line(Heading(saved ? T("重新选择刚保存的文件", "Choose the saved copy") : T("妥善保管文件与密码", "Keep the file and password safe"), 18), DocumentIcon(true)),
                Text(saved ? T("校验会解密已保存的文件并与当前申请逐项比对。只有相符才能提交。", "Chirp decrypts and checks the saved file against this application. A match is required.") :
                    T("保存到电脑丢失后也能取回的位置。默认文件名含昵称，请留意共享文件夹和云同步。", "Choose a location accessible if you lose this PC. The suggested name includes your nickname. Check sharing and cloud sync.")),
                Secondary(T("此时若放弃，未提交的账号将丢弃。", "Cancelling here discards the unsubmitted account.")));
            if (issue != "") panel.Children.Add(Text(issue, 14, "ChirpDanger"));
            var save = T("导出恢复文件", "Save recovery file");
            var box = Dialogs.Box(XamlRoot, T("注册账号", "Register"), panel, T("取消", "Cancel"),
                saved ? T("选择并校验", "Verify file") : save);
            if (saved) box.SecondaryButtonText = T("另存副本", "Save a copy");
            var choice = await Dialogs.Show(box);
            RequireSession(owner);
            if (choice == ContentDialogResult.None)
            {
                if (await DiscardDraft(saved)) return false;
                continue;
            }
            issue = "";
            try
            {
                if (!saved || choice == ContentDialogResult.Secondary)
                {
                    var path = await Dialogs.Save(Owner, filename, RecoveryExtension);
                    RequireSession(owner);
                    if (path == null) continue;
                    if (!Path.GetExtension(path).Equals(RecoveryExtension, StringComparison.OrdinalIgnoreCase))
                        throw new IOException("FILE_WRITE_FAILED");
                    await SaveNew(path, data);
                    saved = true;
                }
                else
                {
                    var copy = await ReadBackup(owner);
                    if (copy is null) continue;
                    try
                    {
                        if (!CryptographicOperations.FixedTimeEquals(copy, data)) throw new IOException("BACKUP_MISMATCH");
                        await Rpc("readBack", new { request = draft.Str("request"), secret, data = copy });
                        return true;
                    }
                    finally { CryptographicOperations.ZeroMemory(copy); }
                }
            }
            catch (IOException e) when (e is not ProtocolException || e.Message is "RECOVERY_INVALID" or "IDENTITY_CHANGED")
            { issue = Error(e.Message); }
        }
    }
}
