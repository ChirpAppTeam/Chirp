using System.Runtime.InteropServices;
using NAudio.Wave;

namespace Chirp;

// Decode before joining so a warning never waits for disk or the MP3 decoder.
// The mixer wipes finished blocks, so only hand it copies of the recordings.
internal sealed class RoomSounds
{
    internal static readonly WaveFormat Format = new(48000, 16, 1);

    private sealed class Voice(string language)
    {
        internal readonly short[] Join = ReadVoice(language, "Join");
        internal readonly short[] Left = ReadVoice(language, "Left");
        internal readonly short[] Warning = ReadVoice(language, "Warning");
        internal readonly short[] Restored = ReadVoice(language, "SecurityRestored");

        private static short[] ReadVoice(string language, string name) =>
            Read(Path.Combine("Assets", "Sounds", language, $"{name}{language}.mp3"));
    }

    private readonly Voice cn = new("CN"), en = new("EN");
    private readonly short[] invitation = Read(Path.Combine("Sounds", "VerificationNeeded.m4a"));

    internal short[] CopyCue(bool? joined, bool english)
    {
        var voice = english ? en : cn;
        return joined switch { true => [.. voice.Join], false => [.. voice.Left], null => [.. invitation] };
    }

    internal short[] CopySecurity(bool warning, bool english)
    {
        var voice = english ? en : cn;
        return warning ? [.. voice.Warning] : [.. voice.Restored];
    }

    private static short[] Read(string path)
    {
        if (!OperatingSystem.IsWindows()) return [];
        try
        {
            using var source = new MediaFoundationReader(Path.Combine(AppContext.BaseDirectory, path));
            using var converter = new MediaFoundationResampler(source, Format);
            using var pcm = new MemoryStream();
            var buffer = new byte[8192];
            int count;
            while ((count = converter.Read(buffer)) > 0)
            {
                if (pcm.Length + count > 10 * Format.AverageBytesPerSecond) return [];
                pcm.Write(buffer, 0, count);
            }
            var samples = MemoryMarshal.Cast<byte, short>(pcm.GetBuffer().AsSpan(0, (int)pcm.Length));
            if (!samples.ContainsAnyExceptInRange((short)-1000, (short)1000)) return [];
            // Skip silent decoder padding before the mixer's first-sample acknowledgement.
            int start = samples.IndexOfAnyExcept((short)0);
            return samples[start..].ToArray();
        }
        // A missing recording or unavailable codec must not disable other prompts or calls.
        catch (Exception e) when (e is IOException or InvalidDataException or UnauthorizedAccessException or COMException or
            NotSupportedException or InvalidOperationException or DllNotFoundException or TypeInitializationException)
        {
            return [];
        }
    }
}
