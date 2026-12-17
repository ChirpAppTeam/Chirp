using System.Text.Json.Nodes;
using Microsoft.UI.Xaml.Controls;

namespace Chirp;

public sealed partial class MainPage
{
    private async Task ManageTrust()
    {
        var owner = sessionNumber;
        var usage = await Rpc("trustUsage");
        RequireSession(owner);
        var title = T("管理未核验设备", "Manage unverified devices");
        var used = usage.Num("used");
        var limit = usage.Num("limit");
        var panel = Stack(Heading(T($"已用 {used:N0} 字节", $"{used:N0} bytes used"), 18),
            Secondary(T($"信任库上限为 {limit:N0} 字节。", $"Trust storage limit is {limit:N0} bytes.")));
        var rows = usage.Rows("devices").ToArray();
        if (rows.Length == 0)
        {
            panel.Children.Add(Text(T("没有可以安全遗忘的设备。空间不足时，可缩短私人备注。若仍不足，需要扩容。",
                "No devices can be safely forgotten. If space is low, shorten private labels. If that is insufficient, more capacity is needed.")));
            await Read(title, panel);
            return;
        }
        panel.Children.Add(Text(T("请选择要遗忘的空闲设备。这里只列出仅有首次相遇记录且身份无冲突的设备。",
            "Select idle devices to forget. Only devices with a first-contact record and no identity conflict appear here.")));
        var list = Identify(ListBoxView(title), "ForgetDeviceList");
        list.SelectionMode = ListViewSelectionMode.Multiple;
        list.Height = 224;
        // Let the list virtualize the summaries even when the store is full.
        list.ItemsSource = rows.Select(row => $"{Short(row.Str("device"), 16)} · {MemberName(row)}\n{Short(row.Str("fingerprint"), 26)}").ToArray();
        panel.Children.Add(list);
        var box = Dialogs.Box(XamlRoot, title, panel, T("取消", "Cancel"), T("查看所选设备", "Review selection"), false);
        box.IsPrimaryButtonEnabled = false;
        list.SelectionChanged += (_, _) => box.IsPrimaryButtonEnabled = list.SelectedItems.Count > 0;
        if (await Dialogs.Show(box) != ContentDialogResult.Primary) return;
        RequireSession(owner);
        var selected = list.SelectedRanges.SelectMany(range => Enumerable.Range(range.FirstIndex, (int)range.Length))
            .Select(i => rows[i]).ToArray();
        if (selected.Length == 0) return;
        var devices = selected.Select(row => new { device = row.Str("device"), fingerprint = row.Str("fingerprint") }).ToArray();
        var preview = await Rpc("previewForget", new { devices });
        RequireSession(owner);
        var released = preview.Num("releasedBytes");
        var roots = preview.Rows("forgottenRoots").Select(node => node.ToString()).ToHashSet();
        var confirm = Stack(Heading(T($"预计释放 {released:N0} 字节", $"Estimated space freed · {released:N0} bytes"), 18),
            Text(T("遗忘后，下次遇到这些设备时会像初次见面一样重新信任。", "Next time you meet these devices, they will be trusted as if you were meeting for the first time.")));
        if (roots.Count > 0)
            confirm.Children.Add(Text(T($"其中 {roots.Count} 个账号将失去最后一条记录。其账号根也会被遗忘，以后无法检查账号根是否变化。",
                $"This removes the last record for {roots.Count} accounts. Their root fingerprints will be lost, so future root changes cannot be detected.")));
        foreach (var row in selected)
        {
            confirm.Children.Add(Caption(MemberName(row), roots.Contains(row.Str("account"))
                ? T("同时遗忘账号根", "Also forget account root") : T("保留账号根", "Keep account root")));
            confirm.Children.Add(DeviceFields(row));
        }
        if (!await Ask(T($"遗忘所选的 {devices.Length} 台设备？", $"Forget {devices.Length} selected devices?"),
            confirm, T("确认遗忘", "Forget devices"), danger: true)) return;
        RequireSession(owner);
        await Rpc("forgetSeen", new { token = preview.Str("token"), confirmed = true });
        RequireSession(owner);
        Notice(T("已遗忘所选设备。", "Selected devices forgotten."), InfoBarSeverity.Success);
    }
}
