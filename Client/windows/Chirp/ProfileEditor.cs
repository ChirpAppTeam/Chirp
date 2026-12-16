using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Media;

namespace Chirp;

public sealed partial class MainPage
{
    private async Task EditProfile()
    {
        var owner = sessionNumber;
        if (lobby?["profile"] is not { } saved || !Online) return;
        var draft = new ProfileDraft(saved.Str("name"));
        var name = Identify(new TextBox { Header = T("昵称", "Display name"), Text = draft.Name, MaxLength = 160 }, "ProfileName");
        var summary = Heading(draft.Name, 21);
        var picture = Portrait(saved, 76);
        var staged = new PersonPicture { Width = 76, Height = 76, Style = picture.Style };
        var host = new Grid();
        host.Children.Add(picture);
        host.Children.Add(staged);
        var hint = Secondary("");
        var invalid = Text(T("请输入 1 至 80 个字符的单行昵称。", "Use 1–80 characters on a single line."), 13, "ChirpDanger");
        bool busy = false, allowClose = false;
        Action update = static () => { };
        var choose = Identify(ActionButton(T("选择图片", "Choose image"), Choose, glyph: "\uEB9F"), "ChooseProfilePhoto");
        var remove = Identify(DestructiveButton(T("移除头像", "Remove photo"), () => Stage(null, null)), "RemoveProfilePhoto");
        var undo = Identify(ActionButton(T("撤销", "Undo"), () => Stage(null, null, false), glyph: "\uE7A7"), "UndoProfilePhoto");
        var progress = new ProgressBar { IsIndeterminate = true };
        var discard = new InfoBar
        {
            Severity = InfoBarSeverity.Warning, Title = T("放弃未保存的更改？", "Discard unsaved changes?"),
            Message = T("已经保存的更改会保留。关闭此提示可继续编辑。", "Saved changes will remain. Close this notice to keep editing.")
        };
        var preview = Stack(ProfileCover(host, summary, hint, false, true), Row(choose, remove, undo));
        AutomationProperties.SetLiveSetting(hint, AutomationLiveSetting.Polite);
        var content = Stack(preview,
            Secondary(T("请选择小于 5 MB 的 JPEG、PNG 或 HEIC 图片。上传的是居中裁剪的方图，包含圆形预览外的四角。",
                "Choose a JPEG, PNG or HEIC under 5 MB. The uploaded square includes the corners outside the circular preview.")),
            name, invalid, Secondary(T("这台服务器上的成员可以看到你的头像和昵称。", "Everyone on this server can see your picture and name.")), progress, discard);
        var box = Dialogs.Box(XamlRoot, T("编辑个人资料", "Edit profile"), content, T("取消", "Cancel"), T("保存", "Save"));
        discard.ActionButton = DestructiveButton(T("放弃更改", "Discard changes"), () =>
        {
            if (!busy) { allowClose = true; box.Hide(); }
            return Task.CompletedTask;
        });
        update = () =>
        {
            var display = draft.Valid ? draft.Name.Trim() : draft.Saved;
            summary.Text = display;
            SetPortraitName(picture, display);
            SetPortraitName(staged, display);
            picture.Visibility = Visible(!draft.ChangedPicture);
            staged.Visibility = Visible(draft.ChangedPicture);
            remove.Visibility = Visible(saved.Str("avatar") != "" && (!draft.ChangedPicture || draft.Picture != null));
            undo.Visibility = Visible(draft.ChangedPicture);
            hint.Text = !draft.ChangedPicture ? T("房间名片预览", "Room preview") : draft.Picture == null
                ? T("保存后将使用昵称首字", "Initials will replace the photo") : T("已选择新头像", "New photo selected");
            invalid.Visibility = Visible(!draft.Valid);
            progress.Visibility = Visible(busy);
            box.IsPrimaryButtonEnabled = !busy && draft.Changed && draft.Valid;
            name.IsEnabled = choose.IsEnabled = remove.IsEnabled = undo.IsEnabled = !busy;
            discard.IsOpen = false;
        };
        Task Stage(byte[]? bytes, ImageSource? image, bool changed = true)
        {
            draft.Stage(bytes, changed);
            staged.ProfilePicture = image;
            update();
            return Task.CompletedTask;
        }
        async Task Choose()
        {
            busy = true;
            update();
            try
            {
                var path = await Dialogs.Open(Owner, ".png", ".jpg", ".jpeg", ".heif", ".heic");
                RequireSession(owner);
                if (path == null) return;
                var data = await AvatarImage.Prepare(path);
                RequireSession(owner);
                var image = await Dialogs.Bitmap(data);
                RequireSession(owner);
                await Stage(data, image);
            }
            catch (Exception e) when (e is not (IOException or OperationCanceledException)) { throw new IOException("AVATAR_INVALID", e); }
            finally { busy = false; update(); }
        }
        async Task<string> Rename(string requested)
        {
            ApplyProfile(await Rpc("profile", new { action = "name", name = requested }));
            return (lobby?["profile"]).Str("name");
        }
        async Task ChangePhoto(byte[]? data)
        {
            RequireSession(owner);
            ApplyProfile(data == null ? await Rpc("profile", new { action = "avatar/delete" })
                : await Rpc("profile", new { action = "avatar/set", data }));
        }
        name.TextChanged += (_, _) => { draft.Name = name.Text; update(); };
        box.PrimaryButtonClick += async (_, args) =>
        {
            var deferral = args.GetDeferral();
            args.Cancel = true;
            busy = true;
            update();
            try
            {
                RequireSession(owner);
                draft.Synchronize((lobby?["profile"]).Str("name"));
                await draft.Save(Rename, ChangePhoto, () => RequireSession(owner));
                allowClose = true;
                args.Cancel = false;
            }
            catch (OperationCanceledException) { }
            catch (Exception e)
            {
                if (owner == sessionNumber && Online)
                {
                    var partial = draft.NameCommitted ? T("昵称已保存，头像更改仍待保存。", "Name saved. The picture change is still pending. ") : "";
                    Notice(partial + Error(e.Message), InfoBarSeverity.Error);
                }
            }
            finally
            {
                name.Text = draft.Name;
                busy = false;
                update();
                deferral.Complete();
            }
        };
        box.Closing += (_, args) =>
        {
            if (allowClose || owner != sessionNumber || !CanShowDialog || Dialogs.NoticeFor(XamlRoot) == null) return;
            args.Cancel = busy || draft.Changed;
            if (draft.Changed && !busy)
            {
                discard.IsOpen = true;
                discard.StartBringIntoView();
            }
        };
        update();
        if (await Dialogs.Show(box) == ContentDialogResult.Primary)
            Notice(T($"已保存个人资料 · {draft.Saved}", $"Profile saved · {draft.Saved}"), InfoBarSeverity.Success);
    }
}
