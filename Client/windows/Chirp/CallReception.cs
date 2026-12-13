using System.Text.Json.Nodes;

namespace Chirp;

// UI state is read against the host's monotonic clock, even with a dialog
// open. A freshly rendered room does not extend the life of a track sample.
internal static class CallReception
{
    internal static bool Fresh(long at, long now) => at > 0 && at <= now && now - at < 3000;

    internal static JsonNode? Current(JsonNode? call, JsonNode? member, long now, bool listening)
    {
        if (!listening || !call.Bool("ready") || !call.Bool("listening") || call.Bool("interrupted") ||
            call.Num("deadline") <= now || !member.Bool("formal") || !member.Bool("confirmed") || member.Bool("self") ||
            member?["diagnostic"] is not { } sample || sample.Str("group") == "" || sample.Str("group") != call.Str("group") ||
            !Fresh(sample.Num("sampledAt"), now)) return null;
        return sample;
    }

    internal static bool Delayed(JsonNode? sample, double volume) => volume > 0 && sample.Bool("published") &&
        !sample.Bool("muted") && sample.Bool("delayed") && sample.Str("track") != "";

    internal static bool Pending(JsonNode? sample, double volume) => volume > 0 && sample.Bool("published") &&
        !sample.Bool("muted") && (!sample.Bool("subscribed") || sample.Bool("delayed"));
}

internal sealed class AudioReadiness
{
    private long? connecting, recovering;
    internal bool Started { get; private set; }
    internal bool Delayed { get; private set; }
    internal bool Recovering { get; private set; }

    // The first grant can arrive before playback is ready. Once the call
    // starts, a verified key switch may allow intent during its receive grace.
    internal bool CanPrepareMic(JsonNode? call, long now, bool routeSuspended)
    {
        if (!Started || routeSuspended || call.Bool("interrupted") || call.Bool("exhausted") ||
            !call.Bool("canPrepareMic") || call.Str("group") == "") return false;
        if (call.Bool("ready")) return call.Bool("mediaReady") && call.Num("deadline") > now;
        return call.Str("previousGroup") != "" && call.Num("playbackDeadline") > now;
    }

    internal void Observe(long now, bool permitted, bool playable, bool interrupted)
    {
        if (!interrupted && permitted && playable) Started = true;
        if (!interrupted && !Started && permitted) connecting ??= now;
        else connecting = null;
        if (!interrupted && Started && !permitted) recovering ??= now;
        else recovering = null;
        Delayed = connecting is { } start && now - start >= 8000;
        Recovering = recovering is { } pause && now - pause >= 1000;
    }
}

// A switch event may temporarily hide a request. Forget silencing only
// when a complete roster no longer contains that reservation.
internal sealed class VerificationSounds
{
    private readonly HashSet<string> quiet = new(), announced = new();
    private readonly Dictionary<string, (bool Repeat, long Until)> pending = new();
    private long repeatAfter;
    internal bool Silenced(string id) => quiet.Contains(id);
    internal void Silence(string id, bool muted)
    {
        if (muted) quiet.Add(id);
        else quiet.Remove(id);
    }
    internal void Update(IEnumerable<string> reservations)
    {
        var active = reservations.ToHashSet(StringComparer.Ordinal);
        quiet.IntersectWith(active);
        announced.IntersectWith(active);
    }
    internal bool First(string id) => announced.Add(id);

    // A member with no local work hears a request once. Requests needing
    // this device repeat together, five seconds after playback finishes.
    internal void Observe(IEnumerable<JsonNode> requests, long sampledAt, long now, bool audible)
    {
        var keep = new HashSet<string>(StringComparer.Ordinal);
        foreach (var request in requests)
        {
            if (request.Str("status") != "verification" || request.Bool("self")) continue;
            var until = sampledAt + request.Num("remaining");
            if (until <= now) continue;
            var id = request.Str("id");
            var first = First(id);
            if (!audible || Silenced(id)) continue;
            var local = request.Rows("pairs").Any(p => p.Str("memberResult") == "missing" || p.Str("waitingResult") == "missing");
            var previous = pending.TryGetValue(id, out var before);
            if (local && (!previous || !before.Repeat)) repeatAfter = 0;
            if (!local && !first && (!previous || before.Repeat)) continue;
            pending[id] = (local, until);
            keep.Add(id);
        }
        foreach (var id in pending.Keys.Where(id => !keep.Contains(id)).ToArray()) pending.Remove(id);
    }
    internal bool Due(long now) => pending.Values.Any(item => now < item.Until && (!item.Repeat || now >= repeatAfter));
    internal void Finished(long now)
    {
        foreach (var id in pending.Keys.Where(id => !pending[id].Repeat || pending[id].Until <= now).ToArray())
            pending.Remove(id);
        repeatAfter = now + 5000;
    }
    internal void Pause()
    {
        pending.Clear();
        repeatAfter = 0;
    }
}
