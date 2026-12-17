using System.Drawing;
using System.Drawing.Drawing2D;
using System.Drawing.Imaging;
using System.Runtime.InteropServices;

namespace Chirp;

public sealed partial class MainWindow
{
    private const uint WmDwmSendIconicThumbnail = 0x0323, WmDwmSendIconicLivePreviewBitmap = 0x0326;
    private const uint ForceIconicRepresentation = 7, HasIconicBitmap = 10, DisallowPeek = 11;
    [DllImport("dwmapi.dll")] private static extern int DwmSetWindowAttribute(nint hwnd, uint attribute, in int value, int size);
    [DllImport("dwmapi.dll")] private static extern int DwmInvalidateIconicBitmaps(nint hwnd);
    [DllImport("dwmapi.dll")] private static extern int DwmSetIconicThumbnail(nint hwnd, nint bitmap, uint flags);
    [DllImport("dwmapi.dll")] private static extern int DwmSetIconicLivePreviewBitmap(nint hwnd, nint bitmap, nint position, uint flags);
    [DllImport("gdi32.dll")] private static extern bool DeleteObject(nint handle);

    private Bitmap? previewArt;
    private string? previewCaption;

    private void ProtectWindowPreview()
    {
        // Keep the system icon as the fallback, even if the subclass or artwork is unavailable.
        DwmSetWindowAttribute(hwnd, ForceIconicRepresentation, 1, sizeof(int));
        DwmSetWindowAttribute(hwnd, DisallowPeek, 1, sizeof(int));
    }

    internal void SetPreviewCaption(string caption)
    {
        if (!subclassed || caption == previewCaption) return;
        // Only use bundled art and a fixed localized caption. Never sample the window or its title.
        // Decode and draw once per language, outside DWM's time-sensitive request handler.
        try
        {
            using var mark = new Bitmap(Path.Combine(AppContext.BaseDirectory, "Assets", "Mark.png"));
            var art = previewArt ??= new Bitmap(640, 360, PixelFormat.Format32bppArgb);
            using var canvas = Graphics.FromImage(art);
            var bounds = new Rectangle(0, 0, art.Width, art.Height);
            using var background = new LinearGradientBrush(bounds, Color.FromArgb(31, 75, 122), Color.FromArgb(9, 32, 65), 25f);
            canvas.FillRectangle(background, bounds);
            canvas.InterpolationMode = InterpolationMode.HighQualityBicubic;
            canvas.DrawImage(mark, new Rectangle(-24, 90, 270, 270));
            canvas.TextRenderingHint = System.Drawing.Text.TextRenderingHint.AntiAliasGridFit;
            using var title = new Font("Segoe UI", 76, FontStyle.Bold, GraphicsUnit.Pixel);
            using var detail = new Font("Microsoft YaHei UI", 38, GraphicsUnit.Pixel);
            canvas.DrawString("Chirp", title, Brushes.White, 272, 90);
            canvas.DrawString(caption, detail, Brushes.AliceBlue, 278, 202);
            previewCaption = caption;
        }
        catch (Exception e) when (e is ArgumentException or ExternalException or IOException or UnauthorizedAccessException or OutOfMemoryException)
        {
            System.Diagnostics.Debug.WriteLine(e.Message);
            return;
        }
        DwmSetWindowAttribute(hwnd, HasIconicBitmap, 1, sizeof(int));
        DwmInvalidateIconicBitmaps(hwnd);
    }

    private void SendWindowPreview(uint message, nint lParam)
    {
        if (previewArt is not { } art) return;
        var thumbnail = message == WmDwmSendIconicThumbnail;
        // WM_DWMSENDICONICTHUMBNAIL packs maximum width in HIWORD and height in LOWORD.
        var limit = thumbnail ? new Windows.Graphics.SizeInt32((ushort)(lParam >> 16), (ushort)lParam) : AppWindow.ClientSize;
        if (limit.Width == 0 || limit.Height == 0) return;
        var scale = Math.Min(1, Math.Min((double)limit.Width / art.Width, (double)limit.Height / art.Height));
        try
        {
            using var frame = new Bitmap(art, Math.Max(1, (int)(art.Width * scale)), Math.Max(1, (int)(art.Height * scale)));
            var bitmap = frame.GetHbitmap();
            try
            {
                var result = thumbnail ? DwmSetIconicThumbnail(hwnd, bitmap, 0) : DwmSetIconicLivePreviewBitmap(hwnd, bitmap, 0, 0);
                if (result < 0) System.Diagnostics.Debug.WriteLine($"DWM preview failed: {result:X8}");
            }
            finally { DeleteObject(bitmap); }
        }
        catch (Exception e) when (e is ArgumentException or ExternalException or OutOfMemoryException)
        {
            System.Diagnostics.Debug.WriteLine(e.Message);
        }
    }
}
