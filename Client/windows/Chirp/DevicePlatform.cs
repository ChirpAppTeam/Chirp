using System.Text.Json.Nodes;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;

namespace Chirp;

public sealed partial class MainPage
{
    // Keep the corner of a seat clear of the avatar even at its minimum width.
    // Full labels and compact marks have the same accessible name and tooltip.
    private Border PlatformBadge(JsonNode? person, bool compact = false)
    {
        var (name, path) = person.Str("platform") switch
        {
            "windows" => ("Windows", "M0 0H7V7H0Z M9 0H16V7H9Z M0 9H7V16H0Z M9 9H16V16H9Z"),
            "ios" => ("iOS", "M3 0H9Q12 0 12 3V17Q12 20 9 20H3Q0 20 0 17V3Q0 0 3 0Z " +
                "M3 2Q2 2 2 3V17Q2 18 3 18H9Q10 18 10 17V3Q10 2 9 2Z M4 3H8V4.5H4Z M4 15.5H8V17H4Z"),
            "macos" => ("Mac", "M2 0H18Q20 0 20 2V13Q20 15 18 15H2Q0 15 0 13V2Q0 0 2 0Z " +
                "M2 2V11H18V2Z M8 15H12L13 18H15V19H5V18H7Z"),
            "android" => ("Android", "M0 14Q0.5 8 4.5 5.8L2 1.5L3.4 0.7L6 5Q10 3.4 14 5L16.6 0.7L18 1.5L15.5 5.8Q19.5 8 20 14Z " +
                "M5 10A1 1 0 1 0 7 10A1 1 0 1 0 5 10Z M13 10A1 1 0 1 0 15 10A1 1 0 1 0 13 10Z"),
            _ => (T("未知平台", "Unknown platform"), "")
        };
        var content = new StackPanel { Orientation = Orientation.Horizontal, Spacing = 6 };
        if (path != "")
        {
            var size = compact ? 15 : 14 * systemUI.TextScaleFactor;
            content.Children.Add(new Microsoft.UI.Xaml.Shapes.Path
            {
                Style = Design("ChirpPlatformMark"), Width = size, Height = size,
                Data = (Geometry)XamlBindingHelper.ConvertValue(typeof(Geometry), path)
            });
        }
        if (!compact || path == "") content.Children.Add(Text(compact ? "?" : name, 12, "ChirpAccent"));
        var badge = new Border
        {
            Style = Design("ChirpPill"), Child = content,
            Padding = compact ? new Thickness(6) : new Thickness(9, 5, 9, 5)
        };
        Label(badge, T($"设备自报平台 · {name}", $"Reported platform · {name}"));
        return badge;
    }
}
