using System.Text.Json;
using Chirp;
using Concentus;
using Concentus.Enums;

// In-memory synthetic sources and independent receiver decoders for the
// protocol-process tests. No input or output device is opened.
internal static class RoomCodec
{
    // Absolute sample cursor. Neither tone repeats on 20 ms boundaries.
    // Keep the packet membership fixture in Run independent of waveform tests.
    internal static void Signal(Span<short> buffer, long cursor)
    {
        for (int i = 0; i < buffer.Length; ++i)
        {
            var t = 2 * Math.PI * (cursor + i) / 48000;
            buffer[i] = (short)(7800 * Math.Sin(437 * t) + 2700 * Math.Sin(733 * t));
        }
    }

    internal static void Run()
    {
        const int samples = 960;
        var tones = new List<byte[][]>();
        for (int i = 0; i < 10; ++i)
        {
            using var encoder = OpusCodecFactory.CreateEncoder(48000, 1, OpusApplication.OPUS_APPLICATION_VOIP);
            var input = new short[samples];
            for (int j = 0; j < samples; ++j)
                input[j] = (short)(8000 * Math.Sin(2 * Math.PI * (350 + 100 * i) * j / 48000));
            byte[] buffer = new byte[1275];
            var packets = new byte[16][];
            for (int j = 0; j < packets.Length; ++j)
                packets[j] = buffer[..encoder.Encode(input, samples, buffer, buffer.Length)];
            tones.Add(packets);
        }
        Console.WriteLine(JsonSerializer.Serialize(tones));
        while (Console.ReadLine() is { } line)
        {
            var packets = JsonSerializer.Deserialize<byte[][]>(line) ?? throw new InvalidDataException();
            using var decoder = OpusCodecFactory.CreateDecoder(48000, 1);
            int peak = 0;
            foreach (var packet in packets)
            {
                var pcm = AudioService.DecodePacket(decoder, packet);
                if (pcm.Length != samples) throw new InvalidDataException("Expected 20 ms Opus");
                foreach (short value in pcm) peak = Math.Max(peak, Math.Abs((int)value));
            }
            Console.WriteLine(peak);
        }
    }
}
