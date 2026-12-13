using System.Text.Json.Nodes;

namespace Chirp;

// A single account can have several devices. Only the exact sender can
// satisfy a room check. Keep the invitation ID and the engine's binding
// together without modifying the lobby or room snapshots.
internal static class IdentityDirectory
{
    private static IEnumerable<(JsonNode Peer, long? ExpiringIn)> ActiveChecks(JsonNode? call, long elapsed)
    {
        if (elapsed < 0 || call == null) yield break;
        foreach (var waiting in call.Rows("waiting"))
        {
            var left = waiting.Num("remaining") - elapsed;
            if (left <= 0) continue;
            long? expiringIn = waiting.Bool("expiring") ? left : null;
            if (waiting.Bool("self"))
            {
                foreach (var peer in waiting.Rows("pairs"))
                    if (peer.Bool("verify") && peer.Str("verification") != "") yield return (peer, expiringIn);
            }
            else if (waiting.Str("verification") != "") yield return (waiting, expiringIn);
        }
    }

    internal static IEnumerable<JsonNode> RoomTargets(JsonNode? call, long elapsed) =>
        ActiveChecks(call, elapsed).Select(item => item.Peer);

    internal static long? RoomExpiry(JsonNode? call, long elapsed, string token) =>
        ActiveChecks(call, elapsed).FirstOrDefault(item => item.Peer.Str("verification") == token).ExpiringIn;

    internal static bool SameDevice(JsonNode left, JsonNode right) =>
        left.Str("account") != "" && left.Str("account") == right.Str("account") &&
        left.Str("device") != "" && left.Str("device") == right.Str("device") &&
        left.Str("fingerprint") != "" && left.Str("fingerprint") == right.Str("fingerprint");

    internal static JsonNode[] Requests(JsonNode? lobby, JsonNode[] targets)
    {
        var rows = new List<JsonNode>();
        var received = new HashSet<string>(StringComparer.Ordinal);
        foreach (var invitation in lobby.Rows("invitations"))
        {
            var row = invitation.DeepClone();
            row["incoming"] = true;
            if (targets.FirstOrDefault(peer => SameDevice(peer, invitation)) is { } match)
            {
                var token = match.Str("verification");
                row["verification"] = token;
                received.Add(token);
            }
            rows.Add(row);
        }
        foreach (var peer in targets)
        {
            var token = peer.Str("verification");
            if (!received.Add(token)) continue;
            // Report only identifiers for an unconfirmed room member.
            rows.Add(new JsonObject
            {
                ["account"] = peer.Str("account"), ["device"] = peer.Str("device"),
                ["fingerprint"] = peer.Str("fingerprint"), ["verification"] = token
            });
        }
        return rows.ToArray();
    }

    internal static int ReviewPriority(JsonNode device, ISet<string> review) =>
        review.Contains(device.Str("fingerprint")) ? 0 :
        device.Bool("self") ? 1 : device.Bool("revoked") || device.Bool("banned") ? 3 : 2;
}
