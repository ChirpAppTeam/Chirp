using System.Runtime.InteropServices;

namespace Chirp;

// WASAPI pulls the mix. Expired frames are discarded even if the UI or the
// protocol process was suspended while there was queued audio.
internal class AudioMix(Func<long> clock)
{
    private sealed record Block(short[] Samples, long Deadline) { public int Position; }
    private readonly Dictionary<string, Queue<Block>> streams = new();
    private readonly Queue<Block> cues = new();
    private readonly Dictionary<string, int> volumes = new();
    private readonly object guard = new();
    private readonly Queue<short> reference = new(5760);
    private bool referenceEnabled;
    private long lease;
    public volatile int Master = 100;
    private readonly Dictionary<string, int> beforeMute = new();
    private readonly Dictionary<string, long> activity = new();
    private volatile bool listening = true;
    internal bool Listen
    {
        get => listening;
        set
        {
            lock (guard)
            {
                listening = value;
                if (value) return;
                foreach (var (peer, queue) in streams)
                    if (peer != "local-test") Discard(queue);
                activity.Clear();
                Discard(cues);
            }
        }
    }
    // Authenticated Opus packets can carry silence. Use the measured RMS
    // level before local volume adjustment to drive the activity indicator.
    private static bool Audible(ReadOnlySpan<short> pcm)
    {
        long energy = 0;
        foreach (short sample in pcm) energy += sample * sample;
        return pcm.Length != 0 && energy >= 165L * 165 * pcm.Length;
    }
    internal bool Speaking(string peer)
    {
        lock (guard) return listening && activity.TryGetValue(peer, out var until) && clock() < Math.Min(until, lease);
    }
    private static void Discard(Queue<Block> queue)
    {
        while (queue.TryDequeue(out var block)) Array.Clear(block.Samples);
    }
    internal void Volume(string peer, int volume)
    {
        lock (guard)
        {
            volume = Math.Clamp(volume, 0, 200);
            volumes[peer] = volume;
            if (volume > 0) beforeMute[peer] = volume;
        }
    }
    internal int RestoreVolume(string peer) { lock (guard) return beforeMute.GetValueOrDefault(peer, 100); }
    internal int GetVolume(string peer) { lock (guard) return volumes.GetValueOrDefault(peer, 100); }
    internal bool HasLocalPlayback { get { lock (guard) return streams.TryGetValue("local-test", out var q) && q.Count > 0 && q.Peek().Deadline > clock(); } }
    internal void ResetVolumes() { lock (guard) { volumes.Clear(); beforeMute.Clear(); } }
    internal void RetainPeers(HashSet<string> peers)
    {
        lock (guard)
        {
            foreach (var peer in volumes.Keys.Where(id => !peers.Contains(id)).ToArray())
            {
                volumes.Remove(peer);
                beforeMute.Remove(peer);
            }
            foreach (var peer in streams.Keys.Where(id => id != "local-test" && !peers.Contains(id)).ToArray())
            {
                Discard(streams[peer]);
                streams.Remove(peer);
                activity.Remove(peer);
            }
        }
    }
    internal void AddCue(short[] samples, long until) { lock (guard) cues.Enqueue(new Block(samples, until)); }
    internal void ClearCues() { lock (guard) Discard(cues); }
    internal void Clear()
    {
        lock (guard)
        {
            foreach (var q in streams.Values) Discard(q);
            streams.Clear();
            Discard(cues);
            activity.Clear();
            reference.Clear();
        }
    }
    internal void SetDeadline(long until) { lock (guard) lease = until; }
    internal void EnableReference(bool enabled)
    {
        lock (guard) { reference.Clear(); referenceEnabled = enabled; }
    }
    internal void TakeReference(short[] samples)
    {
        lock (guard)
            for (int i = 0; i < samples.Length; i++)
                samples[i] = reference.TryDequeue(out var sample) ? sample : (short)0;
    }
    internal void Add(string peer, short[] samples, long until)
    {
        lock (guard)
        {
            if (peer != "local-test")
            {
                long now = clock();
                if (!listening || now >= Math.Min(lease, until)) { Array.Clear(samples); return; }
                if (Audible(samples)) activity[peer] = Math.Min(now + 750, until);
            }
            if (!streams.TryGetValue(peer, out var q)) streams[peer] = q = new Queue<Block>();
            if (q.Count >= 8) Array.Clear(q.Dequeue().Samples);
            q.Enqueue(new Block(samples, until));
        }
    }
    private static void Mix(Queue<Block> queue, Span<short> samples, long now, double gain, bool audible)
    {
        int offset = 0;
        while (offset < samples.Length && queue.TryPeek(out var block))
        {
            if (!audible || now >= block.Deadline) { Array.Clear(block.Samples); queue.Dequeue(); continue; }
            int count = Math.Min(samples.Length - offset, block.Samples.Length - block.Position);
            for (int i = 0; i < count; i++)
                samples[offset + i] = (short)Math.Clamp(samples[offset + i] + block.Samples[block.Position + i] * gain, short.MinValue, short.MaxValue);
            offset += count;
            block.Position += count;
            if (block.Position == block.Samples.Length) { Array.Clear(block.Samples); queue.Dequeue(); }
        }
    }
    public int Read(Span<byte> bytes)
    {
        bytes.Clear(); var samples = MemoryMarshal.Cast<byte, short>(bytes);
        lock (guard)
        {
            var now = clock();
            foreach (var (peer, q) in streams)
            {
                var gain = Master * volumes.GetValueOrDefault(peer, 100) / 10000d;
                Mix(q, samples, now, gain, peer == "local-test" || Listen && now < lease);
            }
            Mix(cues, samples, now, Math.Min(Master, 100) / 100d, Listen);
            if (referenceEnabled)
                foreach (var sample in samples)
                {
                    if (reference.Count == 5760) reference.Dequeue();
                    reference.Enqueue(sample);
                }
        }
        return bytes.Length;
    }
}
