using System.Globalization;
using System.Text;
using System.Text.Json.Nodes;

namespace Chirp;

// All values are physical pixels. The caller translates the display-local
// work area to virtual-desktop coordinates before applying these bounds.
internal readonly record struct WindowPlacement(int X, int Y, int Width, int Height, int MinWidth, int MinHeight)
{
    internal static WindowPlacement Fit(int x, int y, int width, int height, uint dpi)
    {
        ArgumentOutOfRangeException.ThrowIfNegativeOrZero(width);
        ArgumentOutOfRangeException.ThrowIfNegativeOrZero(height);
        var scale = (dpi == 0 ? 96 : dpi) / 96.0;
        var minimum = (int)Math.Ceiling(420 * scale);
        var inset = (int)Math.Round(12 * scale);
        int Span(int available, int preferred) => Math.Min(available,
            Math.Max(minimum, Math.Min((int)Math.Round(preferred * scale), available - inset * 2)));
        var w = Span(width, 1184);
        var h = Span(height, 780);
        return new(x + (width - w) / 2, y + (height - h) / 2, w, h,
            Math.Min(width, minimum), Math.Min(height, minimum));
    }
}

// The engine assigns each state projection a strictly increasing number.
// Per-login lobby and authorization snapshots have independent counters.
internal sealed class SessionOrder
{
    private long accepted;
    internal bool Advance(JsonNode next)
    {
        long number = next.Num("sequence");
        if (number <= accepted) return false;
        accepted = number;
        return true;
    }
    internal static JsonNode? Latest(JsonNode? current, JsonNode? next) =>
        current.Num("sequence") > next.Num("sequence") ? current : next;
}

// A late network recovery or a switch back to an old foreground window
// must never sign in by surprise. Start the window after unlocking the vault.
internal sealed class LaunchLogin
{
    private bool armed = true;
    private long? opened;
    // Only the last signed-in device has a saved launch choice. A new
    // selection defaults to on without overriding that device's opt-out.
    internal static bool DefaultFor(JsonNode row) => !row.Bool("selected") || row.Bool("restore");
    internal void Disarm() => armed = false;
    internal void Clock(string status)
    {
        if (status is "offset" or "unavailable") Disarm();
    }
    internal bool Take(long now, bool ready)
    {
        if (!armed) return false;
        opened ??= now;
        if (now - opened.Value is < 0 or >= 10_000)
        {
            Disarm();
            return false;
        }
        if (!ready) return false;
        Disarm();
        return true;
    }
}

// Preserve verified results across page redraws for the lifetime of this client.
internal sealed class ApplicationReceipts
{
    private readonly record struct Key(string Scope, string Account, string Fingerprint, string Request);
    private readonly Dictionary<Key, string> results = new();
    private static Key KeyFor(string scope, JsonNode row) =>
        new(scope, row.Str("account"), row.Str("fingerprint"), row.Str("request"));

    internal void Remember(string scope, JsonNode receipt)
    {
        var status = receipt.Str("state");
        if (status is not ("pending" or "approved" or "rejected")) throw new IOException("REQUEST_FAILED");
        results[KeyFor(scope, receipt)] = status;
    }

    internal string Status(string scope, JsonNode row) => results.GetValueOrDefault(KeyFor(scope, row), "");
    internal void Forget(string scope, JsonNode row) => results.Remove(KeyFor(scope, row));
    internal void Clear() => results.Clear();
}

internal static class DesktopText
{
    // A system Uri may represent an empty path as "/". Keep the raw
    // escaped query, including duplicate fields, for the engine to check.
    internal static string? ActivationLink(string? link)
    {
        if (link is not { Length: > 0 and <= 4096 } || link.Any(char.IsControl) || link.Contains('#')) return null;
        var split = link.IndexOf('?');
        if (split <= 0 || split == link.Length - 1) return null;
        var address = link[..split];
        if (address.EndsWith('/')) address = address[..^1];
        return address is "chirp://connect" or "chirp://pair" ? address + link[split..] : null;
    }

    internal static bool English(int choice, IEnumerable<string> preferred)
    {
        if (choice != 0) return choice == 2;
        foreach (var tag in preferred)
        {
            var parts = tag.Replace('_', '-').ToLowerInvariant().Split('-');
            if (parts[0] == "en") return true;
            if (parts[0] != "zh") continue;
            if (parts.Contains("hans")) return false;
            if (parts.Contains("hant") || parts.Any(x => x is "tw" or "hk" or "mo")) continue;
            return false;
        }
        return true;
    }

    internal static string Milliseconds(JsonNode? sample, IFormatProvider culture) =>
        sample is JsonValue value && value.TryGetValue<double>(out var ms) && double.IsFinite(ms)
            ? ms.ToString("F2", culture) + " ms" : "—";

    internal static string WireText(string value) => value.Replace("\r\n", "\n", StringComparison.Ordinal).Replace('\r', '\n');
    internal static bool FitsDraft(string value) => Encoding.UTF8.GetByteCount(value) <= 4096;
    internal static bool CanSend(string text) => !string.IsNullOrWhiteSpace(text) && FitsDraft(text)
        && !text.EnumerateRunes().Any(r => Rune.IsControl(r) && r.Value is not ('\n' or '\t'));
    private static bool UnsafeLabelRune(Rune rune) =>
        Rune.IsControl(rune) || rune.Value is 0x061c or 0x200e or 0x200f
            or >= 0x2028 and <= 0x202e or >= 0x2066 and <= 0x2069;

    // Mirror unicode.Cf, Other_Default_Ignorable_Code_Point and
    // Variation_Selector used by the V6 private directory.
    private static bool Ignorable(Rune rune) =>
        Rune.GetUnicodeCategory(rune) == UnicodeCategory.Format ||
        rune.Value is 0x034f or 0x115f or 0x1160 or 0x17b4 or 0x17b5 or 0x180f or 0x2065
            or 0x3164 or 0xffa0 or >= 0x180b and <= 0x180d or >= 0xfe00 and <= 0xfe0f
            or >= 0xfff0 and <= 0xfff8 or >= 0xe0000 and <= 0xe0fff;

    internal static bool ValidLabel(string value)
    {
        if (value.Length == 0 || value.Trim() != value || value.EnumerateRunes().Count() > 80) return false;
        var visible = false;
        foreach (var rune in value.EnumerateRunes())
        {
            if (UnsafeLabelRune(rune)) return false;
            if (!Rune.IsWhiteSpace(rune) && !Ignorable(rune)) visible = true;
        }
        return visible;
    }

    internal static bool ValidName(string text) => text.Length > 0 && text.Trim() == text
        && text.EnumerateRunes().Count() <= 80 && !text.EnumerateRunes().Any(UnsafeLabelRune)
        && text.EnumerateRunes().Any(r => !Rune.IsWhiteSpace(r) && !Ignorable(r) && r.Value != 0x2800
            && Rune.GetUnicodeCategory(r) is not (UnicodeCategory.NonSpacingMark or UnicodeCategory.SpacingCombiningMark or UnicodeCategory.EnclosingMark));
    internal static bool ValidRoomName(string text) => text.Length > 0 && text.Trim() == text
        && text.EnumerateRunes().Count() <= 80 && !text.EnumerateRunes().Any(Rune.IsControl);
    internal static bool CertificateDue(bool admin, long expiry, long now) =>
        admin && expiry > now && expiry - now <= 30 * 86400;
}

internal sealed class RoomPresence
{
    private HashSet<string>? peers;
    private bool rebaseline;
    private long pendingRevision, joinDeadline;

    internal void CancelPending() => pendingRevision = 0;
    internal void Resynchronize() { CancelPending(); rebaseline = peers is not null; }
    internal void Reset() { CancelPending(); peers = null; rebaseline = false; }
    internal IEnumerable<(bool Joined, long Deadline)> Confirm(JsonNode? call, RoomHistory history, long now)
    {
        var revision = call?["security"].Num("rosterRevision") ?? 0;
        var sounds = Confirm(call.Rows("peers").Select(p => p.Str("id")), call.Str("entry"));
        if (sounds.Contains(false)) yield return (false, now + 3000);
        if (sounds.Contains(true))
        {
            pendingRevision = revision;
            joinDeadline = now + 3000;
        }
        if (pendingRevision != revision || history.JoinReplaced || now >= joinDeadline) CancelPending();
        if (pendingRevision == 0 || history.AwaitingGrade) yield break;
        CancelPending();
        yield return (true, joinDeadline);
    }
    internal List<bool> Confirm(IEnumerable<string> identities, string self)
    {
        var next = identities.ToHashSet(StringComparer.Ordinal);
        var sounds = new List<bool>();
        if (self.Length == 0 || !next.Remove(self)) return sounds;
        if (peers is null) sounds.Add(true);
        else if (!rebaseline)
        {
            if (!peers.IsSubsetOf(next)) sounds.Add(false);
            if (!next.IsSubsetOf(peers)) sounds.Add(true);
        }
        peers = next;
        rebaseline = false;
        return sounds;
    }
}

internal sealed record AudioRoute(string Input, string Output, int Preset)
{
    internal AudioRoute WithAvailableEndpoints(Func<bool, string, string> activeId) => this with
    {
        Input = Input.Length > 0 && activeId(true, Input) == "" ? "" : Input,
        Output = Output.Length > 0 && activeId(false, Output) == "" ? "" : Output
    };

    internal void ApplyOrRestore(Action apply, Action restore, Action<Exception> restoreFailed)
    {
        try { apply(); }
        catch
        {
            try { restore(); }
            catch (Exception error) { restoreFailed(error); }
            throw;
        }
    }
}
