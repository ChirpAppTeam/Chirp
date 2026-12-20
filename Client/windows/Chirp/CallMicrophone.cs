using System.Text.Json.Nodes;

namespace Chirp;

// Owned by the UI dispatcher. Only a matched enter receipt constructs one.
// A successful command and an unmuted snapshot can arrive in either order.
internal sealed class CallMicrophone(int login, string room, string entry, bool open)
{
    private enum Phase { Muted, Waiting, Requesting, Acknowledged, On }
    private Phase phase = open ? Phase.Waiting : Phase.Muted;
    private string session = "", requestedGroup = "";
    private bool unmuted;

    internal string Entry => entry;
    internal bool Wanted => phase != Phase.Muted;
    internal bool Waiting => phase == Phase.Waiting;
    internal bool Opening => phase is Phase.Requesting or Phase.Acknowledged;
    internal bool On => phase == Phase.On;
    internal long Epoch { get; private set; }
    internal bool Started { get; set; }
    internal bool Matches(int owner, JsonNode? call) =>
        login == owner && call.Str("room") == room && call.Str("entry") == entry;
    internal bool Bound(int owner, JsonNode? call) => Matches(owner, call) && session != "" &&
        call?["security"].Str("session") == session && call["security"].Str("entry") == entry;

    internal bool Observe(int owner, JsonNode? call)
    {
        if (!Matches(owner, call) || call.Bool("interrupted")) return false;
        if (!call.Bool("formal")) return session == "";
        var security = call?["security"];
        var current = security.Str("session");
        if (current == "" || security.Str("entry") != entry || session != "" && session != current) return false;
        session = current;
        if (!Opening && !On) return true;
        if (Opening && requestedGroup != call.Str("group")) return false;
        if (call.Bool("muted") || call?["muted"] == null) return !unmuted;
        unmuted = true;
        if (phase == Phase.Acknowledged) phase = Phase.On;
        return true;
    }

    internal void Request(string group, long epoch)
    {
        Epoch = epoch;
        Started = false;
        requestedGroup = group;
        unmuted = false;
        phase = Phase.Requesting;
    }

    internal void Acknowledge()
    {
        if (phase == Phase.Requesting) phase = unmuted ? Phase.On : Phase.Acknowledged;
    }

    internal void Mute()
    {
        Epoch = -1;
        phase = Phase.Muted;
        unmuted = false;
    }
}
