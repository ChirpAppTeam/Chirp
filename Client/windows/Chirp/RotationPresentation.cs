using System.Text.Json.Nodes;

namespace Chirp;

// A display-only projection. Sending, recording and playout each have
// independent expiration checks in the host and the protocol process.
internal readonly record struct RotationPresentation(
    JsonNode Sample, bool Previous, bool Reports, bool ConfirmedCounts, long RemainingMilliseconds)
{
    // Both rings use the same unrounded estimate. Only the label rounds up.
    internal long Seconds => (RemainingMilliseconds + 999) / 1000;
    internal double? CountdownFraction => RemainingMilliseconds > 0
        ? Math.Min(1, (double)RemainingMilliseconds / Sample.Num("Interval")) : null;

    internal static bool Switching(JsonNode? call, long now) =>
        call.Bool("switchingKeys") && call.Bool("rotationPrevious") && !call.Bool("ready") &&
        !call.Bool("interrupted") && call.Num("rotationUntil") > now;

    internal static RotationPresentation? Read(JsonNode? call, long now, bool audioInterrupted)
    {
        if (call?["rotation"] is not { } sample || call.Num("rotationUntil") <= now || call.Num("sampledAt") > now ||
            sample.Num("Number") < 1 || sample.Num("Interval") <= 0) return null;
        var previous = call.Bool("rotationPrevious");
        var updating = call.Bool("rotationUpdating");
        if (previous ? (audioInterrupted || !Switching(call, now)) :
            (!call.Bool("ready") || call.Num("deadline") <= now || updating && audioInterrupted)) return null;
        long left = previous ? 0 : Math.Max(0, call.Num("rotationTarget") - now);
        bool confirmed = !previous && !updating && sample.Num("TargetCount") > 0;
        return new(sample, previous, confirmed || call.Bool("rotationReports"), confirmed, left);
    }
}
