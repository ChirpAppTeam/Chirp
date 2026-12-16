using System.Numerics;
using System.Xml.Linq;
using Microsoft.UI.Composition;
using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Automation;
using Microsoft.UI.Xaml.Automation.Peers;
using Microsoft.UI.Xaml.Controls;
using Microsoft.UI.Xaml.Markup;
using Microsoft.UI.Xaml.Media;
using Microsoft.UI.Xaml.Media.Imaging;
using Windows.Foundation;

namespace Chirp;

public sealed partial class MainPage
{
    // Share the decoded atlases across the whole window, including virtualized rows.
    private static readonly Lazy<BitmapImage> coast = new(() => new BitmapImage(new Uri("ms-appx:///Assets/Art/Coast.jpg")));
    private static readonly Lazy<BitmapImage> gulls = new(() => new BitmapImage(new Uri("ms-appx:///Assets/Art/Gulls.png")));
    private static readonly Lazy<BitmapImage> settingsGulls = new(() => new BitmapImage(new Uri("ms-appx:///Assets/Art/SettingsGulls.png")));
    // Share the SVG path data, but give each visual its own WinUI geometry.
    private static readonly Lazy<string> gitHubOutline = new(() =>
    {
        using var stream = typeof(App).Assembly.GetManifestResourceStream("Chirp.GitHubMark.svg")!;
        var svg = XElement.Load(stream);
        return svg.Descendants(svg.Name.Namespace + "path").Single().Attribute("d")!.Value;
    });

    private static Microsoft.UI.Xaml.Shapes.Path GitHubMark()
    {
        var size = 20 * systemUI.TextScaleFactor;
        return new Microsoft.UI.Xaml.Shapes.Path
        {
            Style = Design("ChirpGitHubMark"), Width = size, Height = size,
            Data = (Geometry)XamlBindingHelper.ConvertValue(typeof(Geometry), gitHubOutline.Value)
        };
    }

    private enum Gull { Search, Mail, Friends, Music }
    private enum SettingsGull { Microphone, Key, Folder, Journal }
    private enum Coast { Beacon, Sail, Moon, Tide }

    private static Coast SceneFor(string room)
    {
        // The same room keeps its cover when renamed, filtered or reordered.
        uint seed = 0;
        foreach (var digit in room) seed = unchecked(seed * 31 + digit);
        return (Coast)((seed + 3) % 4);
    }

    private static Canvas Illustration(Gull pose, double size = 100) => GullFrame(gulls.Value, (int)pose, size);

    private static Canvas Illustration(SettingsGull pose, double size) => GullFrame(settingsGulls.Value, (int)pose, size);

    private static Canvas GullFrame(BitmapImage sheet, int index, double size)
    {
        var image = new Image { Source = sheet, Width = size * 2, Height = size * 2, Stretch = Stretch.Fill };
        Canvas.SetLeft(image, -(index % 2) * size);
        Canvas.SetTop(image, -(index / 2) * size);
        var frame = Artwork(image);
        frame.Width = frame.Height = size;
        frame.VerticalAlignment = VerticalAlignment.Center;
        frame.HorizontalAlignment = HorizontalAlignment.Center;
        frame.Clip = new RectangleGeometry { Rect = new Rect(0, 0, size, size) };
        return frame;
    }

    private static Canvas Artwork(Image image)
    {
        var frame = new Canvas { IsHitTestVisible = false, Children = { image } };
        AutomationProperties.SetAccessibilityView(frame, AccessibilityView.Raw);
        AutomationProperties.SetAccessibilityView(image, AccessibilityView.Raw);
        return frame;
    }

    private static Canvas Panorama(Coast scene, bool thumbnail = false)
    {
        var image = new Image { Stretch = Stretch.Fill };
        if (scene == Coast.Tide) image.Style = Design("ChirpPanorama");
        else image.Source = coast.Value;
        var frame = Artwork(image);
        frame.SizeChanged += (_, args) =>
        {
            var size = args.NewSize;
            if (size.Width <= 0 || size.Height <= 0) return;
            // Leave a gutter between painted strips when interpolating at fractional DPI.
            var w = Math.Max(size.Width, size.Height * 3.06);
            var h = scene == Coast.Tide ? w / 3 : w;
            var x = scene switch { Coast.Tide => .68, Coast.Moon => .84, _ => .79 };
            // Keep the top of the lighthouse and the moon in short banners.
            var y = scene switch { Coast.Beacon => .35, Coast.Sail => .5, Coast.Moon => .35, _ => .47 };
            var band = scene == Coast.Tide ? 0 : (int)scene;
            var bandHeight = w / 3;
            var top = Math.Clamp(bandHeight * y - size.Height / 2, bandHeight * .008, bandHeight * .992 - size.Height);
            image.Width = w;
            image.Height = h;
            Canvas.SetLeft(image, Math.Clamp(size.Width * (thumbnail ? .5 : .77) - w * x, size.Width - w, 0));
            Canvas.SetTop(image, -bandHeight * band - top);
            frame.Clip = new RectangleGeometry { Rect = new Rect(0, 0, size.Width, size.Height) };
        };
        return frame;
    }

    private static Border Thumbnail(Coast scene, double size = 48) => new()
    {
        Width = size, Height = size, CornerRadius = new CornerRadius(size * .28),
        Child = Panorama(scene, true), VerticalAlignment = VerticalAlignment.Center
    };

    private static Grid RoomPanorama(Coast scene)
    {
        // Let the sky extend behind the title instead of zooming in on a thin
        // slice of the painting when the banner spans a desktop window.
        var art = new Grid
        {
            HorizontalAlignment = HorizontalAlignment.Right,
            Children = { Panorama(scene), new Grid { Style = Design("ChirpCoastFade") } }
        };
        var backdrop = new Grid { Style = Design("ChirpCoastBackdrop"), Children = { art } };
        backdrop.SizeChanged += (_, args) => art.Width = Math.Min(args.NewSize.Width, args.NewSize.Height * 4.5);
        return backdrop;
    }

    private static Border Cover(Coast scene, FrameworkElement content, double height = 166, bool profile = false, bool room = false)
    {
        var shade = new Grid { Style = Design("ChirpCover"), Children = { content }, Padding = new Thickness(24, 20, 24, 20) };
        if (profile) shade.SizeChanged += (_, args) => shade.Style = Design(args.NewSize.Width < 480 ? "ChirpNarrowCover" : "ChirpCover");
        return new Border
        {
            CornerRadius = new CornerRadius(16), MinHeight = height,
            Child = new Grid { Children = { room ? RoomPanorama(scene) : Panorama(scene), shade } }
        };
    }

    // A short, single settling motion on the welcome art. Only the clipped
    // image moves. The heading, form and hit targets stay at their final size.
    private static void SettleArtwork(UIElement target, double width, double height)
    {
        if (!systemUI.AnimationsEnabled) return;
        target.CenterPoint = new Vector3((float)width / 2, (float)height / 2, 0);
        var compositor = CompositionTarget.GetCompositorForCurrentThread();
        var zoom = compositor.CreateVector3KeyFrameAnimation();
        zoom.Target = nameof(UIElement.Scale);
        zoom.Duration = TimeSpan.FromMilliseconds(690);
        zoom.InsertKeyFrame(0, new Vector3(1.035f, 1.035f, 1));
        zoom.InsertKeyFrame(1, Vector3.One,
            compositor.CreateCubicBezierEasingFunction(new Vector2(.18f, .6f), new Vector2(.24f, 1)));
        target.StartAnimation(zoom);
    }

    // No layout animation, timers or replay on ordinary data refreshes.
    private static void Reveal(UIElement target, float distance = 8, int duration = 220)
    {
        if (!systemUI.AnimationsEnabled) return;
        var compositor = CompositionTarget.GetCompositorForCurrentThread();
        var ease = compositor.CreateCubicBezierEasingFunction(new Vector2(.16f, .78f), new Vector2(.22f, 1));
        var fade = compositor.CreateScalarKeyFrameAnimation();
        fade.Target = nameof(UIElement.Opacity);
        fade.Duration = TimeSpan.FromMilliseconds(duration * .85);
        fade.InsertKeyFrame(0, .15f);
        fade.InsertKeyFrame(1, 1, ease);
        target.StartAnimation(fade);
        var slide = compositor.CreateVector3KeyFrameAnimation();
        slide.Target = nameof(UIElement.Translation);
        slide.Duration = TimeSpan.FromMilliseconds(duration);
        slide.InsertKeyFrame(0, new Vector3(0, distance, 0));
        slide.InsertKeyFrame(1, Vector3.Zero, ease);
        target.StartAnimation(slide);
    }
}
