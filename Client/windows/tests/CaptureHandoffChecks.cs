using System.Diagnostics;
using System.Threading.Channels;
using Chirp;

internal static class CaptureHandoffChecks
{
    // Opt-in hardware check. Only group labels and timestamps enter the queue.
    internal static async Task Run()
    {
        using var audio = new AudioService();
        using var timeout = new CancellationTokenSource(TimeSpan.FromSeconds(12));
        var frames = Channel.CreateUnbounded<(string Group, long At)>();
        var starts = 0;
        audio.CaptureInitialized += _ => Interlocked.Increment(ref starts);
        audio.Encoded += (group, _, _) => frames.Writer.TryWrite((group, Stopwatch.GetTimestamp()));
        audio.Failed += (_, error) => frames.Writer.TryComplete(new IOException(error));
        const string entry = "capture-test";
        string group = "two";
        audio.BeginEntry(entry);
        audio.Renew(entry, group, AudioService.Now + 3000, 1);
        audio.StartCapture(group);

        for (var revision = 2; revision <= 6; revision++)
        {
            long lastOld = 0;
            for (var i = 0; i < 12; i++)
            {
                var frame = await frames.Reader.ReadAsync(timeout.Token);
                if (frame.Group != group) throw new InvalidOperationException("Unexpected capture generation");
                lastOld = frame.At;
            }
            var next = $"group-{revision}";
            if (revision == 4)
            {
                // A valid switch can arrive before the new send grant.
                if (!audio.Renew(entry, next, 0, revision, group, AudioService.Now + 1000) ||
                    !audio.Capturing(next) || audio.Permitted(entry, next))
                    throw new InvalidOperationException("Receive-only handoff opened the sender or lost the recorder");
                await Task.Delay(120, timeout.Token);
                while (frames.Reader.TryRead(out var held))
                {
                    if (held.Group != group) throw new InvalidOperationException("Recorded in the permit gap");
                    lastOld = held.At;
                }
            }
            if (!audio.Renew(entry, next, AudioService.Now + 3000, revision, group) || !audio.Capturing(next))
                throw new InvalidOperationException("Recorder did not rebind to the prepared group");
            while (true)
            {
                var frame = await frames.Reader.ReadAsync(timeout.Token);
                if (frame.Group == group) { lastOld = frame.At; continue; }
                if (frame.Group != next) throw new InvalidOperationException("Unexpected capture generation");
                Console.WriteLine($"WASAPI old_to_new_ms={Stopwatch.GetElapsedTime(lastOld, frame.At).TotalMilliseconds:F1}");
                break;
            }
            group = next;
        }
        if (starts != 1) throw new InvalidOperationException($"Recorder initialized {starts} times");
        Console.WriteLine("PASS five hardware capture handoffs with one recorder initialization");
    }
}
