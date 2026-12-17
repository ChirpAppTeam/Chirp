using System.Collections.ObjectModel;
using System.Text.Json.Nodes;

namespace Chirp;

// Preserve the editor across transport changes. Only a current, permitted
// audience enables sending. A verified key switch preserves the draft binding
// while the first permit is outstanding.
internal readonly record struct ChatAccess(string Entry, string Audience, string Round, bool Switching, bool HasRecipients)
{
    internal bool CanEdit => Entry.Length > 0;
    internal bool CanSend => CanEdit && Audience.Length != 0 && Round.Length != 0 && !Switching;
    internal static IEnumerable<JsonNode> Recipients(JsonNode? call) =>
        call.Rows("peers").Where(p => p.Bool("formal") && !p.Bool("self"));

    // Only offer live controls for the original sender's exact admission and device.
    internal static JsonNode? CurrentAuthor(JsonNode? call, JsonNode message)
    {
        if (!call.Bool("formal") || message.Str("entry") != call.Str("entry") ||
            message["author"] is not { } author || message.Str("sender") is not { Length: > 0 } sender ||
            author.Str("entry") != sender) return null;
        return call.Rows("peers").FirstOrDefault(p => p.Str("id") == sender && p.Bool("formal") &&
            p.Bool("confirmed") && IdentityDirectory.SameDevice(author, p));
    }

    internal static ChatAccess Read(JsonNode? call, long now, bool recovering)
    {
        var entry = call.Str("entry");
        var permitted = call.Bool("formal") && call.Bool("ready") && call.Num("deadline") > now;
        // A draft can bind to the signed audience while media connects.
        var ready = permitted && call.Bool("mediaReady");
        var switching = !recovering && call.Bool("formal") && RotationPresentation.Switching(call, now);
        return new(entry, permitted || switching ? call.Str("audience") : "", ready ? call.Str("group") : "",
            switching, Recipients(call).Any());
    }
}

// The timeline belongs to one admission, independent of the lifetime of a
// virtualized list, the active navigation destination or the current MLS round.
internal sealed class ChatTimeline
{
    internal enum Delivery { Incoming, Pending, Sent, Failed }
    internal sealed class Message(JsonNode snapshot, Delivery delivery, long sequence)
    {
        internal readonly JsonNode Snapshot = snapshot;
        internal readonly long Sequence = sequence;
        internal readonly string FileID = (snapshot["file"]).Str("id");
        internal JsonNode? File = snapshot["file"];
        internal Delivery Status = delivery;
        internal bool Own => Status != Delivery.Incoming;
        internal bool Cleared;
        internal bool Saving { get; set; }
        internal bool Saved { get; set; }
        internal bool Continues(Message previous)
        {
            var author = Snapshot["author"];
            var elapsed = Snapshot.Num("sentAt") - previous.Snapshot.Num("sentAt");
            return Own == previous.Own && elapsed is >= 0 and < 120_000 &&
                Snapshot.Str("sender").Length > 0 && Snapshot.Str("sender") == previous.Snapshot.Str("sender") &&
                author.Str("fingerprint").Length > 0 && JsonNode.DeepEquals(author, previous.Snapshot["author"]);
        }
    }
    internal const int Capacity = 1000;
    internal readonly ObservableCollection<Message> Items = new();
    private readonly Dictionary<string, Message> attachments = new();
    private long sequence, lastRead;
    internal int Unread { get; private set; }
    internal bool Trimmed { get; private set; }
    internal string Draft { get; private set; } = "";
    internal string DraftAudience { get; private set; } = "";
    internal bool Rejected { get; private set; }
    internal Message? Pending { get; private set; }
    internal bool CanSend => Pending == null && !Rejected && DesktopText.CanSend(Draft);
    internal Message? ActiveUpload => attachments.Values.FirstOrDefault(row => row.File.Bool("owner") && row.File.Bool("running"));
    internal bool SendingFile => ActiveUpload != null;

    internal bool IsContinuation(Message row)
    {
        if (Items.Count == 0) return false;
        long offset = row.Sequence - Items[0].Sequence;
        return offset > 0 && offset < Items.Count && Items[(int)offset] == row && row.Continues(Items[(int)offset - 1]);
    }

    internal static JsonObject SnapshotIdentity(JsonNode person) => new()
    {
        ["account"] = person.Str("account"), ["entry"] = person.Str("id"), ["device"] = person.Str("device"),
        ["name"] = person.Str("name"), ["label"] = IdentityDirectory.PrivateLabel(person), ["avatar"] = person.Str("avatar"),
        ["fingerprint"] = person.Str("fingerprint"), ["trust"] = person.Str("trust"), ["platform"] = person.Str("platform")
    };

    internal bool Edit(string value, string audience)
    {
        string text = DesktopText.WireText(value);
        Rejected = !DesktopText.FitsDraft(text);
        if (Rejected) return false;
        if (Draft.Length == 0 || text.Length == 0) DraftAudience = text.Length == 0 ? "" : audience;
        Draft = text;
        return true;
    }
    internal void RejectEdit() => Rejected = true;
    internal Message? Begin(JsonNode snapshot)
    {
        if (!CanSend || snapshot.Str("text") != Draft || snapshot.Str("entry") == "") return null;
        Pending = Append(snapshot, Delivery.Pending);
        Edit("", "");
        return Pending;
    }
    internal bool Finish(Message row, bool success)
    {
        if (Pending != row) return false;
        row.Status = success ? Delivery.Sent : Delivery.Failed;
        Pending = null;
        return true;
    }
    internal bool CanRestore(Message row, string entry) =>
        Draft.Length == 0 && row.Status == Delivery.Failed && entry.Length > 0 &&
        row.Snapshot.Str("entry") == entry && row.FileID == "" && Items.Contains(row) && DesktopText.CanSend(row.Snapshot.Str("text"));
    internal bool Restore(Message row, string entry)
    {
        return CanRestore(row, entry) && Edit(row.Snapshot.Str("text"), row.Snapshot.Str("hash"));
    }
    internal Message? Receive(JsonNode snapshot)
    {
        bool own = snapshot.Bool("self");
        // Outgoing text already occupies its optimistic slot. The command
        // reply, never a later room event, settles that exact message.
        if (own && snapshot["file"] == null) return null;
        string id = (snapshot["file"]).Str("id");
        if (id != "" && attachments.ContainsKey(id)) return null;
        return Append(snapshot, own ? Delivery.Sent : Delivery.Incoming);
    }
    private Message Append(JsonNode snapshot, Delivery delivery)
    {
        if (Items.Count == Capacity)
        {
            var oldest = Items[0];
            if (!oldest.Own && oldest.Sequence > lastRead) Unread--;
            // Upload ownership lasts until the worker stops, even if 1,000
            // new messages have pushed its card out of the visible transcript.
            if (!oldest.Cleared && oldest.FileID != "" && !(oldest.Own && oldest.File.Bool("running")))
                attachments.Remove(oldest.FileID);
            Items.RemoveAt(0);
            Trimmed = true;
        }
        var row = new Message(snapshot, delivery, ++sequence);
        if (row.FileID != "") attachments.Add(row.FileID, row);
        if (!row.Own) Unread++;
        Items.Add(row);
        return row;
    }
    internal void MarkRead(Message latest)
    {
        if (Items.Count == 0 || latest != Items[^1]) return;
        lastRead = latest.Sequence;
        Unread = 0;
    }
    internal Message? UpdateFile(JsonNode update)
    {
        if (!attachments.TryGetValue(update.Str("id"), out var row) || row.Cleared ||
            row.Snapshot.Str("entry") != update.Str("entry") || row.File.Num("epoch") != update.Num("epoch") ||
            row.File.Num("revision") > update.Num("revision")) return null;
        row.File = update;
        if (!update.Bool("running") && Items.Count > 0 && row.Sequence < Items[0].Sequence)
            attachments.Remove(row.FileID);
        return row;
    }
    internal void ClearAttachments()
    {
        foreach (var row in attachments.Values) row.Cleared = true;
        attachments.Clear();
    }
    internal void Clear()
    {
        ClearAttachments();
        Pending = null;
        Trimmed = false;
        Unread = 0;
        sequence = lastRead = 0;
        Edit("", "");
        Items.Clear();
    }
}
