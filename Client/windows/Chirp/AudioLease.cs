using System.Text.Json.Nodes;
using Concentus;

namespace Chirp;

// Only immutable projections cross from the pipe reader to the UI. In
// particular, no dispatcher-owned microphone choice is read on that thread.
internal sealed class AudioLease
{
    internal sealed record Member(string Id, string Account, string Device, string Fingerprint, string Alias, long Track)
    {
        internal bool SameIdentity(Member other) => Id == other.Id && Account == other.Account && Device == other.Device &&
            Fingerprint == other.Fingerprint && Alias == other.Alias;
        internal bool Identified => Account != "" && Device != "" && Fingerprint != "" && Alias != "";
    }

    internal readonly JsonNode View;
    internal readonly string Entry, Group, Previous, Room, Session, Scope, Hash;
    internal readonly long Revision, Generation, Sampled, Roster, Send, Receive, Grace;
    internal readonly Dictionary<string, Member> Members = new();
    internal readonly Dictionary<string, long> PriorLimits = new();

    internal AudioLease(JsonNode view)
    {
        View = view;
        Entry = view.Str("entry");
        Group = view.Str("group");
        Previous = view.Str("previousGroup");
        Room = view.Str("room");
        Session = view["security"].Str("session");
        Roster = view["security"].Num("rosterRevision");
        Scope = view.Str("scope");
        Hash = view.Str("rosterHash");
        Revision = view.Num("leaseRevision");
        Generation = view.Num("deliveryGeneration");
        Sampled = view.Num("sampledAt");
        if (Generation <= 0 || Revision <= 0 || Scope == "" || Hash == "" ||
            !RoomSecurity.Active(view) || view.Bool("interrupted")) return;

        long cap = Math.Min(view.Num("authorizationDeadline"), view.Num("roundDeadline"));
        if (view.Bool("ready")) cap = Math.Min(cap, view.Num("deadline"));
        if (view.Bool("listening"))
        {
            Receive = Math.Min(view.Num("playbackDeadline"), cap);
            if (Previous != "" && Previous != Group) Grace = Math.Min(view.Num("previousPlaybackDeadline"), cap);
        }
        foreach (var p in view.Rows("peers"))
        {
            var member = new Member(p.Str("id"), p.Str("account"), p.Str("device"), p.Str("fingerprint"),
                p.Str("alias"), p.Num("trackGeneration"));
            Members.Add(member.Id, member);
            if (p.Bool("self"))
            {
                if (view.Bool("ready") && view.Bool("mediaReady") && view.Bool("canPrepareMic") &&
                    !view.Bool("exhausted") && view["muted"] != null && !view.Bool("muted") && p.Bool("mic"))
                    Send = cap;
            }
            else if (member.Identified && member.Track > 0 && Grace > 0)
                PriorLimits[member.Id] = Math.Min(Grace, p.Num("previousPlaybackDeadline"));
        }
        if (Members.Values.Any(m => !m.Identified)) Send = 0;
    }

    internal bool SameRoster(AudioLease old) =>
        Scope != "" && Scope == old.Scope && Session == old.Session && Roster == old.Roster &&
        Hash != "" && Hash == old.Hash && Members.Count > 0 &&
        Members.Count == old.Members.Count &&
        Members.Values.Zip(old.Members.Values).All(pair => pair.First.Identified && pair.First.SameIdentity(pair.Second));

    internal bool Addition(AudioLease old) => Members.Count > old.Members.Count && Roster > old.Roster &&
        old.Members.Values.All(m => m.Identified && Members.TryGetValue(m.Id, out var added) && m.SameIdentity(added));

    internal bool Adjacent(AudioLease old) => Generation == old.Generation + 1 && Previous == old.Group && Group != old.Group;

    internal bool Continuous(AudioLease old) => SameRoster(old) &&
        (Generation == old.Generation && Group == old.Group || Adjacent(old) && View.Bool("continuous"));
}

internal sealed partial class AudioService
{
    private AudioLease? installed;
    private long captureEpoch, suspendedRevision = -1;
    private bool suspended;
    private readonly Dictionary<string, PacketOrder> order = new();
    private Dictionary<string, long> previousLimits = new();

    internal void BeforeDispatch(string kind, JsonNode? value)
    {
        switch (kind)
        {
            case "room": Renew(value); break;
            case "left": EndEntry(value.Str("entry")); break;
            case "session" when (value?["me"] == null):
            case "stopped":
                lock (sync) EndEntry(entry);
                break;
        }
    }

    internal long CaptureEpoch { get { lock (sync) return captureEpoch; } }
    internal JsonNode? Latest(JsonNode? view)
    {
        lock (sync) return installed is { } current && current.Entry == view.Str("entry") &&
            current.Room == view.Str("room") ? current.View : view;
    }

    // ReadAsync calls this before posting the snapshot. It can advance an
    // existing recorder, never authorize the first open or start a device.
    internal bool Renew(JsonNode? view, bool dispatched = false)
    {
        if (view == null) return false;
        var next = new AudioLease(view);
        lock (sync)
        {
            var old = installed;
            if (suspended || next.Revision <= suspendedRevision) return false;
            if (old?.View == view) return true;
            if (entry == "" || entry != next.Entry || next.Sampled > mixer.Time ||
                old != null && (next.Room != old.Room || next.Revision < old.Revision ||
                next.Generation < old.Generation || next.Sampled < old.Sampled ||
                dispatched && next.Revision == old.Revision && next.Sampled == old.Sampled ||
                next.Generation == old.Generation && old.Group != "" && next.Group != "" && old.Group != next.Group ||
                next.Generation > old.Generation && next.Revision <= old.Revision)) return false;
            if (old != null && (old.Session != "" && next.Session != old.Session ||
                old.Scope != "" && next.Scope != "" && next.Scope != old.Scope))
            {
                EndEntry(entry);
                return false;
            }
            long now = mixer.Time;
            bool continuous = old != null && next.Continuous(old);
            // A forced mute can arrive and be superseded before the UI runs.
            // Retire its pending unmute even when the next grant is already here.
            if (view.Bool("interrupted") || old != null && !old.View.Bool("muted") && view.Bool("muted") ||
                view.Bool("mediaReady") && !view.Bool("canPrepareMic") && !view.Bool("exhausted"))
                captureEpoch++;
            InstallReception(next, old, continuous, now);
            if (input != null && !testing && !inputFaulted && captureGroup != "" && captureGroup == group && old != null)
            {
                bool keep = (next.Generation == old.Generation || next.Adjacent(old)) &&
                    CaptureTransition.CanKeep(group, next.Group, next.Previous,
                        Math.Max(lease, Math.Max(old.Receive, old.Grace)),
                        Math.Max(next.Send, Math.Max(next.Receive, next.Grace)), now);
                bool carry = keep && continuous && lease > now && next.Send > now &&
                    CanCarryCapture();
                if (!carry && (lease != 0 || encoder != null)) DiscardCapture();
                captureGroup = keep ? next.Group : "";
                if (carry && group != next.Group) groupAfterQpc = CaptureTime;
                lease = carry ? next.Send : 0;
            }
            else lease = 0;
            group = next.Group;
            installed = next;
            return true;
        }
    }

    // Only the UI, after its foreground, device, RPC and intent checks. A
    // delayed RPC cannot grant a recorder from a retired local generation.
    internal bool ConfirmCapture(long epoch, JsonNode? view)
    {
        lock (sync)
        {
            if (epoch != captureEpoch || suspended || inputFaulted || testing ||
                installed is not { } current || view != current.View || current.Send <= Now) return false;
            if (input != null && captureGroup == group && (lease <= Now || encoder == null))
            {
                ResetCaptureProcessors(false);
                captureAfterQpc = groupAfterQpc = CaptureTime;
            }
            lease = current.Send;
            return true;
        }
    }

    internal bool Permitted(string identity, string id)
    {
        lock (sync) return identity != "" && identity == entry && id != "" && id == group && Now < lease;
    }
    internal bool CanPlay(string identity, string id)
    {
        lock (sync) return identity != "" && identity == entry && id != "" && id == group &&
            installed is { } current && mixer.Time < current.Receive;
    }

    internal void RevokeCapture() => StopCapture(revoke: true);
    internal void PauseCapture() => StopCapture(reportFailure: true);

    private void Invalidate()
    {
        captureEpoch++;
        lease = 0;
        captureGroup = group = "";
        installed = null;
        if (!testing) DiscardCapture();
        ClearReception();
        mixer.Clear();
    }

    internal void BeginEntry(string identity)
    {
        lock (sync)
        {
            Invalidate();
            if (entry != identity) mixer.ResetVolumes();
            entry = identity;
            suspendedRevision = -1;
            suspended = false;
        }
    }

    internal void EndEntry(string identity)
    {
        lock (sync)
        {
            if (identity == "" || identity != entry) return;
            Invalidate();
            entry = "";
        }
    }

    internal void Suspend()
    {
        lock (sync)
        {
            suspended = true;
            suspendedRevision = installed?.Revision ?? suspendedRevision;
            Invalidate();
        }
    }

    internal void Resume() { lock (sync) suspended = false; }

    private void ClearReception()
    {
        mixer.ClearRemote();
        foreach (var decoder in decoders.Values) decoder.Dispose();
        decoders.Clear();
        order.Clear();
        previousLimits = new();
    }

    private void InstallReception(AudioLease next, AudioLease? old, bool continuous, long now)
    {
        var retained = new HashSet<string>();
        var limits = new Dictionary<string, long>();
        if (old != null && next.Members.TryGetValue(entry, out var self) && self.Identified &&
            old.Members.GetValueOrDefault(entry) == self)
        {
            bool changed = next.Group != old.Group;
            bool predecessor = changed && next.Adjacent(old) && (continuous || next.SameRoster(old) || next.Addition(old));
            foreach (var (peer, member) in next.Members)
            {
                if (peer == entry || !member.Identified || member.Track <= 0 || old.Members.GetValueOrDefault(peer) != member)
                    continue;
                long limit = Math.Min(next.PriorLimits.GetValueOrDefault(peer),
                    predecessor ? old.Receive :
                    !changed && continuous && next.Previous == old.Previous ? previousLimits.GetValueOrDefault(peer) : 0);
                if (limit > now) limits[peer] = limit;
                if (continuous && old.Receive > now && next.Receive > now && (!changed || limit > now))
                    retained.Add(peer);
            }
        }
        previousLimits = limits;
        mixer.Install(next.Group, next.Receive, next.Previous, limits, retained);
        mixer.RetainPeers(next.View.Rows("peers").Select(p => p.Str("id")).ToHashSet());
        foreach (var peer in decoders.Keys.Where(p => !retained.Contains(p)).ToArray())
        {
            decoders.Remove(peer, out var decoder);
            decoder!.Dispose();
            order.Remove(peer);
        }
    }

    private readonly record struct PacketOrder(string Source, ushort Sequence, uint Timestamp)
    {
        // DTX may advance the timestamp by many samples with no sequence gap.
        internal bool Follows(PacketOrder last, string current) =>
            !(last.Source == current && Source != current) &&
            unchecked((short)(Sequence - last.Sequence)) > 0 && unchecked((int)(Timestamp - last.Timestamp)) > 0;
    }

    internal bool Play(JsonNode value, byte[] packet)
    {
        string source = value.Str("group"), peer = value.Str("peer");
        if (packet.Length is < 1 or > 1275 || source == "" ||
            value["rtpSequence"] == null || value.Num("rtpSequence") is < 0 or > ushort.MaxValue ||
            value["rtpTimestamp"] == null || value.Num("rtpTimestamp") is < 0 or > uint.MaxValue) return false;
        var position = new PacketOrder(source, (ushort)value.Num("rtpSequence"), (uint)value.Num("rtpTimestamp"));
        lock (sync)
        {
            if (suspended || !Listen || installed is not { } current || entry == "" || entry != value.Str("entry") ||
                group == "" || group != value.Str("deliveryGroup") || current.Generation != value.Num("deliveryGeneration") ||
                current.Revision != value.Num("leaseRevision") || peer == entry ||
                !current.Members.TryGetValue(peer, out var member) || !member.Identified || member.Track <= 0 ||
                member.Track != value.Num("trackGeneration") ||
                order.TryGetValue(peer, out var last) && !position.Follows(last, group)) return false;
            long limit = source == group ? current.Receive :
                source == current.Previous ? previousLimits.GetValueOrDefault(peer) : 0;
            long deadline = Math.Min(limit, value.Num("deadline"));
            if (mixer.Time >= deadline) return false;
            prepareOutput();
            if (mixer.Time >= deadline) return false;
            if (!decoders.TryGetValue(peer, out var decoder)) decoders[peer] = decoder = OpusCodecFactory.CreateDecoder(48000, 1);
            var pcm = DecodePacket(decoder, packet);
            if (pcm.Length == 0) return false;
            order[peer] = position;
            mixer.Add(peer, pcm, deadline, source);
            return true;
        }
    }
}
