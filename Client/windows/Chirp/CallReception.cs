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
        return call.Str("previousGroup") != "" && call.Num("previousPlaybackDeadline") > now;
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
