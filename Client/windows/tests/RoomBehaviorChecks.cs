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
        call["group"] = "B";
        audio.Observe(9100, false, false, false);
        Check(CanOpen(9100) && !CanOpen(9500) && !new AudioReadiness().CanPrepareMic(call, 9100, false),
            "verified switch intent escaped its call or receive grace");
        call["canPrepareMic"] = false;
        Check(!CanOpen(9200), "the engine denied unmute but playback grace overrode it");
        Console.WriteLine("PASS first audio readiness, microphone intent, interruptions and key switch expiry");

        static JsonObject Request(string id, bool local, long remaining = 30000) => new()
        {
            ["id"] = id, ["status"] = "verification", ["remaining"] = remaining,
            ["pairs"] = new JsonArray(new JsonObject
            {
                ["memberResult"] = local ? "missing" : "trusted", ["waitingResult"] = "trusted"
            })
        };

        var cues = new VerificationSounds();
        var a = Request("a", true);
        var b = Request("b", false);
        cues.Observe([a, b], 100, 100, true);
        Check(cues.Due(100), "new verification did not start");
        cues.Finished(950);
        Check(!cues.Due(5949) && cues.Due(5950), "repeat must wait five seconds after completion");
        cues.Silence("a", true);
        cues.Observe([a, b], 100, 5960, true);
        Check(!cues.Due(5960), "non-local work repeated");
        var c = Request("c", true);
        cues.Observe([a, b, c], 100, 5970, true);
        Check(cues.Due(5970), "another request was silenced");
        cues.Silence("a", false);
        cues.Observe([a, b, c], 100, 5980, true);
        cues.Silence("c", true);
        cues.Observe([a, b, c], 100, 5990, true);
        Check(cues.Due(5990), "one muted request stopped overlapping reminders");
        cues.Observe([Request("a", false), b, c], 100, 6000, true);
        Check(!cues.Due(6000), "reminder persisted after local pair completion");

        cues.Pause();
        cues.Observe([a, Request("d", false)], 100, 7000, false);
        cues.Observe([Request("d", false)], 100, 7100, true);
        Check(!cues.Due(7100), "replayed a past non-local announcement after resuming");
        cues.Observe([a], 100, 7300, true);
        Check(cues.Due(7300) && !cues.Due(30100), "past-deadline reminder reached playback");
        cues.Update([]);
        cues.Observe([Request("c", false)], 31000, 31000, true);
        Check(cues.Due(31000), "retained silencing after the reservation ended");
        cues.Finished(32000);
        Check(!cues.Due(38000), "unrelated member repeated a single notice");
        Console.WriteLine("PASS room reminder ownership, overlapping cues, expiry and listening recovery");
    }
}
