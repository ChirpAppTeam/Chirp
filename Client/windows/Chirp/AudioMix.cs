using System.Runtime.InteropServices;

namespace Chirp;

// WASAPI pulls the mix. Expired frames are discarded even if the UI or the
// protocol process was suspended while there was queued audio.
internal class AudioMix(Func<long> clock)
{
    private sealed class Block(short[] samples, long until, long revision = 0,
        TaskCompletionSource<string>? start = null, TaskCompletionSource? finished = null, string source = "")
    {
        public readonly short[] Samples = samples;
        public readonly long Revision = revision;
        public readonly string Source = source;
        public readonly TaskCompletionSource<string>? Start = start;
        public long Deadline = until;
        public int Position;
        public void Discard(string reason)
        {
            if (Position == 0) Start?.TrySetResult(reason);
            Finish();
        }
        public void Finish()
        {
            Array.Clear(Samples);
            finished?.TrySetResult();
        }
    }
    private readonly Dictionary<string, Queue<Block>> streams = new();
    private readonly Queue<Block> cues = new();
    private readonly Queue<Block> alerts = new();
    private TaskCompletionSource? alertsDone;
    private readonly Dictionary<string, int> volumes = new();
    private readonly object guard = new();
    private readonly Queue<short> reference = new(5760);
    private bool referenceEnabled;
    internal long Time => clock();
    private string current = "", previous = "";
    private long lease;
    private IReadOnlyDictionary<string, long> grace = new Dictionary<string, long>();
    private long Limit(string peer, string source) => source == current ? lease :
        source == previous ? grace.GetValueOrDefault(peer) : 0;
    private volatile int master = 100;
    private bool systemMuted;
    public int Master
    {
        get => master;
        set
        {
            lock (guard)
            {
                master = Math.Clamp(value, 0, 200);
                if (master == 0) { Discard(cues); ClearAlerts("muted"); }
            }
        }
    }
    internal void SystemMuted(bool muted)
    {
        lock (guard)
        {
            systemMuted = muted;
            if (muted) ClearAlerts("muted");
        }
    }
    private readonly Dictionary<string, int> beforeMute = new();
    private readonly Dictionary<string, (string Source, long Until)> activity = new();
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
                ClearAlerts("muted");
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
        lock (guard) return listening && activity.TryGetValue(peer, out var last) &&
            clock() < Math.Min(last.Until, Limit(peer, last.Source));
    }
    private static void Discard(Queue<Block> queue, string reason = "failed")
    {
        while (queue.TryDequeue(out var block)) block.Discard(reason);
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
    internal void AddCue(short[] samples, long until, TaskCompletionSource? finished = null)
    {
        lock (guard) cues.Enqueue(new Block(samples, until, finished: finished));
    }
    internal void ClearCues() { lock (guard) Discard(cues); }
    internal Task AlertsDone { get { lock (guard) return alertsDone?.Task ?? Task.CompletedTask; } }
    private void ClearAlerts(string reason)
    {
        Discard(alerts, reason);
        alertsDone?.TrySetResult();
        alertsDone = null;
    }
    // The 300 ms send barrier is independent of the local playback deadline.
    // Queue genuine successive warnings in order, with no overlapping speech.
    internal Task<string> AddAlert(short[] samples, long revision, bool warning)
    {
        lock (guard)
        {
            if (!listening || master == 0 || systemMuted || samples.Length == 0)
            {
                Array.Clear(samples);
                return Task.FromResult(samples.Length == 0 ? "failed" : "muted");
            }
            var now = clock();
            // A fresh warning supersedes a spoken recovery. Never mix the two voices.
            if (warning && alerts.TryPeek(out var first) && first.Start == null)
                alerts.Dequeue().Discard("unavailable");
            // Pause a real invitation that was already handed to the mixer.
            // Its UI owner still cancels it if the invitation disappears.
            foreach (var cue in cues)
                if (cue.Deadline > now) cue.Deadline += (samples.Length + 47) / 48;
            long count = samples.Length;
            foreach (var previous in alerts)
                if (previous.Deadline > now) count += previous.Samples.Length - previous.Position;
            var start = warning ? new TaskCompletionSource<string>(TaskCreationOptions.RunContinuationsAsynchronously) : null;
            alertsDone ??= new(TaskCreationOptions.RunContinuationsAsynchronously);
            alerts.Enqueue(new Block(samples, CueDeadline(now, count), revision, start));
            return start?.Task ?? Task.FromResult("");
        }
    }
    internal static long CueDeadline(long now, long samples) => now + (samples + 47) / 48 + 750;
    internal void KeepAlerts(long revision)
    {
        lock (guard)
        {
            // Do not start stale work. A warning already in progress
            // belongs to the call, even when another key or grant arrives.
            for (int i = alerts.Count; i > 0; i--)
            {
                var block = alerts.Dequeue();
                if (revision > 0 && (block.Revision == revision || block.Position > 0 && block.Start != null))
                    alerts.Enqueue(block);
                else block.Discard("unavailable");
            }
            if (alerts.Count == 0) ClearAlerts("unavailable");
        }
    }
    internal void ClearRemote()
    {
        lock (guard)
        {
            foreach (var q in streams.Values) Discard(q);
            streams.Clear();
            activity.Clear();
            reference.Clear();
        }
    }
    internal void Clear(string reason = "unavailable")
    {
        lock (guard)
        {
            ClearRemote();
            Discard(cues);
            ClearAlerts(reason);
        }
    }
    // Change both limits and retire old samples in the same critical section
    // as Read. No subsequent renewal can extend a queued block.
    internal void Install(string group, long until, string prior, IReadOnlyDictionary<string, long> limits,
        HashSet<string> retained)
    {
        lock (guard)
        {
            current = group;
            previous = prior;
            grace = limits;
            lease = until;
            long now = clock();
            foreach (var (peer, q) in streams)
            {
                if (peer == "local-test") continue;
                if (!retained.Contains(peer))
                {
                    Discard(q);
                    activity.Remove(peer);
                    reference.Clear();
                    continue;
                }
                for (int n = q.Count; n > 0; --n)
                {
                    var block = q.Dequeue();
                    block.Deadline = Math.Min(block.Deadline, Limit(peer, block.Source));
                    if (block.Deadline <= now) block.Discard("expired");
                    else q.Enqueue(block);
                }
                if (activity.TryGetValue(peer, out var last))
                {
                    var end = Math.Min(last.Until, Limit(peer, last.Source));
                    if (end <= now) activity.Remove(peer);
                    else activity[peer] = (last.Source, end);
                }
            }
        }
    }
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
    internal void Add(string peer, short[] samples, long until, string source = "")
    {
        lock (guard)
        {
            if (peer != "local-test")
            {
                long now = clock();
                until = Math.Min(until, Limit(peer, source));
                if (!listening || now >= until) { Array.Clear(samples); return; }
                if (Audible(samples)) activity[peer] = (source, Math.Min(now + 750, until));
            }
            if (!streams.TryGetValue(peer, out var q)) streams[peer] = q = new Queue<Block>();
            if (q.Count >= 8) Array.Clear(q.Dequeue().Samples);
            q.Enqueue(new Block(samples, until, source: source));
        }
    }
    private void Mix(Queue<Block> queue, Span<short> samples, long now, double gain, bool audible, string? peer = null)
    {
        int offset = 0;
        while (offset < samples.Length && queue.TryPeek(out var block))
        {
            if (!audible || now >= block.Deadline || peer != null && now >= Limit(peer, block.Source))
            { block.Discard("failed"); queue.Dequeue(); continue; }
            int count = Math.Min(samples.Length - offset, block.Samples.Length - block.Position);
            for (int i = 0; i < count; i++)
                samples[offset + i] = (short)Math.Clamp(samples[offset + i] + block.Samples[block.Position + i] * gain, short.MinValue, short.MaxValue);
            if (block.Position == 0 && count > 0 && gain > 0) block.Start?.TrySetResult("started");
            offset += count;
            block.Position += count;
            if (block.Position == block.Samples.Length) { block.Finish(); queue.Dequeue(); }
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
                bool local = peer == "local-test";
                Mix(q, samples, now, gain, local || Listen, local ? null : peer);
            }
            var cueGain = Math.Min(Master, 100) / 100d;
            if (alerts.Count > 0)
            {
                var enabled = listening && !systemMuted && cueGain > 0;
                Mix(alerts, samples, now, cueGain, enabled);
                if (alerts.Count == 0) ClearAlerts("failed");
            }
            else Mix(cues, samples, now, cueGain, Listen);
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
