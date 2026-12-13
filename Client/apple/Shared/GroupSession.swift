import ChirpMLS
import CryptoKit
import Foundation

/// The event stream owns membership and cutover. A request can suspend at any
/// step, so a removal invalidates keys synchronously, before waiting for I/O.
@MainActor final class GroupSession {
    private final class Candidate {
        let id: String
        let session: Data
        let revision: UInt64
        let kind: GroupSnapshot.Kind
        let base: String
        let target: [RoomMember]
        var entries: [Data] { target.map(\.entry) }
        var deadline: ContinuousClock.Instant?
        var accepting: Bool { acceptAttempts > 0 }
        var worker: Task<Void, Never>?
        var dirty = false
        var newLinks = Set<Data>()
        var incoming = [Data: (flight: Int, data: Data)]()
        var acceptAttempts = 0
        var offer: (offer: Data, package: Data)?
        var offered = false
        var consent: Data?
        var accepted = false
        var consented = false
        var built: (welcome: Data, hash: Data, ready: Data)?
        var published = false
        var ready = false
        var tags: Data?
        init(_ snapshot: GroupSnapshot, kind: GroupSnapshot.Kind) {
            id = snapshot.candidate
            session = snapshot.session
            revision = snapshot.revision
            self.kind = kind
            base = snapshot.active
            target = snapshot.target
        }

        private func matches(_ rows: [RoomMember]) -> Bool {
            rows.count == target.count && zip(rows, target).allSatisfy { $0.sameDevice(as: $1) }
        }

        func preparing(in state: GroupSnapshot) -> Bool {
            session == state.session && revision == state.revision && kind == state.kind &&
                base == state.active && matches(state.target) && (!accepting || state.verifyReady)
        }

        var applicant: Data? { target.first { !$0.admitted }?.entry }

        func committing(in state: GroupSnapshot, local: Data, active: String?, current: [Data]) -> Bool {
            guard accepting, tags != nil, id == state.active, built?.hash == state.hash,
                  session == state.session, base == (active ?? ""), matches(state.members) else { return false }
            switch kind {
            case .first: return current.isEmpty && revision < UInt64.max && state.revision == revision + 1
            case .rebuild: return current.isEmpty && state.revision == revision
            case .rotate: return state.revision == revision && current == entries
            case .add:
                guard revision < .max, state.revision == revision + 1, let applicant else { return false }
                if local == applicant { return base.isEmpty && current.isEmpty }
                return !base.isEmpty && current == target.filter(\.admitted).map(\.entry)
            }
        }
    }
    private struct Link {
        let bundle: DeviceBundle
        var outbound: (Int, Data)?
        var received = [Int: Data]()
        // Local completion can precede delivery of the third flight.
        // A fresh link survives cancellation only after a committed round.
        var established = false
    }
    let api: APIClient
    let admission: RoomAdmission
    private(set) var core: MLSClient
    private(set) var media: NativeVoice?
    private let local: LocalDevice
    private let own: TrustedDevice
    private var ownID: Data { own.id }
    private var trust: RoomTrust
    private var trusted: [Data: VerifiedFriend] { trust.verified }
    private var authDeadline: ContinuousClock.Instant { trust.expires }
    private var senders = [Data: WaitingReports]()
    private var pendingSaves = [Data: Data]() // peer entry → exchange awaiting a verified save
    private var withdrawn = Set<Data>()
    private var snapshot: GroupSnapshot?
    private var candidate: Candidate?
    private var pinned = [Data: DeviceBundle]()
    private var abandoned = Set<String>()
    private var decisions = Set<SHA256.Digest>()
    private var links = [Data: Link]()
    // Discard and remove run in the same order as preparation. A late native
    // completion can never install a link after its cancellation has drained.
    private let preparation = DispatchQueue(label: "cn.youzifeile.chirp.group-preparation", qos: .userInitiated)
    private(set) var retryingRequest: Data?
    private var stream: Task<Void, Never>?
    private var heartbeat: Task<Void, Never>?
    private var renewal: Task<Void, Never>?
    private var expiry: Task<Void, Never>?
    // A permanent denial or a state read can overtake the ordered room stream.
    // No candidate work can cross this barrier.
    private var awaitingRemoval: Set<Data>?
    private(set) var awaitingSwitch = false
    private var permitDenied = false
    private(set) var stopped = false
    private(set) var active: String?
    // Remember just the identifier. A delayed duplicate from the previous
    // round has no chat grace and must never advance the new receive chain.
    private var retiredChatRound: String?
    private(set) var confirmation: Data?
    private(set) var entries = [Data]()
    private(set) var hardDeadline: ContinuousClock.Instant?
    private(set) var lease: ContinuousClock.Instant?
    private var rotation: RoomRotation?
    private(set) var graceUntil: ContinuousClock.Instant = .now
    var stagedRound: String? { candidate?.built == nil ? nil : candidate?.id }
    // The isolated room test timestamps these boundaries on each endpoint.
    // Never pass request contents, identities or round material to the probe.
    #if DEBUG
    var measureStage: ((String) -> Void)?
    #endif
    private func measured(_ stage: String) {
        #if DEBUG
        measureStage?(stage)
        #endif
    }
    var changed: () throws -> Void = {}
    var localAudio: () -> RoomAudioStatus? = { nil }
    private var reports = [String: (status: RoomAudioStatus, expires: ContinuousClock.Instant)]()
    var memberAudio: [String: RoomAudioStatus]? {
        guard permitted else { return nil }
        let now = ContinuousClock.now
        return reports.compactMapValues { $0.expires > now ? $0.status : nil }
    }
    var failed: (Error) -> Void = { _ in }
    var received: (RoomMember, Bool, Data) throws -> Void = { _, _, _ in }

    init(api: APIClient, admission: RoomAdmission, local: LocalDevice, trust: RoomTrust) throws {
        self.api = api
        self.admission = admission
        self.local = local
        self.trust = trust
        core = try MLSClient(sid: api.site.sid, origin: api.site.origin)
        own = try TrustedDevice(local.bundle, core.verify(local.bundle))
        try trust.validate(site: api.site, own: own)
    }

    isolated deinit { stop() }

    var members: [RoomMember] { snapshot?.members ?? [] }
    // A local deadline or a pending roster change can temporarily hide a
    // request. Keep its notification preferences until the ordered removal.
    var reservationIDs: Set<Data> {
        Set(snapshot?.reservations.map(\.entry) ?? []).subtracting(withdrawn)
    }
    var requests: [WaitingRequest] {
        guard awaitingRemoval == nil else { return [] }
        let now = ContinuousClock.now
        return snapshot?.requests.filter { !withdrawn.contains($0.id) && $0.expires > now } ?? []
    }
    var verificationPeers: [RoomMember] {
        requests.flatMap { request in
            request.pairs.filter(\.needsVerification).map { request.id == admission.entry ? $0.member : request.applicant }
        }
    }
    var verificationTargets: [RoomVerification] {
        guard let snapshot else { return [] }
        return verificationPeers.compactMap { member in
            guard let peer = trust.authorized(member) else { return nil }
            return RoomVerification(session: snapshot.session, revision: snapshot.revision, localEntry: admission.entry,
                                    peerEntry: member.entry, peer: peer)
        }
    }

    // One end may have saved this device earlier. Before releasing our tag,
    // retire that positive answer for this request. A failed save or an
    // unrelated sync must not let it combine with the other end's new answer.
    func requireSave(_ target: RoomVerification, exchange: Data) async throws {
        guard verificationTargets.contains(target),
              let sender = senders[target.peerEntry] ?? senders[admission.entry] else {
            throw ClientFailure(.groupStateChanged)
        }
        pendingSaves[target.peerEntry] = exchange
        try updateReports(retry: true)
        try checkAdditionTrust()
        try await sender.requireMissing(target.peerEntry)
        guard verificationTargets.contains(target), pendingSaves[target.peerEntry] == exchange else {
            throw ClientFailure(.groupStateChanged)
        }
    }

    func saved(_ target: RoomVerification, exchange: Data) throws {
        guard verificationTargets.contains(target), pendingSaves[target.peerEntry] == exchange,
              trusted[target.peer.id]?.peer.device == target.peer else { throw ClientFailure(.groupStateChanged) }
        pendingSaves[target.peerEntry] = nil
        try updateReports()
    }

    var awaitingVerification: Bool {
        requests.contains { $0.id == admission.entry && $0.status == .verification }
    }
    func identity(for member: RoomMember) -> RoomIdentity {
        if member.entry == admission.entry { return .own }
        guard activeMembers.contains(member) else {
            return .pending(account: member.account, needsVerification: verificationPeers.contains(member))
        }
        return member.identity(localEntry: admission.entry, confirmed: true, trusted: trusted)
    }

    private func trusts(_ member: RoomMember) -> Bool {
        if member.entry == admission.entry { return member.device == ownID && member.account == own.account }
        guard let peer = member.friend(in: trusted) else { return false }
        return pinned[member.entry].map { $0 == peer.bundle } ?? true
    }

    // A request never changes the authorized audience. Every formal entry
    // must still match the exact roster verified and installed locally.
    private var matchesActiveRoster: Bool {
        guard let active, snapshot?.active == active, awaitingRemoval == nil,
              entries == members.map(\.entry), entries.contains(admission.entry) else { return false }
        return members.allSatisfy { trusts($0) && ($0.entry == admission.entry || pinned[$0.entry] != nil) }
    }
    var activeMembers: [RoomMember] { matchesActiveRoster ? members : [] }
    var audience: RoomAudience? {
        guard let snapshot, matchesActiveRoster else { return nil }
        return RoomAudience(sid: api.site.sid, session: snapshot.session, members: activeMembers)
    }
    private var authorizedMediaRound: Bool {
        guard !stopped, api.isOpen, media?.hasFailed == false, matchesActiveRoster, let hardDeadline else { return false }
        return ContinuousClock.now < min(hardDeadline, authDeadline)
    }
    var permitted: Bool {
        guard let lease else { return false }
        return authorizedMediaRound && lease > .now
    }
    var canPrepareMicrophone: Bool {
        permitted || (waitingForMediaPermit && (!awaitingSwitch || candidate?.accepting == true) && authorizedMediaRound)
    }
    var waitingForMediaPermit: Bool { active != nil && lease == nil && !permitDenied }
    var rotationStatus: RoomRotationStatus {
        guard !stopped, awaitingRemoval == nil, !awaitingSwitch, let snapshot else { return .unavailable }
        if active == nil { return awaitingVerification ? .verifying : .establishing }
        guard permitted, let rotation else { return .unavailable }
        return rotation.status(at: .now, candidate: snapshot.candidate, kind: snapshot.kind,
                               verifyReady: snapshot.verifyReady, members: members.count)
    }

    // Only a verified same-roster rotation can keep the previous schedule
    // during a permit gap. It never grants permission to send.
    var switchingKeys: Bool {
        waitingForMediaPermit && authorizedMediaRound && rotation?.remainingSeconds(at: .now, members: members.count) != nil
    }

    var rotationDisplay: RoomRotationStatus {
        let status = rotationStatus
        guard status == .unavailable, let rotation else { return status }
        if switchingKeys { return .updating(rotation, seconds: nil) }
        // Either stream can announce preparation first.
        guard permitted, rotation.isSameRosterRotation(with: snapshot?.kind),
              let seconds = rotation.remainingSeconds(at: .now, members: members.count) else { return status }
        return .updating(rotation, seconds: seconds)
    }

    func updateTrust(_ next: RoomTrust) {
        guard !stopped else { return }
        do {
            try checkDeadlines()
            try next.validate(site: api.site, own: own)
            trust = next
            try requireFormalTrust()
            if media != nil { try core.authorize(until: authDeadline) }
            if let lease { self.lease = min(lease, authDeadline) }
            graceUntil = min(graceUntil, authDeadline)
            try updateReports()
            try checkAdditionTrust()
            armExpiry()
            try changed()
            schedule()
        } catch { fail(error) }
    }

    private func requireFormalTrust() throws {
        guard members.contains(where: { $0.entry == admission.entry }) else { return }
        for member in members where awaitingRemoval?.contains(member.entry) != true {
            guard trusts(member) else { throw ClientFailure(.identityChanged) }
        }
    }

    private func updateReports(retry: Bool = false) throws {
        guard let snapshot, !stopped else { return }
        let visible = requests
        if !pendingSaves.isEmpty {
            let peers = snapshot.reservations.contains { $0.entry == admission.entry } ? snapshot.members : snapshot.reservations
            pendingSaves = pendingSaves.filter { entry, _ in
                !withdrawn.contains(entry) && peers.contains { $0.entry == entry }
            }
        }
        let saving = Set(pendingSaves.keys)
        for (entry, sender) in senders {
            if sender.session != snapshot.session || sender.revision != snapshot.revision ||
                !snapshot.requests.contains(where: { $0.id == entry }) || withdrawn.contains(entry) {
                sender.cancel()
                senders[entry] = nil
            } else if !visible.contains(where: { $0.id == entry }) {
                // A local timeout or pending removal can hide a request until
                // the next ordered state. Preserve its sequence numbers.
                sender.cancel()
            }
        }
        for request in visible where !request.pairs.isEmpty {
            let sender = senders[request.id] ?? WaitingReports(snapshot)
            senders[request.id] = sender
            try sender.update(request, api: api, admission: admission, trust: trust,
                              pendingSaves: saving, retryPending: retry) { [weak self] in
                self?.fail($0)
            }
        }
    }

    func start() {
        guard stream == nil, !stopped else { return }
        // An admin reply or verified revocation may arrive before /room/events.
        // It can withdraw entries immediately, never authorize a replacement.
        api.onMemberRemoval = { [weak self] matches in
            guard let self, !stopped else { return }
            let removed = Set(members.filter(matches).map(\.entry))
            let cancelled = Set((snapshot?.reservations ?? []).filter(matches).map(\.entry))
            if removed.contains(admission.entry) || cancelled.contains(admission.entry) {
                fail(ClientFailure(.groupStateChanged))
                return
            }
            withdrawn.formUnion(cancelled)
            if !removed.isEmpty { invalidateRoster(removing: removed) }
            else if !cancelled.isEmpty {
                do {
                    try updateReports()
                    try checkAdditionTrust()
                    armExpiry()
                    try changed()
                } catch { fail(error) }
            }
        }
        armExpiry()
        // The stream and heartbeat can outlive the last owner of this session.
        // Only hold the session while handling a result, never while waiting.
        let fields = admission.fields
        stream = Task { [weak self, api] in
            do {
                let (status, value) = try await api.request("/room/events", .map(fields), onStreamEnd: { [weak self] error in
                    self?.fail(error ?? ClientFailure(.groupUnavailable))
                }, onEvent: { [weak self] event in
                    guard let self, !stopped else { return }
                    do { try receive(event) } catch { fail(error); throw error }
                })
                throw status == 200 ? ClientFailure(.groupUnavailable) : api.failure(status, value)
            } catch { self?.fail(error) }
        }
        heartbeat = Task { [weak self, api] in
            do {
                while self?.stopped == false {
                    let wake = ContinuousClock.now + .seconds(2)
                    try await api.post("/room/heartbeat", fields)
                    try await Task.sleep(until: wake, clock: .continuous)
                    // A missing peer stream may have opened after a rejected
                    // first flight. Retry that exact ciphertext, never re-key it.
                    try self?.updateReports(retry: true)
                    self?.schedule()
                }
            } catch { self?.fail(error) }
        }
    }

    // Revoke locally now. Keep the inert subscription until the exact leave
    // transaction answers so disconnect cleanup does not race our own request.
    func withdraw() -> Task<ReleasedPlace, Error> {
        let subscription = stream
        stream = nil
        stop()
        return Task { [api, admission] in
            defer { subscription?.cancel() }
            return try await api.leaveRoom(admission)
        }
    }

    func stop() {
        guard !stopped else { return }
        stopped = true
        // leaveRoom revokes this admission's voice synchronously, before
        // releasing the room. Invalidate callbacks before cancelling workers.
        core.leaveRoom()
        media = nil
        stream?.cancel()
        stream = nil
        heartbeat?.cancel()
        heartbeat = nil
        senders.values.forEach { $0.cancel() }
        senders.removeAll()
        pendingSaves.removeAll()
        candidate?.worker?.cancel()
        expiry?.cancel()
        revoke()
        candidate = nil
        snapshot = nil
        links.removeAll()
        decisions.removeAll()
        retryingRequest = nil
        pinned.removeAll()
    }
    private func fail(_ error: Error) {
        guard !stopped else { return }
        stop()
        failed(error)
    }

    private var keyDeadline: ContinuousClock.Instant? {
        [lease, hardDeadline].compactMap { $0 }.min()
    }

    private func checkDeadlines() throws {
        let now = ContinuousClock.now
        guard api.isOpen, media?.hasFailed != true else { throw ClientFailure(.groupUnavailable) }
        guard authDeadline > now else { throw ClientFailure(.authorizationStale) }
        if let keyDeadline, keyDeadline <= now { throw ClientFailure(.groupLeaseExpired) }
        if let c = candidate, let deadline = c.deadline, deadline <= now {
            guard !c.accepting else { throw ClientFailure(.groupStateChanged) }
            try cancelPreparation(c)
        }
    }

    // A heartbeat or permit request can itself be waiting on the network.
    // Only authorization and key limits end the room. Request and audio
    // indicators can expire independently while the connection stays live.
    private func armExpiry() {
        expiry?.cancel()
        let hard = [authDeadline, keyDeadline, candidate?.deadline].compactMap { $0 }.min() ?? authDeadline
        let deadline = min(hard, reports.values.map(\.expires).min() ?? hard, requests.map(\.expires).min() ?? hard)
        expiry = Task { [weak self] in
            do { try await Task.sleep(until: deadline, clock: .continuous) } catch { return }
            guard !Task.isCancelled, let self else { return }
            do {
                try checkDeadlines()
                // An indicator can expire before the next permit arrives.
                // Never move a media or authorization deadline when it does.
                reports = reports.filter { $0.value.expires > .now }
                expiry = nil
                try updateReports()
                armExpiry()
                try changed()
            } catch { fail(error) }
        }
    }

    private func receive(_ event: CBOR) throws {
        try checkDeadlines()
        switch try event.field("kind").string {
        case "state":
            try apply(GroupSnapshot(event.field("state")))
        case "switch":
            let receivedAt = ContinuousClock.now
            let digest = SHA256.hash(data: event.data)
            guard !decisions.contains(digest) else { return }
            guard let snapshot else { throw MLSError.rejected }
            try apply(GroupSnapshot(switchEvent: event, after: snapshot), receivedAt: receivedAt)
            decisions.insert(digest)
        case "pair":
            guard try event.field("session").blob == snapshot?.session else { throw MLSError.rejected }
            let round = try event.field("round").string
            _ = try Data(hex: round, count: 32)
            guard let c = candidate, c.id == round else { return }
            do { try queuePair(event, for: c) }
            catch {
                guard c.kind == .add, !c.accepting else { throw error }
                try cancelPreparation(c)
            }
        case "chat":
            if awaitingRemoval != nil || permitDenied { return }
            let round = try event.field("round").string
            if round == retiredChatRound { return }
            let entry = try Data(hex: event.field("from").string, count: 32)
            guard matchesActiveRoster, round == active, let peer = activeMembers.first(where: { $0.entry == entry }),
                  entry != admission.entry, hardDeadline.map({ $0 > .now }) == true else { throw MLSError.rejected }
            // A message may follow the switch before the first permit reply.
            // Authenticate in stream order even when local transmission is gated.
            var opened = try core.openChat(event.field("data").blob, from: entry)
            // The decoded key is a slice. Clear the containing Swift buffer after delivery too.
            defer { if opened.file { opened.body.resetBytes(in: opened.body.indices) } }
            try received(peer, opened.file, opened.body)
        default: throw MLSError.invalid
        }
        schedule()
    }

    private func queuePair(_ event: CBOR, for c: Candidate) throws {
        let entry = try Data(hex: event.field("from").string, count: 32)
        let n = try event.field("flight").number
        let data = try event.field("data").blob
        guard entry != admission.entry, let peer = c.target.first(where: { $0.entry == entry }),
              (1...3).contains(n), !data.isEmpty, data.count <= 4096, trusts(peer),
              (n == 2) == ownID.lexicographicallyPrecedes(peer.device) else { throw MLSError.invalid }
        let flight = Int(n)
        if let old = links[entry]?.received[flight] {
            guard old == data else { throw MLSError.rejected }
        } else if let old = c.incoming[entry] {
            guard old.flight == flight, old.data == data else { throw MLSError.rejected }
        } else {
            guard !c.accepting, links[entry]?.established != true,
                  (flight == 1) == (links[entry] == nil) else { throw MLSError.rejected }
            c.incoming[entry] = (flight, data)
        }
    }

    private func trustsTarget(_ c: Candidate) -> Bool {
        c.target.allSatisfy { trusts($0) && !withdrawn.contains($0.entry) && pendingSaves[$0.entry] == nil }
    }

    private func checkAdditionTrust() throws {
        if let c = candidate, c.kind == .add, !trustsTarget(c) {
            try cancelPreparation(c)
        }
    }

    private func abandon(_ c: Candidate) throws {
        guard candidate === c else { return }
        c.worker?.cancel()
        abandoned.insert(c.id)
        candidate = nil
        for entry in c.newLinks { links[entry] = nil }
        guard c.deadline != nil else { return }
        let id = try Data(hex: c.id, count: 32), tentative = c.newLinks
        preparation.async { [weak self, core] in
            do {
                do { try core.discardCandidate(id) }
                catch MLSError.rejected {} // Expired, removed or already discarded by a failed preparation.
                // Even local completion does not prove delivery of flight three.
                for entry in tentative { try core.removePeer(entry) }
                #if DEBUG
                Task { @MainActor [weak self] in self?.measured("discarded") }
                #endif
            } catch {
                Task { @MainActor [weak self] in
                    if self?.core === core { self?.fail(error) }
                }
            }
        }
    }

    // Rapid successive additions can exhaust the stream's preparation budget.
    // Go rejects BUSY before applying the operation. Let tokens refill without
    // blocking renewals, then retry the identical bytes if this round still owns
    // the request. Never replay an ambiguous transport failure this way.
    private static func retryBusy<T: Sendable>(whileCurrent: () throws -> Bool,
                                              send: () async throws -> T) async throws -> T {
        do { return try await send() }
        catch let error as ClientFailure where error == ClientFailure(.tunnelBusy, httpStatus: 429) {
            guard try whileCurrent() else { throw error }
            // The group stream refills at 32 operations/s. Leave room for
            // a permit and the next handshake instead of polling for a token.
            try await Task.sleep(for: .milliseconds(250))
            guard try whileCurrent() else { throw error }
            return try await send()
        }
    }

    // Only Go schedules another attempt, with a fresh ID and a bounded budget.
    // An abort is scoped to that ID. If our accept could have won, a read can
    // force departure but can never substitute for the ordered decision.
    private func cancelPreparation(_ c: Candidate) throws {
        guard candidate === c else { return }
        guard !awaitingSwitch else { throw ClientFailure(.groupStateChanged) }
        try abandon(c)
        if c.kind == .add {
            retryingRequest = c.applicant
            let round = c.id, session = c.session, revision = c.revision, accepted = c.accepting
            Task { [weak self, api, admission] in
                @MainActor func current() -> Bool {
                    guard let self, !self.stopped, let state = self.snapshot else { return false }
                    return state.session == session && state.revision == revision && state.candidate == round
                }
                do {
                    let reply = try await GroupSession.retryBusy(whileCurrent: current) {
                        try await api.group(admission, "abort", round: round)
                    }
                    guard reply == .map([:]) else { throw ClientFailure(.invalidResponse) }
                } catch {
                    guard let self, current() else { return }
                    let failure = ClientFailure.capture(error)
                    guard accepted || failure.httpStatus == 403 || !failure.isTransientRoomFailure else { return }
                    do {
                        let state = try await GroupSnapshot(api.group(admission, "state"))
                        guard current() else { return }
                        let me = try state.recipient(admission.entry)
                        guard state.session == session, me.device == ownID, me.account == own.account,
                              state.active != round, !accepted || state.candidate != round
                        else { throw ClientFailure(.groupStateChanged) }
                    } catch {
                        if current() { fail(error) }
                    }
                }
            }
        }
        armExpiry()
        try changed()
    }

    private func apply(_ next: GroupSnapshot, receivedAt: ContinuousClock.Instant = .now) throws {
        let me = try next.recipient(admission.entry)
        guard me.account == local.bundle.account, me.device == ownID else { throw MLSError.rejected }
        if let old = snapshot, next.session != old.session {
            // Only an uncommitted reservation can cross a session boundary.
            guard !me.admitted, old.reservations == [me], old.target.isEmpty || old.kind == .add,
                  active == nil, candidate?.accepting != true else { throw MLSError.rejected }
            candidate?.worker?.cancel()
            candidate = nil
            core.leaveRoom()
            core = try MLSClient(sid: api.site.sid, origin: api.site.origin)
            media = nil
            pinned.removeAll()
            links.removeAll()
            decisions.removeAll()
            retryingRequest = nil
            awaitingRemoval = nil
            abandoned.removeAll()
            snapshot = nil
        }
        if let old = snapshot {
            guard me.admitted || old.reservations.contains(me), next.revision >= old.revision,
                  next.revision != old.revision || next.members.map(\.entry) == old.members.map(\.entry)
            else { throw MLSError.rejected }
            if !old.active.isEmpty && old.active == next.active && old.revision != next.revision {
                throw MLSError.rejected
            }
            if me.admitted && old.reservations.contains(where: { $0.entry == me.entry }) {
                guard next.switchGrace != nil, candidate?.applicant == me.entry else { throw MLSError.rejected }
            }
            // A coalesced snapshot can report removals, but never admit a
            // new peer to a local formal roster without an ordered switch.
            if next.switchGrace == nil, old.members.contains(where: { $0.entry == admission.entry }),
               !Set(next.members.map(\.entry)).isSubset(of: old.members.map(\.entry)) {
                throw MLSError.rejected
            }
            if let c = candidate, c.applicant != nil, c.id == next.active {
                guard requests.contains(where: { $0.id == c.applicant }) else { throw MLSError.rejected }
            } else if let c = candidate, c.kind == .add, next.candidate != c.id {
                retryingRequest = c.applicant
            }
            for request in old.reservations {
                if let current = (next.reservations + next.members).first(where: { $0.entry == request.entry }) {
                    guard current.sameDevice(as: request) else { throw MLSError.rejected }
                } else {
                    pinned[request.entry] = nil
                }
            }
            for peer in old.members {
                if let current = next.members.first(where: { $0.entry == peer.entry }) {
                    guard current.sameDevice(as: peer),
                          peer.alias == nil || peer.alias == current.alias else { throw MLSError.rejected }
                } else {
                    guard !next.reservations.contains(where: { $0.entry == peer.entry }) else { throw MLSError.rejected }
                    try removePeer(peer.entry)
                }
            }
        } else if me.admitted { throw ClientFailure(.groupStateChanged) }
        snapshot = next
        if !next.requests.contains(where: { $0.id == retryingRequest && ($0.status == .queued || $0.status == .preparing) }) {
            retryingRequest = nil
        }
        withdrawn.formIntersection(next.reservations.map(\.entry))
        if let removed = awaitingRemoval {
            // No replacement can be activated without our fresh acceptance.
            guard next.active.isEmpty, removed.isDisjoint(with: next.members.map(\.entry)) else {
                try changed()
                return
            }
            awaitingRemoval = nil
        }
        try requireFormalTrust()
        if media == nil && (me.admitted || next.target.contains(where: { $0.entry == me.entry })) {
            let session = next.session
            try core.enterRoom(roomID: admission.roomID, session: session, entry: admission.entry, own: local.bundle) { [weak self] in
                guard let self, snapshot?.session == session else { return }
                fail(ClientFailure(.audioEncryptionFailed))
            }
            media = try core.mediaSession()
            try core.authorize(until: authDeadline)
        }
        if next.active.isEmpty {
            if active != nil {
                try core.retireActive()
                revoke()
            }
        } else if next.active == active {
            guard next.hash == confirmation, matchesActiveRoster else { throw MLSError.rejected }
        } else if let c = candidate, c.id == next.active {
            guard let grace = next.switchGrace, !permitDenied,
                  c.committing(in: next, local: admission.entry, active: active, current: entries),
                  trustsTarget(c), linksReady(c), let hash = c.built?.hash, let tags = c.tags,
                  let deadline = c.deadline, deadline > .now, authDeadline > .now else { throw MLSError.rejected }
            measured("commitSeen")
            let oldGrant = awaitingSwitch ? graceUntil : lease ?? .now
            graceUntil = active == nil ? .now : min(receivedAt + grace, oldGrant, hardDeadline ?? .now, authDeadline)
            try core.activate(round: Data(hex: c.id, count: 32), hash: hash, tags: tags, graceUntil: graceUntil)
            measured("activated")
            c.worker?.cancel()
            if let active { retiredChatRound = active }
            active = c.id
            awaitingSwitch = false
            confirmation = hash
            entries = c.entries
            hardDeadline = deadline
            lease = nil
            if c.kind != .rotate { rotation = nil }
            reports.removeAll()
            candidate = nil
            renew(c.id)
        } else {
            throw MLSError.rejected
        }
        if (candidate?.id ?? "") != next.candidate {
            if let candidate { try abandon(candidate) }
            if let kind = next.kind, !abandoned.contains(next.candidate) {
                candidate = Candidate(next, kind: kind)
            }
        }
        if let candidate, !candidate.preparing(in: next) { throw MLSError.rejected }
        try updateReports()
        try checkAdditionTrust()
        armExpiry()
        try changed()
    }

    private func removePeer(_ entry: Data) throws {
        pinned[entry] = nil
        if media != nil { try core.removePeer(entry) }
        links[entry] = nil
    }

    private func invalidateRoster(removing entries: Set<Data>) {
        do {
            awaitingRemoval = (awaitingRemoval ?? []).union(entries)
            revoke()
            if media != nil { try core.retireActive() }
            if let candidate { try abandon(candidate) }
            for entry in entries { try removePeer(entry) }
            try updateReports()
            armExpiry()
            try changed()
        } catch { fail(error) }
    }

    private func revoke() {
        renewal?.cancel()
        reports.removeAll()
        awaitingSwitch = false
        permitDenied = false
        if let active { retiredChatRound = active }
        active = nil
        confirmation = nil
        entries.removeAll()
        lease = nil
        rotation = nil
        hardDeadline = nil
        graceUntil = .now
    }

    // A rejected send has spent a ratchet step. Never retry it on that chain.
    func sendFailed(in round: String) async {
        guard active == round, !awaitingSwitch else { return }
        renewal?.cancel()
        do { try await requireSuperseded(round, otherwise: ClientFailure(.chatSendFailed)) }
        catch { if active == round { fail(error) } }
    }

    // A denial can overtake the switch on a separate HTTP/2 stream. Close
    // transmission now. Only the ordered stream may actually install keys.
    private func suspendSending(_ round: String, keepReceiving: Bool) throws {
        try core.suspend(round: Data(hex: round, count: 32), keepReceiving: keepReceiving)
        if !awaitingSwitch { graceUntil = lease ?? .now }
        if !keepReceiving { graceUntil = .now }
        awaitingSwitch = true
        // Keep ordered chat readable while the switch is in flight, but
        // clearing the grant must not extend the lifetime of the old keys.
        hardDeadline = keyDeadline
        lease = nil
        if !keepReceiving || candidate?.kind != .rotate { rotation = nil }
        reports.removeAll()
        armExpiry()
        try changed()
    }

    private func requireSuperseded(_ round: String, otherwise failure: ClientFailure, allowReplacement: Bool = true) async throws {
        permitDenied = !allowReplacement
        try suspendSending(round, keepReceiving: allowReplacement && candidate?.accepting == true)
        let state = try await GroupSnapshot(api.group(admission, "state"))
        guard !stopped, active == round else { return }
        let me = try state.recipient(admission.entry)
        guard state.session == snapshot?.session, me.admitted, me.account == local.bundle.account,
              me.device == ownID else { throw failure }
        let removed = Set(entries).subtracting(state.members.map(\.entry))
        if !removed.isEmpty { invalidateRoster(removing: removed); return }
        guard state.active != round else { throw failure }
        if state.active.isEmpty { invalidateRoster(removing: []); return }
        // A query can run ahead of accepted chat in the stream. Keep only
        // that ordered receive path, and only for our verified replacement.
        // The stream still has to deliver and authenticate the decision.
        guard allowReplacement, let c = candidate, trustsTarget(c), linksReady(c),
              c.committing(in: state, local: admission.entry, active: round, current: entries) else { throw failure }
    }

    private func renew(_ round: String) {
        renewal?.cancel()
        renewal = Task { [weak self, api, admission] in
            do {
                let id = try Data(hex: round, count: 32)
                while self?.active == round, !Task.isCancelled {
                    try self?.checkDeadlines()
                    let started = ContinuousClock.now
                    let wake = started + .milliseconds(MediaPermit.refreshMS)
                    self?.measured("request")
                    guard let session = self?.snapshot?.session,
                          let request = try self?.core.beginPermit(round: id, state: self?.localAudio()?.code ?? 0) else { return }
                    let grant: MediaPermit
                    do { grant = try await api.permit(admission, session: session, round: round, boxes: request.boxes, requested: started) }
                    catch let replacement as RoundReplacement {
                        guard let self, active == round, !Task.isCancelled else { return }
                        guard matchesActiveRoster, let c = candidate, trustsTarget(c), linksReady(c),
                              c.accepting, c.session == session, c.base == round,
                              c.id == replacement.round, c.built?.hash == replacement.hash, c.tags != nil
                        else { throw ClientFailure(.invalidMediaLease) }
                        try suspendSending(round, keepReceiving: true)
                        return
                    } catch let e as ClientFailure where e == ClientFailure(.denied, httpStatus: 403) {
                        guard self?.active == round, !Task.isCancelled else { return }
                        try await self?.requireSuperseded(round, otherwise: e, allowReplacement: false)
                        return
                    } catch {
                        guard self?.active == round, !Task.isCancelled else { return }
                        guard ClientFailure.capture(error).canRetryPermit else { throw error }
                        try self?.checkDeadlines()
                        try await Task.sleep(until: wake, clock: .continuous)
                        continue
                    }
                    guard !Task.isCancelled, self?.snapshot?.session == session, self?.active == round,
                          self?.awaitingSwitch == false else { return }
                    try self?.install(grant, round: id, ticket: request.ticket)
                    try await Task.sleep(until: wake, clock: .continuous)
                }
            } catch { if !Task.isCancelled && self?.active == round { self?.fail(error) } }
        }
    }

    private func install(_ grant: MediaPermit, round: Data, ticket: Data) throws {
        try checkDeadlines()
        let peers = entries.filter { $0 != admission.entry }
        guard matchesActiveRoster, let hardDeadline, try grant.boxes.items.count == peers.count else {
            throw ClientFailure(.invalidMediaLease)
        }
        // Main-actor dispatch and sleep after parsing also consume the ticket.
        guard grant.deadline > .now else { return }
        let result = try core.finishPermit(round: round, ticket: ticket, ttl: grant.ttl,
                                           refresh: MediaPermit.refreshMS, boxes: grant.boxes)
        lease = min(grant.deadline, hardDeadline, authDeadline)
        measured("grant")
        rotation = grant.rotation
        reports.removeAll()
        for (peer, item) in zip(peers, result) {
            if let item, let status = RoomAudioStatus(code: item.state) {
                reports[peer.hexString] = (status, item.expires)
            }
        }
        armExpiry()
        try changed()
    }

    // Select in frozen roster order. Other cached links contribute neither
    // to the count nor to the ordering of offers, packages and tags.
    private func linksReady(_ c: Candidate) -> Bool {
        let peers = c.target.filter { $0.entry != admission.entry }
        let matched = peers.compactMap { peer -> Data? in
            guard let link = links[peer.entry], link.established, link.outbound == nil,
                  link.bundle == pinned[peer.entry], link.bundle == peer.friend(in: trusted)?.bundle else { return nil }
            return peer.entry
        }
        return c.incoming.isEmpty && peers.count == c.entries.count - 1 && matched == peers.map(\.entry)
    }

    private struct WaitingForState: Error {}

    private func schedule() {
        guard !stopped, awaitingRemoval == nil, !awaitingSwitch, let c = candidate else { return }
        c.dirty = true
        guard c.worker == nil else { return }
        c.worker = Task { [weak self, weak c] in
            guard let c else { return }
            defer { c.worker = nil }
            while let self, candidate === c, c.dirty, !stopped, !awaitingSwitch {
                c.dirty = false
                do {
                    try requireCurrent(c)
                    try await advance(c)
                } catch is WaitingForState {
                    measured("deferred")
                } catch {
                    // A replacement may arrive before the accept reply. The ordered
                    // decision now owns this slot, regardless of the HTTP outcome.
                    guard candidate === c, !awaitingSwitch else { return }
                    do { try preparationFailed(error, for: c) }
                    catch { fail(error) }
                }
            }
        }
    }

    private func preparationFailed(_ error: Error, for c: Candidate) throws {
        try checkDeadlines()
        guard candidate === c else { return }
        let failure = ClientFailure.capture(error)
        let transient = failure.isTransientRoomFailure
        // A lost accept reply can hide a commit. Keep the verified slot and
        // retry only the identical confirmation, once. The stream decides.
        if c.accepting && transient { return }
        let rejected = (error as? MLSError) == .rejected || (error as? MLSError) == .invalid
        if c.kind == .add {
            // Pair and group requests can get DENIED when the candidate alone
            // disappeared. A login or authorization failure still ends the room.
            let gone = failure == ClientFailure(.denied, httpStatus: 403)
            guard transient || rejected || gone else { throw error }
            try requireFormalTrust()
            try cancelPreparation(c)
        } else if active == nil && transient && (failure.httpStatus == 409 || failure.httpStatus == 429) {
            measured("deferred")
        } else if !c.accepting && (transient || rejected) && permitted && c.entries == entries {
            try cancelPreparation(c)
        } else {
            throw error
        }
    }

    private func requireCurrent(_ c: Candidate) throws {
        try checkDeadlines()
        guard candidate === c, !stopped, !awaitingSwitch, awaitingRemoval == nil,
              let snapshot, snapshot.candidate == c.id, c.preparing(in: snapshot), trustsTarget(c)
        else { throw CancellationError() }
    }

    private func prepare<T: Sendable>(_ c: Candidate, _ work: @escaping @Sendable (MLSClient) throws -> T) async throws -> T {
        try requireCurrent(c)
        let result: T = try await withCheckedThrowingContinuation { done in
            preparation.async { [core] in done.resume(with: Result { try work(core) }) }
        }
        try requireCurrent(c)
        return result
    }

    private func advance(_ c: Candidate) async throws {
        let target = c.target, session = c.session
        func hasPlace() -> Bool {
            guard let id = c.applicant else { return true }
            return requests.contains { $0.id == id && $0.status == .preparing }
        }
        func retryAddition() throws -> Bool {
            try requireCurrent(c)
            return c.kind == .add && hasPlace()
        }
        guard hasPlace(), !c.accepted else { return }
        let round = try Data(hex: c.id, count: 32)
        if c.deadline == nil {
            c.deadline = .now + .seconds(120)
            armExpiry()
            let identities = try target.map { member -> (RoomMember, DeviceBundle, Data) in
                if member.entry == admission.entry { return (member, local.bundle, own.fingerprint) }
                guard let peer = member.friend(in: trusted) else { throw ClientFailure(.identityChanged) }
                pinned[member.entry] = peer.bundle
                return (member, peer.bundle, peer.peer.device.fingerprint)
            }
            try await prepare(c) { core in
                let roster = try identities.map { member, bundle, fingerprint in
                    let device = try core.verify(bundle)
                    guard bundle.account == member.account, device.id == member.device, device.fingerprint == fingerprint
                    else { throw ClientFailure(.identityChanged) }
                    return (member.entry, device)
                }
                try core.startRound(round, members: roster)
            }
            measured("verified")
        }
        let keys = local.keys
        for peer in target where peer.entry != admission.entry {
            let e = peer.entry
            guard let bundle = pinned[e], peer.friend(in: trusted)?.bundle == bundle,
                  links[e].map({ $0.bundle == bundle }) ?? true else { throw ClientFailure(.identityChanged) }
            let initiate = ownID.lexicographicallyPrecedes(peer.device)
            if let (flight, bytes) = c.incoming[e] {
                if flight == 1 {
                    c.newLinks.insert(e)
                    let reply = try await prepare(c) { try $0.replyPair(e, round: round, peer: bundle, keys: keys, first: bytes) }
                    links[e] = Link(bundle: bundle, outbound: (2, reply), received: [1: bytes])
                } else {
                    guard var link = links[e], !link.established else { throw MLSError.rejected }
                    let reply = try await prepare(c) { try $0.finishPair(e, round: round, flight: bytes) }
                    guard reply.count == (initiate ? 80 : 0) else { throw MLSError.invalid }
                    link.outbound = initiate ? (3, reply) : nil
                    link.received[flight] = bytes
                    link.established = true
                    links[e] = link
                }
                c.incoming[e] = nil
            } else if initiate && links[e] == nil {
                c.newLinks.insert(e)
                let first = try await prepare(c) { try $0.startPair(e, round: round, peer: bundle, keys: keys) }
                links[e] = Link(bundle: bundle, outbound: (1, first))
            }
            if let (flight, bytes) = links[e]?.outbound {
                do {
                    try await Self.retryBusy(whileCurrent: retryAddition) {
                        try await api.sendPair(admission, session: session, round: c.id, peer: e, flight: flight, data: bytes)
                    }
                } catch let error as ClientFailure where error.httpStatus == 409 && error.isTransientRoomFailure {
                    try requireCurrent(c)
                    continue
                }
                try requireCurrent(c)
                links[e]?.outbound = nil
            }
        }
        guard linksReady(c) else { return }
        // Other pairs may still be exchanging flights when we can offer.
        // The relay wakes the whole target when that last pair completes.
        func request(_ op: String, _ fields: [String: CBOR] = [:]) async throws -> CBOR {
            try requireCurrent(c)
            guard hasPlace() else { throw WaitingForState() }
            if op == "accept" {
                guard c.tags != nil, snapshot?.verifyReady == true, linksReady(c) else { throw MLSError.rejected }
                c.acceptAttempts += 1
                measured("accept")
            }
            let v: CBOR
            do {
                v = try await Self.retryBusy(whileCurrent: retryAddition) {
                    try await api.group(admission, op, round: c.id, fields: fields)
                }
            }
            catch let e as ClientFailure where c.entries.count > 1 && e.httpStatus == 409 &&
                e.code == ClientErrorCode.conflict.rawValue &&
                (["offers", "consents", "welcome"].contains(op) || (op == "offer" && c.entries.count > 2 && c.kind != .rotate)) {
                throw WaitingForState()
            }
            try requireCurrent(c)
            return v
        }
        let creator = c.entries[0]
        if c.offer == nil {
            c.offer = try await prepare(c) { try $0.prepare(round: round, creator: creator) }
        }
        if !c.offered, let offer = c.offer {
            _ = try await request("offer", ["data": .bytes(offer.offer), "package": .bytes(offer.package)])
            c.offered = true
        }
        if !c.consented {
            if c.consent == nil {
                let offers = try await request("offers")
                guard try offers.items.map({ try $0.items.first?.blob }) == c.entries.map(Optional.some) else { throw MLSError.invalid }
                c.consent = try await prepare(c) { try $0.consent(round: round, offers: offers) }
            }
            guard let row = c.consent else { throw MLSError.invalid }
            _ = try await request("consent", ["data": .bytes(row)])
            c.consented = true
        }
        if c.built == nil {
            let tags = try await request("consents").blob
            let input: Data
            if admission.entry == creator {
                var packages = [CBOR]()
                for e in c.entries.dropFirst() {
                    let pkg = try await request("packages", ["peer": .text(e.hexString)]).blob
                    guard (1...32768).contains(pkg.count) else { throw MLSError.invalid }
                    packages.append(.bytes(pkg))
                }
                input = CBOR.array(packages).data
            } else {
                input = try await request("welcome").blob
                guard (1...256 * 1024).contains(input.count) else { throw MLSError.invalid }
            }
            c.built = try await prepare(c) { try $0.build(round: round, consents: tags, input: input) }
            measured("built")
            do { try changed() } catch { fail(error); return }
        }
        guard let built = c.built else { throw MLSError.invalid }
        if admission.entry == creator && !c.published {
            _ = try await request("publish", ["data": .bytes(built.welcome)])
            c.published = true
        }
        if !c.ready {
            _ = try await request("ready", ["hash": .bytes(built.hash), "data": .bytes(built.ready)])
            c.ready = true
        }
        if snapshot?.verifyReady == true && c.tags == nil {
            let tags = try await request("readies").blob
            try await prepare(c) { try $0.verifyReady(round: round, hash: built.hash, tags: tags) }
            c.tags = tags
        }
        if c.tags != nil && c.acceptAttempts < 2 {
            _ = try await request("accept", ["hash": .bytes(built.hash)])
            c.accepted = true
        }
    }
}
