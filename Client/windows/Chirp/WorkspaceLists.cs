using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Input;
using Microsoft.UI.Xaml.Media;

namespace Chirp;

public sealed partial class MainPage
{
    // Keep the actual item and ListViewItem alive as long as its identity
    // remains in the result set. Its visual content changes independently.
    private sealed class ListRow(string key)
    {
        internal string Stamp = "";
        internal readonly ContentControl Host = new()
        {
            Tag = key, IsTabStop = false, HorizontalContentAlignment = HorizontalAlignment.Stretch,
            VerticalContentAlignment = VerticalAlignment.Center
        };
    }
    private sealed class WorkspaceList
    {
        private readonly Dictionary<string, ListRow> visible = new();
        internal void Reset() => visible.Clear();
        internal void Apply<T>(ListView list, T[] rows, Func<T, string> keyFor, Action<T, ListRow> update)
        {
            var keep = rows.Select(keyFor).ToHashSet(StringComparer.Ordinal);
            for (int i = list.Items.Count - 1; i >= 0; i--)
            {
                if (list.Items[i] is FrameworkElement { Tag: string key })
                {
                    if (keep.Contains(key)) continue;
                    visible.Remove(key);
                }
                list.Items.RemoveAt(i);
            }
            for (int i = 0; i < rows.Length; i++)
            {
                var key = keyFor(rows[i]);
                bool added = !visible.TryGetValue(key, out var item);
                if (item is null) visible[key] = item = new ListRow(key);
                update(rows[i], item);
                if (i < list.Items.Count && ReferenceEquals(list.Items[i], item.Host)) continue;
                if (!added) list.Items.Remove(item.Host);
                list.Items.Insert(i, item.Host);
            }
        }
        internal ContentControl? Get(string id) => visible.GetValueOrDefault(id)?.Host;
    }

    private static string FocusedItem(FrameworkElement owner)
    {
        if (!owner.IsLoaded || owner.XamlRoot == null ||
            FocusManager.GetFocusedElement(owner.XamlRoot) is not DependencyObject target) return "";
        string id = AutomationProperties.GetAutomationId(target);
        for (DependencyObject? parent = target; parent != null; parent = VisualTreeHelper.GetParent(parent))
            if (parent == owner) return id;
        return "";
    }

    private static void RestoreItem(FrameworkElement owner, string id)
    {
        if (!owner.IsLoaded || id.Length == 0) return;
        static UIElement? Find(DependencyObject root, string id)
        {
            if (root is UIElement item && AutomationProperties.GetAutomationId(item) == id) return item;
            for (int i = 0; i < VisualTreeHelper.GetChildrenCount(root); i++)
                if (Find(VisualTreeHelper.GetChild(root, i), id) is { } child) return child;
            return null;
        }
        Find(owner, id)?.Focus(FocusState.Keyboard);
    }
}
