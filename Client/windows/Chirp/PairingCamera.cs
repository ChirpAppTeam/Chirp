using Microsoft.UI.Xaml;
using Microsoft.UI.Xaml.Controls;
using Windows.Graphics.Imaging;
using Windows.Media.Capture;
using Windows.Media.Capture.Frames;
using Windows.Media.Core;
using Windows.Media.MediaProperties;
using Windows.Media.Playback;
using Windows.Storage.Streams;

namespace Chirp;

public sealed partial class MainPage
{
    private async Task<string?> ImageCode()
    {
        var owner = sessionNumber;
        var path = await Dialogs.Open(Owner, ".png", ".jpg", ".jpeg", ".webp", ".bmp", ".heic");
        RequireSession(owner);
        if (path == null) return null;
        var code = await PairingImages.ReadFile(path);
        RequireSession(owner);
        return code;
    }

    private async Task<string?> CameraCode()
    {
        var owner = sessionNumber;
        try
        {
            // Dispose the preview and camera before showing a picker or a permission prompt.
            var result = await ScanWithCamera(owner);
            RequireSession(owner);
            if (!result.Import) return result.Code;
        }
        catch (Exception e) when (e is UnauthorizedAccessException or System.Runtime.InteropServices.COMException
            or IOException { Message: "CAMERA_UNAVAILABLE" })
        {
            RequireSession(owner);
            if (!await OfferCameraImport()) return null;
            RequireSession(owner);
        }
        return await ImageCode();
    }

    private async Task<bool> OfferCameraImport()
    {
        var settings = Identify(new HyperlinkButton
        {
            Content = T("打开摄像头隐私设置", "Open camera privacy settings"),
            NavigateUri = new Uri("ms-settings:privacy-webcam")
        }, "OpenCameraSettings");
        var box = Dialogs.Box(XamlRoot, T("摄像头不可用", "Camera unavailable"),
            Stack(Line(Text(T("请检查摄像头连接和访问权限，也可以从本机导入二维码图片。", "Check the camera connection and permissions, or open a QR image on this PC.")), Tile("\uE722", Tone.Amber)), settings),
            T("取消", "Cancel"), T("从图片导入", "Open image"));
        return await Dialogs.Show(box) == ContentDialogResult.Primary;
    }

    private ContentDialog CameraReader(Microsoft.UI.Xaml.FrameworkElement preview)
    {
        var frame = new Grid { Children = { preview } };
        var guide = new Grid { Width = 190, Height = 190, IsHitTestVisible = false };
        foreach (var (left, top) in new[] { (true, true), (false, true), (true, false), (false, false) })
        {
            var edge = new Border
            {
                Width = 34, Height = 34,
                HorizontalAlignment = left ? HorizontalAlignment.Left : HorizontalAlignment.Right,
                VerticalAlignment = top ? VerticalAlignment.Top : VerticalAlignment.Bottom,
                BorderBrush = new Microsoft.UI.Xaml.Media.SolidColorBrush(Microsoft.UI.Colors.White),
                BorderThickness = new Thickness(left ? 3 : 0, top ? 3 : 0, left ? 0 : 3, top ? 0 : 3),
                CornerRadius = new CornerRadius(left && top ? 9 : 0, !left && top ? 9 : 0,
                    !left && !top ? 9 : 0, left && !top ? 9 : 0)
            };
            guide.Children.Add(edge);
        }
        frame.Children.Add(guide);
        FitToViewport(frame, height =>
        {
            preview.Height = Math.Clamp(Math.Floor(height - 8), 100, 240);
            guide.Width = guide.Height = Math.Min(190, preview.Height - 28);
        });
        var reader = Dialogs.Box(XamlRoot, T("扫描 Chirp 二维码", "Scan a Chirp QR code"),
            Stack(frame, Secondary(T("请将一个二维码放在取景框内。图像只在本机识别。", "Place one code inside the frame. Images are processed locally."))),
            T("取消", "Cancel"), T("手动读取", "Scan now"));
        reader.SecondaryButtonText = T("导入图片", "Open image");
        return reader;
    }

    private async Task<(string? Code, bool Import)> ScanWithCamera(int owner)
    {
        using var capture = new MediaCapture();
        await capture.InitializeAsync(new MediaCaptureInitializationSettings
        {
            StreamingCaptureMode = StreamingCaptureMode.Video,
            MemoryPreference = MediaCaptureMemoryPreference.Cpu
        });
        RequireSession(owner);
        var source = capture.FrameSources.Values.FirstOrDefault(x => x.Info.SourceKind == MediaFrameSourceKind.Color && x.Info.MediaStreamType == MediaStreamType.VideoPreview)
            ?? capture.FrameSources.Values.FirstOrDefault(x => x.Info.SourceKind == MediaFrameSourceKind.Color);
        if (source is null) throw new IOException("CAMERA_UNAVAILABLE");
        using var video = MediaSource.CreateFromMediaFrameSource(source);
        using var player = new MediaPlayer { Source = video, AutoPlay = true };
        var preview = new MediaPlayerElement { AreTransportControlsEnabled = false }; preview.SetMediaPlayer(player);
        var previewFrame = new Microsoft.UI.Xaml.Controls.Border
        {
            CornerRadius = new Microsoft.UI.Xaml.CornerRadius(8),
            BorderThickness = new Microsoft.UI.Xaml.Thickness(1),
            Height = 240, Child = preview
        };
        var reader = CameraReader(previewFrame);
        using var stop = new CancellationTokenSource();
        string? scanned = null;
        reader.Closing += (_, _) => stop.Cancel();
        try
        {
            var showing = Dialogs.Show(reader);
            var scanning = ScanFrames(capture, source, stop.Token, value => { scanned = value; reader.Hide(); });
            ContentDialogResult choice;
            try { choice = await showing; }
            finally { stop.Cancel(); await scanning; }
            RequireSession(owner);
            if (choice == ContentDialogResult.Secondary) return (null, true);
            if (scanned is not null) return (scanned, false);
            if (choice != ContentDialogResult.Primary) return (null, false);
            using var stream = new InMemoryRandomAccessStream();
            await capture.CapturePhotoToStreamAsync(ImageEncodingProperties.CreateJpeg(), stream);
            var code = await PairingImages.Read(stream, false);
            RequireSession(owner);
            return (code, false);
        }
        finally { preview.SetMediaPlayer(null); }
    }

    private static async Task ScanFrames(MediaCapture capture, MediaFrameSource source, CancellationToken stop, Action<string> found)
    {
        try
        {
            var format = source.CurrentFormat.VideoFormat;
            if (format is null || format.Width == 0 || format.Height == 0) return;
            var scale = Math.Min(1, 1600d / Math.Max(format.Width, format.Height));
            var size = new BitmapSize { Width = (uint)Math.Max(1, format.Width * scale), Height = (uint)Math.Max(1, format.Height * scale) };
            using var frames = await capture.CreateFrameReaderAsync(source, MediaEncodingSubtypes.Argb32, size);
            if (stop.IsCancellationRequested || await frames.StartAsync() != MediaFrameReaderStartStatus.Success) return;
            try
            {
                while (!stop.IsCancellationRequested)
                {
                    await Task.Delay(250, stop);
                    using var frame = frames.TryAcquireLatestFrame();
                    using var bitmap = frame?.VideoMediaFrame?.SoftwareBitmap;
                    if (bitmap is null) continue;
                    var code = await Task.Run(() => PairingImages.ReadFrame(bitmap), stop);
                    if (code is null || stop.IsCancellationRequested) continue;
                    found(code);
                    return;
                }
            }
            finally { await frames.StopAsync(); }
        }
        catch (OperationCanceledException) when (stop.IsCancellationRequested) { }
        // Drivers without a compatible preview frame reader can still capture a photo.
        catch (Exception ex) when (ex is System.Runtime.InteropServices.COMException or InvalidOperationException or ArgumentException or UnauthorizedAccessException) { }
    }
}
