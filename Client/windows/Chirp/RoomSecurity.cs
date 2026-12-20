using System.Text.Json.Nodes;

namespace Chirp;

// These are display states. The protocol process alone checks evidence and
// permits. Never carry a pair, pending bit or device across room snapshots.
internal enum PairStatus { Complete, CheckDevice, WaitingForPeer, Pending, Incomplete }
internal sealed record RoomPair(JsonNode First, JsonNode Second, PairStatus Status);
internal sealed record RoomSecurity(string Level, RoomPair[] Mine, RoomPair[] Others)
{
    internal static readonly RoomSecurity Pending = new("pending", [], []);
    internal int Total => Mine.Length + Others.Length;
    internal int Done => Mine.Count(p => p.Status == PairStatus.Complete) + Others.Count(p => p.Status == PairStatus.Complete);
    internal bool AllMine => Mine.Length > 0 && Mine.All(p => p.Status == PairStatus.Complete);
    internal RoomPair? With(string entry) => Mine.FirstOrDefault(p => p.Second.Str("id") == entry);
    internal static bool Permitted(JsonNode? call, long now) => call.Bool("ready") && call.Str("group") != "" &&
        call.Num("deadline") > now && call.Num("roundDeadline") > now && call.Num("authorizationDeadline") > now;
    internal static bool MediaOpen(JsonNode? call, long now) => call.Bool("formal") && Permitted(call, now) &&
        call.Bool("mediaReady") && !call.Bool("interrupted");

    internal static (bool? Mic, bool? Listening) Controls(JsonNode? call, JsonNode? row, long now)
    {
        if (!Permitted(call, now) || !row.Bool("confirmed") || !row.Bool("formal") || row.Bool("self") ||
            row.Num("audioDeadline") <= now) return (null, null);
        return (row?["mic"]?.GetValue<bool>(), row?["listening"]?.GetValue<bool>());
    }

    internal static bool Active(JsonNode? call)
    {
        var security = call?["security"];
        var entry = call.Str("entry");
        if (!call.Bool("formal") || call.Str("group") == "" || call.Str("room") == "" ||
            entry == "" || security.Str("entry") != entry || security.Str("session") == "" ||
            security.Num("rosterRevision") <= 0) return false;
        var ids = new HashSet<string>();
        foreach (var peer in call.Rows("peers"))
        {
            var id = peer.Str("id");
            if (!peer.Bool("formal") || !peer.Bool("confirmed") || id == "" || !ids.Add(id) ||
                peer.Bool("self") != (id == entry)) return false;
        }
        return ids.Contains(entry) && ids.Count == call.List("peers").Count && ids.Count <= 10;
    }

    internal static RoomSecurity Read(JsonNode? call, long now)
    {
        var security = call?["security"];
        var level = security.Str("level");
        if (level == "unsafe") return new("unsafe", [], []);
        // Retain the caution text even if the detailed projection is unavailable.
        var unknown = level == "limited" ? new RoomSecurity("limited", [], []) : Pending;
        if (call.Num("authorizationDeadline") <= now || call.Num("roundDeadline") <= now ||
            call.Bool("ready") && !Permitted(call, now)) return Pending;
        if (!Active(call) || security.Num("deadline") <= 0 ||
            security?["pairs"] is not JsonArray pairs || security["myPending"] is not JsonArray pending) return unknown;
        var people = call.Rows("peers").ToDictionary(p => p.Str("id"));
        var me = security.Str("entry");
        var n = people.Count;
        if (pairs.Count != n * (n - 1) / 2 || security.Num("total") != pairs.Count) return unknown;
        var local = new HashSet<string>();
        foreach (var item in pending)
            if (item?.ToString() is not { } id || id == me || !people.ContainsKey(id) || !local.Add(id)) return unknown;
        if (n == 1) return level == "solo" && security.Num("done") == 0 && security.Num("deadline") > now
            ? new("solo", [], []) : unknown;

        var seen = new HashSet<(string, string)>();
        var mine = new List<RoomPair>();
        var others = new List<RoomPair>();
        int reportedDone = 0;
        bool Fresh(string id) => id == me || people[id].Num("verificationDeadline") > now;
        foreach (var row in pairs)
        {
            var a = row.Str("a");
            var b = row.Str("b");
            if (!people.ContainsKey(a) || !people.ContainsKey(b) || a == b ||
                !seen.Add(string.CompareOrdinal(a, b) < 0 ? (a, b) : (b, a))) return unknown;
            if (b == me) (a, b) = (b, a);
            var state = row.Str("state");
            if (state is not ("complete" or "incomplete" or "pending") ||
                a == me && local.Contains(b) && state != "incomplete") return unknown;
            if (state == "complete") reportedDone++;
            var status = state switch
            {
                "complete" when !Fresh(a) || !Fresh(b) => PairStatus.Pending,
                "complete" => PairStatus.Complete,
                "pending" => PairStatus.Pending,
                _ when a != me && (row.Num("incompleteDeadline") <= now || !Fresh(a) && !Fresh(b)) => PairStatus.Pending,
                _ when a != me => PairStatus.Incomplete,
                _ when local.Contains(b) => PairStatus.CheckDevice,
                _ when !Fresh(b) => PairStatus.Pending,
                _ => PairStatus.WaitingForPeer
            };
            (a == me ? mine : others).Add(new(people[a], people[b], status));
        }
        var result = new RoomSecurity(level, mine.ToArray(), others.ToArray());
        var expected = reportedDone == result.Total ? "verified" :
            pairs.Any(p => p.Str("state") == "incomplete") ? "limited" : "pending";
        if (level != expected || reportedDone != security.Num("done") || result.Mine.Length != n - 1) return unknown;
        // The summary deadline is the first recheck, not the last date of
        // every independent proof. Only affected pairs become pending.
        if (result.Done == result.Total) return security.Num("deadline") > now ? result : Pending;
        bool incomplete = mine.Concat(others).Any(p => p.Status is not (PairStatus.Pending or PairStatus.Complete));
        return result with { Level = incomplete ? "limited" : "pending" };
    }
}

internal sealed record SecurityChange(string Room, string Session, string Entry, long Revision, long Id, bool Warning)
{
    internal object Ack(string result) => new { room = Room, session = Session, entry = Entry,
        rosterRevision = Revision, eventId = Id, result };
}

// Compare admissions, never key epochs. A series of pending reports must
// keep the last confirmed revision as its baseline.
internal sealed class RoomHistory
{
    private (int Login, string Room, string Session, string Entry) scope;
    private long revision, lastEvent, replacedJoin;
    private bool verified;
    internal bool Changed { get; private set; }
    internal bool AwaitingGrade => Changed && verified;
    internal bool JoinReplaced { get; private set; }

    internal void Observe(int login, JsonNode? call, RoomSecurity view)
    {
        var security = call?["security"];
        var next = (login, call.Str("room"), security.Str("session"), call.Str("entry"));
        if (next != scope)
        {
            scope = next;
            revision = lastEvent = replacedJoin = 0;
            verified = false;
        }
        var current = security.Num("rosterRevision");
        var active = RoomSecurity.Active(call);
        Changed = active && view.Level == "pending" && revision > 0 && current != revision;
        // publish() sends the snapshot first, sometimes before the first
        // permit. Reserve the join sound now, but never create a grade cue here.
        if (active && view.Level is "solo" or "limited" or "verified")
        {
            if (verified && view.Level == "limited") replacedJoin = current;
            verified = view.Level == "verified";
        }
        JoinReplaced = current > 0 && current == replacedJoin;
        if (active && (view.Level is "solo" or "limited" or "verified" || revision == 0 && view.Total > 0))
            revision = current;
    }

    internal SecurityChange? TakeChange(JsonNode? call, JsonNode? change)
    {
        var security = call?["security"];
        var current = security.Num("rosterRevision");
        var direction = (change.Str("from"), change.Str("to"));
        if (!RoomSecurity.Active(call) || security.Str("level") is "solo" or "unsafe" ||
            scope.Room != call.Str("room") || scope.Session != security.Str("session") || scope.Entry != call.Str("entry") ||
            change.Str("room") != scope.Room || change.Str("session") != scope.Session ||
            change.Str("entry") != scope.Entry || change.Num("rosterRevision") != current ||
            change.Num("eventId") <= lastEvent ||
            direction is not (("verified", "limited") or ("limited", "verified"))) return null;
        lastEvent = change.Num("eventId");
        var warning = direction.Item2 == "limited";
        if (warning) { replacedJoin = current; JoinReplaced = true; }
        return new(scope.Room, scope.Session, scope.Entry, current, lastEvent, warning);
    }
}
