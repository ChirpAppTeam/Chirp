using System.Text.Json.Nodes;

namespace Chirp;

internal static class IdentityDirectoryChecks
{
    internal static void Run()
    {
        var call = JsonNode.Parse("""
            {"waiting":[
                {"self":true,"expiring":true,"remaining":500,"pairs":[
                  {"verify":true,"verification":"m1","account":"a","device":"p","fingerprint":"A"},
                  {"verify":true,"verification":"m2","account":"b","device":"q","fingerprint":"B"},
                  {"verify":false,"verification":"disabled"}]},
                {"remaining":300,"verification":"w","account":"c","device":"r","fingerprint":"C","name":"hint"},
                {"remaining":100,"verification":"expired"}]}
            """)!;
        var lobby = JsonNode.Parse("""
            {"invitations":[
                {"id":"1","account":"a","device":"p","fingerprint":"A"},
                {"id":"2","account":"a","device":"p","fingerprint":"A"},
                {"id":"3","account":"b","device":"q","fingerprint":"stale"},
                {"id":"4","account":"b","device":"other","fingerprint":"B"},
                {"id":"5","account":"another","device":"q","fingerprint":"B"}]}
            """)!;
        var targets = IdentityDirectory.RoomTargets(call, 100).ToArray();
        var rows = IdentityDirectory.Requests(lobby, targets);
        if (!rows.Select(r => r.Str("verification")).SequenceEqual(["m1", "m1", "", "", "", "m2", "w"]) ||
            !rows.Where(r => r.Bool("incoming")).Select(r => r.Str("id")).SequenceEqual(["1", "2", "3", "4", "5"]) ||
            rows[^1].Str("name") != "" || lobby.Rows("invitations").Any(r => r["verification"] != null || r.Bool("incoming")))
            throw new InvalidDataException("Misbound incoming invitation, duplicate offer or mutated snapshot");
        if (IdentityDirectory.RoomTargets(call, 500).Any() || IdentityDirectory.RoomTargets(null, 0).Any() ||
            IdentityDirectory.Requests(lobby, []).Any(r => r.Str("verification") != ""))
            throw new InvalidDataException("Verification binding survived room expiry");
        if (IdentityDirectory.RoomExpiry(call, 100, "m2") != 400 || IdentityDirectory.RoomExpiry(call, 100, "w") != null ||
            IdentityDirectory.RoomExpiry(call, 100, "disabled") != null || IdentityDirectory.RoomExpiry(call, 500, "m1") != null)
            throw new InvalidDataException("Invitation showed a stale or unrelated countdown");
        call["waiting"]![1]!["expiring"] = true;
        if (IdentityDirectory.RoomExpiry(call, 100, "w") != 200)
            throw new InvalidDataException("Admitted member did not see the applicant's deadline");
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
