using System.Text.Json.Nodes;

namespace Chirp;

internal static class IdentityDirectoryChecks
{
    internal static void Run()
    {
        static void Check(bool pass, string reason)
        {
            if (!pass) throw new InvalidDataException(reason);
        }
        var call = JsonNode.Parse("""
            {"room":"r","group":"g","entry":"a","formal":true,
             "security":{"session":"s","entry":"a","rosterRevision":1,"level":"limited"},
             "peers":[{"id":"a","self":true,"formal":true,"confirmed":true},
                {"id":"b","account":"u","device":"d","fingerprint":"f","formal":true,"confirmed":true,"verification":"ab"}],
             "waiting":[{"id":"x","status":"checking","verification":"fake","remaining":400,"pairs":[{"verification":"ab"}]}]}
            """)!;
        var lobby = JsonNode.Parse("""
            {"invitations":[
                {"source":"friend","id":"1","account":"u","device":"d","fingerprint":"f"},
                {"source":"room","id":"2","account":"u","device":"d","fingerprint":"f","room":"r","session":"s",
                    "entry":"a","peerEntry":"b","verification":"ab"}]}
            """)!;
        var peer = IdentityDirectory.RoomTargets(call).Single();
        var original = lobby.ToJsonString();
        var listBefore = IdentityDirectory.Invitations(call, lobby);
        var friend = lobby.Rows("invitations").First();
        var invited = lobby.Rows("invitations").Last();
        bool Valid(JsonNode row) => IdentityDirectory.ValidInvitation(call, row);
        Check(listBefore.Single() == invited && !Valid(friend) && peer.Str("id") == "b" &&
            IdentityDirectory.InvitationFor(listBefore, peer) == invited && IdentityDirectory.InvitationFor([friend], peer) == null &&
            !IdentityDirectory.SameBinding(invited, friend) && original == lobby.ToJsonString(), "source inferred or rewritten");
        Check(!IdentityDirectory.RoomTargets(null).Any() && IdentityDirectory.Invitations(null, lobby).Length == 0,
            "offered verification outside a room");
        foreach (var key in new[] { "account", "device", "fingerprint", "room", "session", "entry", "peerEntry", "verification", "source" })
        {
            var wrong = invited.DeepClone();
            wrong[key] = "different";
            Check(!Valid(wrong) && !IdentityDirectory.SameBinding(invited, wrong), "ignored " + key);
            wrong[key] = "";
            Check(!Valid(wrong), "accepted empty " + key);
        }
        var another = invited.DeepClone();
        another["id"] = "3";
        Check(!IdentityDirectory.SameBinding(invited, another) &&
            IdentityDirectory.InvitationFor([invited, another], peer) == null, "ambiguous invitations silently merged");
        var malformed = friend.DeepClone();
        malformed["verification"] = "ab";
        Check(!Valid(malformed), "friend used room token");
        malformed = friend.DeepClone();
        malformed.AsObject().Remove("source");
        Check(!Valid(malformed), "accepted unknown source");
        call["formal"] = false;
        Check(!IdentityDirectory.RoomTargets(call).Any() && IdentityDirectory.Invitations(call, lobby).Length == 0,
            "offered verification while waiting");
        call["formal"] = true;
        call["group"] = "rotate";
        Check(Valid(invited), "ordinary rotation cancelled exact target");
        var copy = peer.DeepClone();
        foreach (var key in new[] { "id", "verification", "device", "account", "fingerprint", "formal", "confirmed" })
        {
            peer[key] = key is "formal" or "confirmed" ? JsonValue.Create(false) : JsonValue.Create("new");
            Check(!Valid(invited) && IdentityDirectory.Target(call, copy) == null && !Valid(friend), "stale target after " + key);
            peer[key] = copy[key]!.DeepClone();
        }
        var alerts = new InvitationAlerts();
        Check(alerts.First(invited) && !alerts.First(invited.DeepClone()), "duplicate notice");
        lobby["invitations"] = new JsonArray(friend.DeepClone());
        Check(IdentityDirectory.Invitations(call, lobby).Length == 0 && !alerts.First(invited),
            "expired invitation retained or announced again");
        call["entry"] = "again";
        call["security"]!["entry"] = "again";
        call["peers"]![0]!["id"] = "again";
        Check(!Valid(invited) && !Valid(friend), "re-entry carried previous invitation");
        alerts.Reset();
        Check(alerts.First(invited), "alert history survived logout");
        var device = JsonNode.Parse("""{"name":"Site","label":"Other","trust":"newDevice","device":"n","fingerprint":"f"}""")!;
        Check(IdentityDirectory.PrivateLabel(device) == "" && ChatTimeline.SnapshotIdentity(device).Str("label") == "",
            "new device inherited a private label");
        device["trust"] = "verified";
        Check(IdentityDirectory.PrivateLabel(device) == "Other", "verified label missing");
        var directory = JsonNode.Parse("""
            {"friends":[
                {"account":"u","id":"d1","fingerprint":"first","name":"Site","label":"Robin","platform":"android","authorized":true},
                {"account":"u","id":"d2","fingerprint":"second","name":"Site","label":"Robin","platform":"android","authorized":true},
                {"account":"u","id":"d3","fingerprint":"third","name":"Site","label":"Robin","platform":"macos"},
                {"account":"v","id":"d4","fingerprint":"fourth","name":"Different","label":"Robin","platform":"ios"}]}
            """)!;
        var devices = directory.Rows("friends");
        var groups = IdentityDirectory.Friends(devices, "");
        Check(groups.Length == 2 && groups[0].Devices.Length == 3 && groups[1].Devices.Single().Str("id") == "d4",
            "different accounts with the same label merged or repeated platforms dropped");
        foreach (var search in new[] { "second", "安卓", "Android", "Mac", "Site" })
            Check(IdentityDirectory.Friends(devices, search).Single().Devices.Length == 3, "lost siblings when searching " + search);
        var candidate = JsonNode.Parse("""{"account":"u","name":"Site","device":"new","fingerprint":"different","trust":"newDevice","platform":"windows"}""")!;
        Check(IdentityDirectory.VerificationLabel(null, candidate) == "Site" &&
            IdentityDirectory.VerificationLabel(directory, candidate) == "Robin" && IdentityDirectory.PrivateLabel(candidate) == "",
            "wrong first or returning account suggestion, or private label shown before verification");
        var changedPlatform = candidate.DeepClone();
        changedPlatform["platform"] = "ios";
        var snapshot = ChatTimeline.SnapshotIdentity(candidate);
        Check(IdentityDirectory.SameDevice(candidate, changedPlatform) && snapshot.Str("platform") == "windows" &&
            snapshot.Str("label") == "", "platform affected identity or changed the message snapshot");
        Console.WriteLine("PASS grouped friends, same-platform siblings, nickname suggestions and platform metadata");
        Console.WriteLine("PASS room-only verification, cross invites, expiry, admission changes, alerts and labels");
        var list = JsonNode.Parse("""
            {"items":[{"id":"old","revoked":true},{"id":"regular"},{"id":"issued","fingerprint":"ABC"},{"id":"current","self":true}]}
            """)!;
        var review = new HashSet<string> { "ABC" };
        if (!list.Rows("items").OrderBy(d => IdentityDirectory.ReviewPriority(d, review)).Select(d => d.Str("id"))
            .SequenceEqual(["issued", "current", "regular", "old"]))
            throw new InvalidDataException("Device needing review was not prioritized");
        Console.WriteLine("PASS personal device review, room verification identity, invitation binding and expiry");
    }
}
