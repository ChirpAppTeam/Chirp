using System.Text.Json.Nodes;

namespace Chirp;

internal sealed record FriendAccount(JsonNode Profile, JsonNode[] Devices);

internal static class IdentityDirectory
{
    internal static string PrivateLabel(JsonNode? person) =>
        person.Str("trust") == "verified" ? person.Str("label") : "";

    // A suggestion in the editor never changes the current device's trust.
    internal static string VerificationLabel(JsonNode? directory, JsonNode peer)
    {
        var account = peer.Str("account");
        var saved = directory.Rows("friends").FirstOrDefault(f => account != "" && f.Str("account") == account).Str("label");
        return saved.Length != 0 ? saved : peer.Str("name");
    }

    internal static bool Matches(JsonNode item, string term) =>
        new[] { "account", "id", "device", "name", "label", "fingerprint", "request", "platform" }
            .Any(k => item.Str(k).Contains(term, StringComparison.CurrentCultureIgnoreCase)) ||
        item.Str("platform") == "android" && "安卓".Contains(term, StringComparison.Ordinal);

    // Search after grouping so a fingerprint match still opens the whole account.
    internal static FriendAccount[] Friends(IEnumerable<JsonNode> rows, string term) =>
        rows.GroupBy(d => d.Str("account"), StringComparer.Ordinal)
            .Where(g => g.Any(d => Matches(d, term)))
            .Select(g => g.OrderByDescending(d => d.Bool("authorized"))
                .ThenBy(d => d.Str("platform"), StringComparer.Ordinal).ThenBy(d => d.Str("id"), StringComparer.Ordinal).ToArray())
            .Select(devices => new FriendAccount(devices[0], devices))
            .OrderBy(f => f.Profile.Str("label"), StringComparer.CurrentCultureIgnoreCase)
            .ThenBy(f => f.Profile.Str("account"), StringComparer.Ordinal).ToArray();

    private static bool HasIdentity(JsonNode p) =>
        p.Str("account") != "" && p.Str("device") != "" && p.Str("fingerprint") != "";

    internal static bool SameDevice(JsonNode left, JsonNode right) =>
        HasIdentity(left) && left.Str("account") == right.Str("account") &&
        left.Str("device") == right.Str("device") && left.Str("fingerprint") == right.Str("fingerprint");

    internal static IEnumerable<JsonNode> RoomTargets(JsonNode? call)
    {
        if (!RoomSecurity.Active(call) || call!["security"].Str("level") == "unsafe") yield break;
        foreach (var peer in call.Rows("peers"))
            if (!peer.Bool("self") && peer.Str("verification") != "" && HasIdentity(peer)) yield return peer;
    }

    internal static JsonNode? Target(JsonNode? call, JsonNode peer) =>
        RoomTargets(call).FirstOrDefault(p => p.Str("id") == peer.Str("id") &&
            p.Str("verification") == peer.Str("verification") && SameDevice(p, peer));

    internal static bool SameBinding(JsonNode left, JsonNode right) =>
        left.Str("source") == right.Str("source") && left.Str("id") == right.Str("id") &&
        left.Str("room") == right.Str("room") && left.Str("session") == right.Str("session") &&
        left.Str("entry") == right.Str("entry") && left.Str("peerEntry") == right.Str("peerEntry") &&
        left.Str("verification") == right.Str("verification") && SameDevice(left, right);

    // Even an invitation from the same device must carry the current room binding.
    internal static bool ValidInvitation(JsonNode? call, JsonNode row) =>
        row.Str("source") == "room" && row.Str("id") != "" && row.Str("room") == call.Str("room") &&
        row.Str("session") == (call?["security"]).Str("session") && row.Str("entry") == call.Str("entry") &&
        RoomTargets(call).Any(p => p.Str("id") == row.Str("peerEntry") &&
            p.Str("verification") == row.Str("verification") && SameDevice(p, row));

    internal static JsonNode[] Invitations(JsonNode? call, JsonNode? lobby) =>
        !call.Bool("formal") ? [] : lobby.Rows("invitations").GroupBy(i => i.Str("id")).Where(g => g.Count() == 1)
            .Select(g => g.Single()).Where(i => ValidInvitation(call, i)).ToArray();

    internal static JsonNode? InvitationFor(IEnumerable<JsonNode> invitations, JsonNode peer)
    {
        var matches = invitations.Where(i => i.Str("source") == "room" && i.Str("peerEntry") == peer.Str("id") &&
            i.Str("verification") == peer.Str("verification") && SameDevice(i, peer)).Take(2).ToArray();
        return matches.Length == 1 ? matches[0] : null;
    }

    internal static int ReviewPriority(JsonNode device, ISet<string> review) =>
        review.Contains(device.Str("fingerprint")) ? 0 :
        device.Bool("self") ? 1 : device.Bool("revoked") || device.Bool("banned") ? 3 : 2;
}

internal sealed class InvitationAlerts
{
    // A brief gap in the lobby stream, a key switch or closing the notice
    // must not announce an already seen invitation a second time.
    private readonly HashSet<string> seen = new();
    internal bool First(JsonNode invitation) => seen.Add(invitation.Str("id"));
    internal void Reset() => seen.Clear();
}
