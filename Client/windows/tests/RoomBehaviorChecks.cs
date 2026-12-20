using System.Globalization;
using System.Text.Json.Nodes;

namespace Chirp;

internal static class RoomBehaviorChecks
{
    internal static void Run()
    {
        static void Check(bool pass, string reason)
        {
            if (!pass) throw new InvalidOperationException(reason);
        }
        var rooms = JsonNode.Parse("""
            [{"room":"1","name":"海边客厅","members":[{"name":"青禾"}]},
             {"room":"2","name":"放映室","description":"周五电影夜","members":[]}]
            """)!.AsArray();
        foreach (var language in new[] { "zh-CN", "en-US" })
        {
            RoomResult[] Find(string query) => RoomResult.Search(rooms, query, RoomFilter.All, CultureInfo.GetCultureInfo(language));
            Check(Find("青禾").Single().Id == "1" && Find("电影").Single().Id == "2" &&
                RoomResult.Select(Find("山谷"), "1", "2") == "" && Find("").Length == 2,
                $"room search did not clear stale results for {language}");
        }
        Console.WriteLine("PASS room search by member and description, empty results and clearing the query");

        var audio = new AudioReadiness();
        var call = JsonNode.Parse("""
            {"group":"A","ready":true,"mediaReady":true,"canPrepareMic":true,"listening":true,
             "deadline":9000,"playbackDeadline":9500}
            """)!;
        bool CanOpen(long now) => audio.CanPrepareMic(call, now, routeSuspended: false);
        audio.Observe(100, true, false, false);
        Check(!CanOpen(100), "the first media permit enabled unmute before output started");
        var track = JsonNode.Parse("""{"published":true,"subscribed":false}""")!;
        audio.Observe(8100, true, !CallReception.Pending(track, 100), false);
        Check(audio.Delayed && !CanOpen(8100), "a delayed remote subscription enabled unmute");
        track["subscribed"] = true;
        audio.Observe(8200, true, !CallReception.Pending(track, 100), false);
        Check(CanOpen(8200) && !audio.CanPrepareMic(call, 8200, routeSuspended: true),
            "the first playable connection or a suspended route ignored the microphone gate");
        call["listening"] = false;
        Check(CanOpen(8300), "stopping listening also disabled the microphone");
        call["interrupted"] = true;
        Check(!CanOpen(8400), "unmute allowed during an interruption");
        call["interrupted"] = false;
        call["exhausted"] = true;
        Check(!CanOpen(8500), "unmute allowed after exhausting voice keys");
        call["exhausted"] = false;
        Check(!CanOpen(9000), "playback grace extended an expired sending permit");
        call["ready"] = false;
        call["mediaReady"] = false;
        call["previousGroup"] = "A";
        call["playbackDeadline"] = 0L;
        call["previousPlaybackDeadline"] = 9500L;
        call["group"] = "B";
        audio.Observe(9100, false, false, false);
        Check(CanOpen(9100) && !CanOpen(9500) && !new AudioReadiness().CanPrepareMic(call, 9100, false),
            "verified switch intent escaped its call or receive grace");
        call["canPrepareMic"] = false;
        Check(!CanOpen(9200), "the engine denied unmute but playback grace overrode it");
        Console.WriteLine("PASS first audio readiness, microphone intent, interruptions and key switch expiry");

        var room = JsonNode.Parse("""
            {"room":"lobby","entry":"b","formal":true,"group":"first","ready":true,"deadline":1000,
             "peers":[{"id":"a","formal":true,"confirmed":true},{"id":"b","formal":true,"confirmed":true,"self":true},
                      {"id":"c","formal":true,"confirmed":true}],
             "security":{"entry":"b","session":"s","rosterRevision":3,"level":"limited","total":3,"done":1,
             "myPending":["c"],"pairs":[{"a":"a","b":"b","state":"complete"},{"a":"a","b":"c","state":"incomplete"},
                 {"a":"b","b":"c","state":"incomplete"}]}}
            """)!;
        var security = room["security"]!;
        room["authorizationDeadline"] = 2000L;
        room["roundDeadline"] = 2000L;
        security["deadline"] = 550L;
        room["peers"]![0]!["verificationDeadline"] = 550L;
        room["peers"]![2]!["verificationDeadline"] = 900L;
        security["pairs"]![1]!["incompleteDeadline"] = 900L;
        foreach (bool replyFirst in new[] { true, false })
        {
            var mic = new CallMicrophone(1, "lobby", "b", true);
            var view = room.DeepClone();
            view["muted"] = true;
            Check(mic.Observe(1, view) && mic.Waiting && !mic.On && !mic.Matches(2, view),
                "the join choice must not count as capture or survive another login");
            mic.Request("first", 1);
            view["muted"] = false;
            if (replyFirst) mic.Acknowledge();
            else Check(mic.Observe(1, view), "rejected the current snapshot");
            Check(!mic.On && mic.Opening, "opened before both acknowledgement and matching unmute");
            if (replyFirst) Check(mic.Observe(1, view), "rejected the acknowledged group");
            else mic.Acknowledge();
            Check(mic.On && !mic.Waiting, "lost explicit microphone choice");
            view["group"] = "";
            Check(mic.Observe(1, view) && mic.On, "forgot the choice when retiring bindings");
            view["group"] = "new";
            Check(mic.Observe(1, view) && mic.On, "required a second join on rebuild");
            view["muted"] = true;
            Check(!mic.Observe(1, view), "ignored forced mute during restoration");
            mic.Mute();
            mic.Request("new", 2);
            mic.Mute();
            mic.Acknowledge();
            view["muted"] = false;
            Check(mic.Observe(1, view) && !mic.Wanted, "late success reopened a cancelled mic");
            mic.Request("new", 3);
            view["group"] = "later";
            Check(!mic.Observe(1, view), "unmute request crossed a switch");
            mic.Mute();
            foreach (var key in new[] { "entry", "room", "session" })
            {
                var foreign = view.DeepClone();
                (key == "session" ? foreign["security"]! : foreign)[key] = "foreign";
                Check(!mic.Observe(1, foreign), $"mic crossed {key}");
            }
        }
        Console.WriteLine("PASS microphone RPC ordering, revocation, scope and rebuild intent");
        var pairs = security.List("pairs");
        RoomSecurity View() => RoomSecurity.Read(room, 200);
        var start = View();
        Check(start is { Done: 1, Total: 3, AllMine: false } && start.With("c")?.Status == PairStatus.CheckDevice &&
            start.With("a")?.Status == PairStatus.Complete, "0/1 or local entry on second side");
        security["myPending"] = new JsonArray();
        Check(View().With("c")?.Status == PairStatus.WaitingForPeer && !View().AllMine, "1/0 counted as complete");
        pairs[2]!["state"] = "pending";
        Check(View().With("c")?.Status == PairStatus.Pending && !View().AllMine, "1/unknown inferred rejection");
        pairs[2]!["state"] = "complete";
        security["done"] = 2L;
        Check(View() is { Level: "limited", Done: 2, AllMine: true, Others: [{ Status: PairStatus.Incomplete }] },
            "two-way local completion implied full verification");
        pairs[1]!["state"] = "pending";
        security["level"] = "pending";
        Check(View() is { AllMine: true, Others: [{ Status: PairStatus.Pending }] }, "other pending counted as incomplete");
        pairs[1]!["state"] = "complete";
        security["done"] = 3L;
        security["level"] = "verified";
        Check(View() is { Level: "verified", AllMine: true, Done: 3, Total: 3 }, "1/1 missing");
        var firstPeer = room["peers"]![0]!;
        firstPeer["audioDeadline"] = 450L;
        firstPeer["mic"] = true;
        firstPeer["listening"] = false;
        Check(RoomSecurity.Controls(room, firstPeer, 449) == (true, false) &&
            RoomSecurity.Controls(room, firstPeer, 450) == (null, null) && RoomSecurity.Read(room, 450).Done == 3,
            "control evidence extended or confused with verification");
        Check(RoomSecurity.Read(room, 550) is { Level: "pending", Done: 1, Total: 3 } &&
            RoomSecurity.Read(room, 900) is { Level: "pending", Done: 0, Total: 3 }, "per-member evidence expiry");
        var limited = room.DeepClone();
        limited["security"]!["pairs"]![1]!["state"] = "incomplete";
        limited["security"]!["done"] = 2L;
        limited["security"]!["level"] = "limited";
        Check(RoomSecurity.Read(limited, 550) is { Level: "limited", Done: 1 } &&
            RoomSecurity.Read(limited, 900) is { Level: "pending", Done: 0 }, "remote negative evidence expiry");
        limited["security"]!["myPending"] = new JsonArray("c");
        limited["security"]!["pairs"]![2]!["state"] = "incomplete";
        limited["security"]!["done"] = 1L;
        Check(RoomSecurity.Read(limited, 900) is { Level: "limited", Done: 0 } && RoomSecurity.Read(limited, 900)
            .With("c")?.Status == PairStatus.CheckDevice, "expired remote suppressed a local downgrade");
        Console.WriteLine("PASS per-peer switch and pair deadlines, local and remote downgrade, no delayed green");
        Check(RoomSecurity.Read(room, 1000) is { Level: "pending", AllMine: false }, "expired permit retained green");
        foreach (var defect in new[] { "missing", "duplicate", "outsider", "wrongEntry", "self", "waiting", "falseGreen", "noPending", "wrongPending", "wrongCount", "noGroup", "unsafe" })
        {
            var test = room.DeepClone();
            var s = test["security"]!;
            var rows = s.List("pairs");
            switch (defect)
            {
                case "missing": rows.RemoveAt(2); break;
                case "duplicate": rows[2] = rows[0]!.DeepClone(); break;
                case "outsider": rows[1]!["a"] = "outside"; break;
                case "wrongEntry": s["entry"] = "old"; break;
                case "self": test["peers"]![1]!["self"] = false; break;
                case "waiting": test["peers"]![2]!["formal"] = false; break;
                case "falseGreen": rows[0]!["state"] = "incomplete"; break;
                case "noPending": s.AsObject().Remove("myPending"); break;
                case "wrongPending": s["myPending"] = new JsonArray("a"); break;
                case "wrongCount": s["done"] = 1L; break;
                case "noGroup": test["group"] = ""; break;
                case "unsafe": s["level"] = "unsafe"; break;
            }
            Check(RoomSecurity.Read(test, 200) is { AllMine: false, Level: not "verified" }, defect);
        }

        var history = new RoomHistory();
        bool Changed(int login = 1)
        {
            history.Observe(login, room, View());
            return history.Changed;
        }
        Check(!Changed(), "change on first admission");
        room["group"] = "rotation";
        Check(!Changed() && View() is { Level: "verified", Done: 3, Total: 3 } &&
            RoomSecurity.Controls(room, firstPeer, 200) == (true, false), "continuous switch lost valid evidence");
        // Exercise missing evidence independently of the group change.
        security["level"] = "pending";
        pairs[2]!["state"] = "pending";
        security["done"] = 2L;
        room["ready"] = false;
        room["mediaReady"] = false;
        Check(!Changed() && View() is { Level: "pending", Done: 2, Total: 3 },
            "receive-only switch suppressed the current report projection");
        room["ready"] = true;
        room["mediaReady"] = true;
        Check(!Changed() && !Changed() && View().Level == "pending", "missing report after permit recovery");
        security["rosterRevision"] = 4L;
        Check(Changed() && Changed() && history.AwaitingGrade, "changed roster lost during pending snapshots");
        room["group"] = "";
        Check(!Changed() && !View().AllMine, "missing round used as evidence");
        room["group"] = "new";
        Check(Changed(), "rebuild erased confirmed revision");
        security["level"] = "limited";
        pairs[2]!["state"] = "incomplete";
        Check(!Changed() && history.JoinReplaced && !history.AwaitingGrade, "join played before the grade event");
        var change = JsonNode.Parse("""
            {"from":"verified","to":"limited","eventId":1,"room":"lobby","entry":"b","session":"s","rosterRevision":4}
            """)!;
        Check(history.TakeChange(room, change) is { Warning: true } && history.TakeChange(room, change) == null, "repeated downgrade");
        change["eventId"] = 2L;
        change["rosterRevision"] = 3L;
        Check(history.TakeChange(room, change) == null, "stale grade");
        change["rosterRevision"] = 4L;
        Check(history.TakeChange(room, change) is { Warning: true }, "new transition suppressed");
        change["from"] = "limited";
        change["to"] = "verified";
        change["eventId"] = 3L;
        foreach (var key in new[] { "entry", "room", "session" })
        {
            var foreign = change.DeepClone();
            foreign[key] = "foreign";
            Check(history.TakeChange(room, foreign) == null, $"wrong {key} consumed event");
        }
        Check(history.TakeChange(room, change) is { Warning: false } && history.TakeChange(room, change) == null,
            "missing or repeated security recovery");
        security["level"] = "pending";
        pairs[2]!["state"] = "pending";
        Check(!Changed(), "stable revision not advanced");
        security["rosterRevision"] = 5L;
        Check(!Changed(2), "new login");
        security["session"] = "different";
        security["rosterRevision"] = 6L;
        Check(!Changed(2), "new session");
        history.Observe(2, null, RoomSecurity.Pending);
        Check(!Changed(2), "leave retained roster");
        security["entry"] = "again";
        room["entry"] = "again";
        room["peers"]![1]!["id"] = "again";
        security["rosterRevision"] = 7L;
        Check(!Changed(2) && !View().AllMine, "new entry retained progress");
        room["peers"] = JsonNode.Parse("""[{"id":"again","formal":true,"confirmed":true,"self":true}]""");
        security["level"] = "solo";
        security["pairs"] = new JsonArray();
        security["done"] = 0L;
        security["total"] = 0L;
        Check(View() is { Level: "solo", Total: 0, AllMine: false }, "empty list counted as mutual");
        Console.WriteLine("PASS C01-C08 pair projection, missing evidence, one-sided saves, rotations, admission scope and alerts");
        PresenceSounds();
    }

    private static void PresenceSounds()
    {
        var room = JsonNode.Parse("""
            {"room":"room","entry":"me","formal":true,"group":"first",
             "security":{"entry":"me","session":"session","rosterRevision":1,"level":"verified"},
             "peers":[{"id":"me","formal":true,"confirmed":true,"self":true},
                      {"id":"other","formal":true,"confirmed":true}]}
            """)!;
        var history = new RoomHistory();
        var presence = new RoomPresence();
        var security = room["security"]!;
        void Observe(string level, long revision, long at, params bool[] expected)
        {
            security["level"] = level;
            security["rosterRevision"] = revision;
            history.Observe(1, room, new RoomSecurity(level, [], []));
            var cues = presence.Confirm(room, history, at).ToArray();
            if (!cues.Select(c => c.Joined).SequenceEqual(expected) || cues.Any(c => c.Deadline <= at))
                throw new InvalidOperationException($"Wrong presence cue at {at} ms");
        }
        void Add(string id) => room.List("peers").Add(new JsonObject { ["id"] = id, ["formal"] = true, ["confirmed"] = true });
        Observe("verified", 1, 0, true);
        Add("c");
        Observe("pending", 2, 100);
        Observe("pending", 2, 300);
        Observe("verified", 2, 350, true);
        Observe("verified", 2, 351);
        Add("d");
        Observe("pending", 3, 400);
        Observe("limited", 3, 900);
        Observe("limited", 3, 910);
        Add("e");
        Observe("limited", 4, 950, true);
        Observe("verified", 4, 1000);
        Add("f");
        Observe("pending", 5, 1100);
        Observe("verified", 5, 4200);
        room.List("peers").RemoveAt(5);
        Observe("verified", 6, 4300, false);
        history.Observe(1, null, RoomSecurity.Pending);
        presence.Reset();
        Observe("limited", 7, 4500, true);
        Observe("limited", 7, 4501);
        Console.WriteLine("PASS verified, limited and newcomer joins, pending downgrade, 3-second expiry and exit");
    }
}
