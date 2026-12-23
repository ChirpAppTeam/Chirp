import ChirpMLS
import Foundation
import LocalAuthentication
import Observation

@MainActor @Observable final class ApplicationSession {
    let networkClock: NetworkClock
    private(set) var api: APIClient?
    private(set) var device: LocalDevice?
    private(set) var signedIn = false
    private(set) var isAdmin = false
    private(set) var certificateExpiry: Date?
    private(set) var certificateReminder: OnlineCertificateReminder?
    var ownProfile: MemberChoice? { profiles.first { $0.id == device?.bundle.account } }
    var name: String { ownProfile?.name ?? "" }
    private(set) var rooms = [LobbyRoom]()
    private(set) var maintenance: LobbyMaintenance?
    private var directory = MemberDirectory()
    var profiles: [MemberChoice] { directory.members }
    let avatars = MemberAvatars()
    private(set) var book = TrustBook()
    private var removed = [Data: Data]()
    @ObservationIgnored private let trustUpdates = TrustUpdates()
    private(set) var trust = FriendList(version: 0, devices: [])
    private(set) var invitations = [FriendInvitation]() {
        didSet { updateInvitationSounds() }
    }
    private(set) var revoked = Set<Data>()
    private(set) var receipts = Enrollment.Receipts()
    var receipt: Enrollment.Receipt? {
        guard !signedIn, let site = api?.site, let index = try? DeviceIdentityStore.accountIndex(site),
              let account = index.selected, let identity = index.account(account)?.pending else { return nil }
        return receipts[site, identity]
    }
    private(set) var pairingAttempt: PairingAttempt?
    private(set) var pairingSaved: Bool?
    private(set) var replacingFingerprint: Data?
    private(set) var call: CallController?
    struct RoomJoin: Equatable {
        let roomID: String
        private let id = UUID()
        fileprivate(set) var startMuted = false

        // Cancelling a request must still work after the main window closes.
        static func == (lhs: Self, rhs: Self) -> Bool { lhs.id == rhs.id }
    }
    private(set) var roomJoin: RoomJoin?
    private(set) var cancellingJoin = false
    @ObservationIgnored private var joining: UUID?
    @ObservationIgnored private var leaving: Task<Void, Never>?
    private var authorization: AuthorizationRefresh?
    var ownDevice: TrustedDevice? { authorization?.own }
    var draft: Enrollment? { didSet { replacingFingerprint = nil } }
    private(set) var pairing: DevicePairingSession?
    var pairingCollapsed = false
    var showingPairing: Bool { pairing != nil && !pairingCollapsed }
    var busyInvitation: VerificationOptions.Conflict?
    @ObservationIgnored private var openingFriend: UUID?
    @ObservationIgnored private var lobbyUpdate = UUID()
    var failure: ClientFailure?
    var bannerFailure: ClientFailure? {
        // The clock notice already has retry instructions. A verified pending
        // receipt has its own instructions and is a normal application state.
        if failure == ClientFailure(.networkTimeRequired) { return nil }
        if failure == ClientFailure(.registrationPending), receipt?.approved == false { return nil }
        return failure
    }
    private(set) var busy = false
    #if os(macOS)
    enum AccountDeletionNotice { case deleted, localCleanupIncomplete, uncertain }
    var accountDeletionNotice: AccountDeletionNotice?
    @ObservationIgnored private var deletingOn: APIClient?
    @ObservationIgnored private var deletionStreamFailure: ClientFailure?
    #endif
    // Only the untouched link loaded at process launch can resume automatically.
    // Editing, scanning or opening a URL always requires an explicit connection.
    private var mayResume = true
    private(set) var savedLogin: SavedSignIn?
    private(set) var automaticLogin = true
    private let launchDeadline = ContinuousClock.now + .seconds(10)
    private static let disarmedKey = "room-security-v1-manual-login"
    @ObservationIgnored private var launchContext: LAContext?
    private var openingSavedSite = false
    var resumingLaunch: Bool { openingSavedSite || (mayResume && !invite.isEmpty) }
    private(set) var needsManualSignIn = false
    var invite: String {
        didSet {
            if openingSavedSite { signInManually() }
            mayResume = false
            needsManualSignIn = false
            savedLogin = nil
            automaticLogin = true
        }
    }

    private static let invitationKey = "room-security-v1-selected-invitation"
    private let defaults: UserDefaults
    private let log: ClientLog

    init(savedInvite: String? = nil, defaults: UserDefaults = .standard, log: ClientLog = .shared,
         networkClock: NetworkClock = NetworkClock()) {
        self.networkClock = networkClock
        self.defaults = defaults
        self.log = log
        invite = savedInvite ?? defaults.string(forKey: Self.invitationKey) ?? ""
    }

    func takeLaunchInvitation() -> String? {
        guard mayResume else { return nil }
        mayResume = false
        return invite.isEmpty ? nil : invite
    }

    func resumeOnLaunch() {
        guard let saved = takeLaunchInvitation(), api == nil, !busy else { return }
        openingSavedSite = true
        run {
            defer { self.openingSavedSite = false }
            guard self.invite == saved, !self.inactive else { return }
            let site = try ServerConnection(invite: saved)
            guard try DeviceIdentityStore.recentServers().entries.first?.site == site else { return }
            try self.loadSignInChoice(site)
            guard self.automaticLogin, let choice = self.savedLogin else { return }
            try await self.networkClock.verify()
            guard !self.inactive, self.invite == saved, .now < self.launchDeadline else { return }
            try await self.continueSaved(site, choice: choice)
        }
    }

    private func loadSignInChoice(_ site: ServerConnection) throws {
        savedLogin = try DeviceIdentityStore.lastSignIn(for: site)
        automaticLogin = savedLogin.map { $0.enabled && !defaults.bool(forKey: Self.disarmedKey) } ?? true
    }

    /// Returning from the chooser restores the card only. It never rearms
    /// the launch prompt, opens a tunnel or unlocks an identity.
    func showSavedSignIn() throws {
        guard !signedIn, !busy, api == nil, invite.isEmpty,
              let known = try DeviceIdentityStore.recentServers().entries.first,
              let last = defaults.string(forKey: Self.invitationKey), try ServerConnection(invite: last) == known.site,
              try DeviceIdentityStore.lastSignIn(for: known.site) != nil
        else { throw ClientFailure(.identityChanged) }
        invite = known.code
        try loadSignInChoice(known.site)
        failure = nil
    }

    func connect(to known: RecentServers.Entry) async throws {
        guard !signedIn, api == nil, invite.isEmpty,
              try DeviceIdentityStore.recentServers().entries.contains(known),
              try DeviceIdentityStore.generation(known.site) > 0 else { throw ClientFailure(.serverConfigurationChanged) }
        invite = known.code
        try await connect()
    }

    func continueSaved(_ site: ServerConnection, choice: SavedSignIn) async throws {
        guard !signedIn, !inactive, api == nil, savedLogin == choice, try ServerConnection(invite: invite) == site,
              try DeviceIdentityStore.lastSignIn(for: site) == choice else { throw ClientFailure(.identityChanged) }
        try await networkClock.verify()
        let connection = try await open(site)
        do {
            try current(connection)
            guard !inactive, try DeviceIdentityStore.lastSignIn(for: site) == choice else { throw ClientFailure(.identityChanged) }
            let context = LAContext()
            launchContext = context
            defer { context.invalidate(); launchContext = nil }
            _ = try await DeviceIdentityStore.authorize(context)
            try current(connection)
            context.interactionNotAllowed = true
            let account = choice.pin.account
            guard try DeviceIdentityStore.pending(site, account: account, context: context) == nil,
                  let local = try DeviceIdentityStore.saved(site, account: account, context: context),
                  local.application == nil, try PeerPin(local, core: connection.native) == choice.pin,
                  try DeviceIdentityStore.lastSignIn(for: site) == choice else { throw ClientFailure(.identityChanged) }
            try networkClock.requireReady()
            let previous = try DeviceIdentityStore.loginMarker(choice, site: site, context: context)
            try await resumeUnlocked(connection, local, previous: previous, context: context, choice: choice)
        } catch {
            guard api === connection else { throw error }
            let denied = (error as? ClientFailure) == ClientFailure(.denied, httpStatus: 403)
            signInManually(denied ? ClientFailure(.savedLoginDenied) : .capture(error))
        }
    }

    func setAutomaticLogin(_ enabled: Bool) async throws {
        guard signedIn, let api, let own = authorization?.own, savedLogin?.pin == PeerPin(own) else { throw ClientFailure(.identityChanged) }
        if enabled {
            let auth = try await DeviceIdentityStore.authorize()
            auth.invalidate()
        }
        try current(api)
        guard authorization?.own == own, var choice = savedLogin, choice.pin == PeerPin(own),
              try DeviceIdentityStore.recentSignIn(for: api.site) == choice
        else { throw ClientFailure(.identityChanged) }
        choice.enabled = enabled
        try DeviceIdentityStore.rememberSignIn(choice)
        defaults.set(!enabled, forKey: Self.disarmedKey)
        savedLogin = choice
        automaticLogin = enabled
    }

    @ObservationIgnored private var operation: Task<Void, Never>?
    @ObservationIgnored private var monitors = [Task<Void, Never>]()
    @ObservationIgnored private var pairExpiry: Task<Void, Never>?
    @ObservationIgnored private var handshake: Task<Void, Never>?
    @ObservationIgnored private var expiry: ContinuousClock.Instant?
    @ObservationIgnored private var wallExpiry: UInt64?
    @ObservationIgnored private var epoch = UUID()
    @ObservationIgnored private var inactive = false
    @ObservationIgnored private var wakeCheck: Task<Void, Never>?
    private(set) var checkingOnWake = false
    private struct InterruptedLogin {
        enum Step {
            case silent(LocalDevice, previous: Data)
            case unlock(DeviceBundle, previous: Data?)
        }
        let site: ServerConnection
        let step: Step
    }
    private var interruptedLogin: InterruptedLogin?
    @ObservationIgnored private var recovery: Task<Void, Never>?
    @ObservationIgnored private var recoveryContext: LAContext?
    var reconnecting: Bool { interruptedLogin != nil }
    var unlockingForRecovery: Bool { recoveryContext != nil }

    func run(joiningRoom roomID: String? = nil, _ action: @escaping @MainActor () async throws -> Void) {
        guard !busy else { return }
        if let roomID { roomJoin = RoomJoin(roomID: roomID) }
        busy = true; failure = nil
        let token = epoch
        operation = Task {
            defer {
                if epoch == token {
                    if let roomID, call?.chat.admission?.roomID != roomID { roomJoin = nil }
                    cancellingJoin = false
                    busy = false; operation = nil
                }
            }
            do { try Task.checkCancellation(); try await action() }
            catch {
                if epoch == token && (!Task.isCancelled || (cancellingJoin && !(error is CancellationError))) {
                    failure = .capture(error)
                }
            }
        }
    }

    #if os(macOS)
    func mainWindowClosed() {
        // A reservation can finish after close, before a call controller even exists.
        roomJoin?.startMuted = true
        call?.muteForWindowClose()
    }
    #endif

    // Keep the join exclusive until a reservation write in flight has returned
    // its exact receipt and released it. Never cancel an unrelated action.
    func cancelJoin(_ attempt: RoomJoin) {
        guard roomJoin == attempt else { return }
        // The receipt may have arrived between drawing the button and tapping it.
        if let call, call.chat.admission?.roomID == attempt.roomID { call.leave(); return }
        cancellingJoin = true
        operation?.cancel()
    }

    /// Cancel a preflight or reservation in flight, then let its exact leave
    /// receipt come back on the still-open tunnel. A live call withdraws synchronously.
    func leaveForTermination() -> Task<Void, Never>? {
        let pendingJoin = roomJoin.flatMap { attempt in
            attempt.roomID != call?.chat.admission?.roomID ? operation : nil
        }
        pendingJoin?.cancel()
        call?.leave()
        let pendingLeave = leaving
        guard pendingJoin != nil || pendingLeave != nil else { return nil }
        return Task {
            await pendingJoin?.value
            await pendingLeave?.value
        }
    }

    func connect() async throws {
        let span = log.begin(.network, "connect")
        do {
            let input = invite.trimmingCharacters(in: .whitespacesAndNewlines)
            let server = try RecentServers.Entry(input)
            _ = try await open(server.site)
            loadPairingReminder(server.site)
            try loadSignInChoice(server.site)
            try DeviceIdentityStore.rememberServer(server)
            defaults.set(input, forKey: Self.invitationKey)
            log.finish(span, .network, "connect")
        } catch {
            log.finish(span, .network, "connect", error: error)
            throw error
        }
    }
    private func loadPairingReminder(_ site: ServerConnection) {
        pairingAttempt = nil; pairingSaved = nil
        do { pairingAttempt = try DeviceIdentityStore.pairingAttempt(site) }
        catch { failure = .capture(error) }
    }
    private func open(_ site: ServerConnection) async throws -> APIClient {
        try Task.checkCancellation()
        let token = epoch, previous = api
        let connection = try await APIClient.connect(site, floor: DeviceIdentityStore.generation(site), clock: networkClock)
        do {
            try Task.checkCancellation()
            guard epoch == token, api === previous, !signedIn, pairing == nil else { throw CancellationError() }
            try DeviceIdentityStore.remember(site, generation: connection.generation)
        } catch { connection.close(); throw error }
        api?.close(); api = connection
        certificateExpiry = nil; certificateReminder = nil
        connection.onProfileChange = { [weak self, weak connection] profile in
            guard let self, let connection, self.api === connection else { return }
            self.applyProfile(profile)
        }
        connection.onAuthorizationChange = { [weak self, weak connection] result in
            guard let self, let connection, self.api === connection else { return }
            do {
                try result.get()
                try self.authorization?.enforceHistory(connection.site)
                self.updateCallTrust()
            } catch {
                self.signInManually(.capture(error))
            }
        }
        return connection
    }
    // The gateway can retire an idle tunnel while the user saves a backup
    // or waits for approval. Recheck the original pin and generation before
    // starting a new operation. Never replay a request or resume an exchange.
    private func loginConnection(_ previous: APIClient) async throws -> APIClient {
        try current(previous)
        guard previous.interrupted else { return previous }
        return try await open(previous.site)
    }
    func requestDevicePairing() async throws {
        guard let api else { throw ClientFailure(.loginIncomplete) }
        guard !signedIn, pairing == nil, pairingAttempt == nil, try DeviceIdentityStore.pairingAttempt(api.site) == nil
        else { throw ClientFailure(.pickupPending) }
        let connection = try await loginConnection(api)
        try await begin(DevicePairingSession.requestDevice(connection))
    }
    func selectLocalAccount(_ account: Data, on connection: APIClient) throws {
        guard api === connection, !signedIn, !busy, !reconnecting, pairing == nil, draft == nil else {
            throw CancellationError()
        }
        try DeviceIdentityStore.select(account, site: connection.site)
        try loadSignInChoice(connection.site)
        failure = nil
    }
    func disconnect() {
        clearSession()
        api?.close(); api = nil
    }

    var canClearLocalAccounts: Bool {
        !signedIn && !busy && !reconnecting && !resumingLaunch && pairing == nil && call == nil
    }

    func clearLocalAccounts(cache: AttachmentCache = .shared,
                            removeIdentities: @escaping @Sendable () throws -> Void = { try DeviceIdentityStore.clearAll() }) async throws {
        guard canClearLocalAccounts else { throw CancellationError() }
        disconnect()
        invite = ""
        failure = nil
        defaults.removeObject(forKey: Self.invitationKey)
        defaults.removeObject(forKey: Self.disarmedKey)
        busy = true
        defer { busy = false }
        try await Task.detached(priority: .userInitiated) {
            try removeIdentities()
            try cache.clearAll()
        }.value
    }

    private func clearSession() {
        epoch = UUID(); operation?.cancel(); operation = nil; busy = false
        roomJoin = nil; cancellingJoin = false
        openingSavedSite = false; needsManualSignIn = false
        launchContext?.invalidate(); launchContext = nil
        recovery?.cancel(); recovery = nil; interruptedLogin = nil
        recoveryContext?.invalidate(); recoveryContext = nil
        wakeCheck?.cancel(); wakeCheck = nil; checkingOnWake = false
        for task in monitors { task.cancel() }; monitors.removeAll()
        stopPairing()
        joining = nil
        call?.leave()
        authorization = nil
        signedIn = false; isAdmin = false; device = nil; draft = nil
        certificateExpiry = nil; certificateReminder = nil
        expiry = nil; wallExpiry = nil; rooms = []; maintenance = nil; directory = MemberDirectory(); invitations = []
        avatars.reset()
        book = TrustBook()
        removed.removeAll()
        revoked = []; trust = FriendList(version: 0, devices: []); receipts = .init()
        pairingAttempt = nil; pairingSaved = nil
    }
    private func canStage(_ api: APIClient, account: Data, incoming: LocalDevice? = nil,
                          replacing: Data?, auth: LAContext) throws -> Bool {
        let old = try DeviceIdentityStore.pending(api.site, account: account, context: auth)
        replacingFingerprint = nil
        do {
            replacingFingerprint = try old?.replacementRequired(by: incoming, approved: replacing, core: api.native)
            return replacingFingerprint == nil
        } catch let error as ClientFailure where error == ClientFailure(.activationRequired) {
            // Make the original registration easy to find after leaving setup.
            try DeviceIdentityStore.select(account, site: api.site)
            throw error
        }
    }
    private func checkPending(_ target: LoginTarget, _ api: APIClient) throws {
        try current(api)
        guard !signedIn, target.identity.pending else { throw ClientFailure(.identityChanged) }
        try target.requireCurrent(site: api.site, index: DeviceIdentityStore.accountIndex(api.site), paired: nil)
    }

    private func unlockedPending(_ target: LoginTarget, _ api: APIClient, _ auth: LAContext) throws -> LocalDevice {
        try checkPending(target, api)
        guard let local = try DeviceIdentityStore.pending(api.site, account: target.id.account, context: auth)
        else { throw ClientFailure(.deviceIdentityRequired) }
        try target.identity.requireMatch(local, core: api.native)
        return local
    }

    /// A status read uses only public receipt fields. Opening the original keys
    /// for resubmission, removal or login is a separate user-presence check.
    private func latestReceipt(_ target: LoginTarget, _ api: APIClient) async throws -> Enrollment.Receipt? {
        try checkPending(target, api)
        let result: Enrollment.Receipt?
        do { result = try await api.applicationStatus(target.identity) }
        catch let error as ClientFailure where error == ClientFailure(.applicationNotReceived) { result = nil }
        try checkPending(target, api)
        try receipts.update(result, for: target.identity, on: api.site)
        return result
    }

    /// Keep the verified result paired with the exact identity that was checked.
    typealias ApplicationStatus = (target: LoginTarget, state: Enrollment.Receipt.State)

    @discardableResult
    func checkApplication(_ selected: LoginTarget? = nil) async throws -> ApplicationStatus {
        guard let previous = api else { throw ClientFailure(.deviceIdentityRequired) }
        let target: LoginTarget
        if let selected { target = selected }
        else {
            let index = try DeviceIdentityStore.accountIndex(previous.site)
            guard let account = index.selected, let slot = index.account(account)?.target(site: previous.site, pending: true)
            else { throw ClientFailure(.deviceIdentityRequired) }
            if let draft { try slot.identity.requireMatch(draft.device, core: previous.native) }
            target = slot
        }
        let api = try await loginConnection(previous)
        if let receipt = try await latestReceipt(target, api) {
            draft = nil
            return (target, receipt.state)
        }
        let auth = try await DeviceIdentityStore.authorize()
        defer { auth.invalidate() }
        draft = try Enrollment(resumingUnsent: unlockedPending(target, api, auth))
        throw ClientFailure(.applicationNotReceived)
    }

    func reviewRemoval(_ target: LoginTarget) async throws -> Enrollment.Removal? {
        guard let previous = api else { throw ClientFailure(.deviceIdentityRequired) }
        try checkPending(target, previous)
        guard target.identity.registering else { return .init(target: target, registration: nil) }
        let api = try await loginConnection(previous)
        let latest = try await latestReceipt(target, api)
        guard latest?.approved != true else { return nil }
        return .init(target: target, registration: latest?.state)
    }

    func discardPending(_ review: Enrollment.Removal) async throws {
        guard let previous = api else { throw ClientFailure(.deviceIdentityRequired) }
        let target = review.target
        try checkPending(target, previous)
        let auth = try await DeviceIdentityStore.authorize()
        defer { auth.invalidate() }
        let local = try unlockedPending(target, previous, auth)
        let site = previous.site
        // Approval can arrive while a confirmation dialog or system lock
        // screen is visible. An unknown response must leave the keys intact.
        var latest: Enrollment.Receipt?
        if target.identity.registering {
            let connection = try await loginConnection(previous)
            latest = try await latestReceipt(target, connection)
            if latest?.approved == true { return }
        }
        guard review.permits(latest) else { throw ClientFailure(.activationRequired) }
        try DeviceIdentityStore.finishPending(site, device: local, context: auth)
        draft = nil
        try receipts.update(nil, for: target.identity, on: site)
        if target.identity.pairing, pairingAttempt == PairingAttempt(account: target.id.account, device: target.id.device) {
            pairingSaved = false
        }
        try loadSignInChoice(site)
    }

    func submit(replacing: Data? = nil) async throws {
        guard let previous = api, let draft else { throw ClientFailure(.loginIncomplete) }
        let submission = try draft.prepared()
        let local = submission.device, account = local.bundle.account
        let auth = try await DeviceIdentityStore.authorize(); defer { auth.invalidate() }
        let api = try await loginConnection(previous)
        guard try canStage(api, account: account, incoming: local, replacing: replacing, auth: auth) else { return }
        // Persist the complete retry payload and keys before sending. A timeout
        // neither proves acceptance nor releases the name for a different body.
        try DeviceIdentityStore.stage(local, site: api.site, context: auth)
        if pairingAttempt?.account == account { pairingSaved = nil }
        let pending = try LoginIdentity(local, core: api.native, pending: true)
        try receipts.update(nil, for: pending, on: api.site)
        self.draft = submission
        do {
            let confirmed = try await submission.submit(api)
            try current(api)
            try receipts.update(confirmed, for: pending, on: api.site)
            self.draft = nil
        } catch let error as ClientFailure {
            try current(api)
            self.draft?.handleFormRejection(error)
            throw error
        }
    }
    private func current(_ connection: APIClient) throws {
        try Task.checkCancellation()
        guard api === connection else { throw CancellationError() }
    }
    func login(_ target: LoginTarget? = nil, paired: PairingAttempt? = nil, automatic: Bool? = nil) async throws {
        let span = log.begin(.account, "login")
        do {
            try await signIn(target, paired: paired, automatic: automatic)
            log.finish(span, .account, "login", error: signedIn ? nil : ClientFailure(.deviceIdentityRequired))
        } catch {
            log.finish(span, .account, "login", error: error)
            throw error
        }
    }

    enum PairingAction { case check, collect, discard, dismiss }

    /// The public account list and the protected item are separate Keychain
    /// writes. Repair an exact, already saved child before retrying or discarding.
    func reviewPairing(_ attempt: PairingAttempt, action: PairingAction = .check) async throws {
        guard let previous = api, !signedIn, pairing == nil, pairingAttempt == attempt,
              attempt.awaitingPickup == (action == .collect || action == .discard),
              action != .dismiss || pairingSaved == false else { throw ClientFailure(.identityChanged) }
        if action == .collect { try await networkClock.verify() }
        try current(previous)
        let auth = try await DeviceIdentityStore.authorize()
        defer { auth.invalidate() }
        try current(previous)
        let site = previous.site
        guard !signedIn, pairing == nil, pairingAttempt == attempt, try DeviceIdentityStore.pairingAttempt(site) == attempt
        else { throw ClientFailure(.identityChanged) }
        if let child = try DeviceIdentityStore.pending(site, account: attempt.account, context: auth),
           child.application == nil, try previous.native.verify(child.bundle).id == attempt.device {
            try DeviceIdentityStore.stage(child, site: site, context: auth)
        } else if let device = try DeviceIdentityStore.saved(site, account: attempt.account, context: auth),
                  try previous.native.verify(device.bundle).id == attempt.device {
            try DeviceIdentityStore.save(device, site: site, context: auth)
        } else if action == .discard {
            try finishPickup(attempt, site: site, auth: auth, saved: false)
            return
        } else if let ticket = try DeviceIdentityStore.pickup(attempt, site: site, context: auth) {
            pairingAttempt = ticket.attempt
            pairingSaved = nil
            guard action == .collect else { return }
            let connection = try await loginConnection(previous)
            try await collect(ticket, api: connection, auth: auth)
            return
        } else {
            if action == .dismiss {
                try finishPickup(attempt, site: site, auth: auth, saved: false)
            } else {
                if attempt.awaitingPickup {
                    try DeviceIdentityStore.finishPickup(attempt, site: site, context: auth, keepReminder: true)
                    pairingAttempt = attempt.reminder
                }
                pairingSaved = false
            }
            return
        }
        try finishPickup(attempt, site: site, auth: auth, saved: true)
    }

    private func finishPickup(_ attempt: PairingAttempt, site: ServerConnection, auth: LAContext, saved: Bool) throws {
        try DeviceIdentityStore.finishPickup(attempt, site: site, context: auth, keepReminder: saved)
        pairingAttempt = saved ? attempt.reminder : nil
        pairingSaved = saved ? true : nil
        try loadSignInChoice(site)
    }

    private func collect(_ ticket: PairingPickup, api: APIClient, auth: LAContext) async throws {
        let attempt = ticket.attempt, site = api.site
        func check() throws {
            try current(api)
            guard !signedIn, pairing == nil, pairingAttempt == attempt, try DeviceIdentityStore.pairingAttempt(site) == attempt
            else { throw ClientFailure(.identityChanged) }
            try DeviceIdentityStore.history(site, attempt.account).requireAllowed(attempt.device)
            try ticket.replacing.requireCurrent(DeviceIdentityStore.pairingSlots(attempt, site: site, context: auth))
        }
        try check()
        let child = try await ticket.collect(api)
        try check()
        // Only the checked child is staged. The active device survives until
        // successful login and verification of a fresh authorization snapshot.
        try DeviceIdentityStore.stage(child, site: site, context: auth)
        try finishPickup(attempt, site: site, auth: auth, saved: true)
    }

    private func signIn(_ selection: LoginTarget?, paired: PairingAttempt?, automatic: Bool?) async throws {
        guard !signedIn, let previous = api else { throw ClientFailure(.deviceIdentityRequired) }
        let site = previous.site
        let index = try DeviceIdentityStore.accountIndex(site)
        let target: LoginTarget
        if let selection {
            target = selection
        } else {
            // There is no implicit fallback from an application to an existing
            // device. Multiple identities always require an explicit choice.
            guard let id = index.selected, let row = index.account(id),
                  (row.saved == nil) != (row.pending == nil),
                  let sole = row.target(site: site, pending: row.pending != nil)
            else { throw ClientFailure(.deviceIdentityRequired) }
            target = sole
        }
        let account = target.id.account
        func check(_ client: APIClient) throws {
            try current(client)
            if let paired, pairingAttempt != paired { throw ClientFailure(.identityChanged) }
            try target.requireCurrent(site: client.site, index: DeviceIdentityStore.accountIndex(client.site), paired: paired)
        }
        try check(previous)
        try await networkClock.verify()
        try check(previous)
        let auth = try await DeviceIdentityStore.authorize(); defer { auth.invalidate() }
        try networkClock.requireReady()
        let api = try await loginConnection(previous)
        try check(api)
        var d: LocalDevice
        if target.identity.pending {
            guard let pending = try DeviceIdentityStore.pending(site, account: account, context: auth)
            else { throw ClientFailure(.deviceIdentityRequired) }
            d = pending
            if let replacing = target.replacing {
                let saved = try DeviceIdentityStore.load(site, account: account, context: auth)
                try replacing.requireMatch(saved, core: api.native)
            }
        } else {
            d = try DeviceIdentityStore.load(site, account: account, context: auth)
        }
        try target.identity.requireMatch(d, core: api.native)
        if paired != nil { pairingSaved = true }
        try DeviceIdentityStore.history(site, account).requireAllowed(target.id.device)
        let challenge: Data
        do {
            challenge = try await api.loginChallenge(d) { confirmed in
                try check(api)
                try receipts.update(confirmed, for: target.identity, on: site)
            }
        } catch let error as ClientFailure {
            try check(api)
            if target.identity.request != nil, error == ClientFailure(.applicationNotReceived) {
                try receipts.update(nil, for: target.identity, on: site)
                draft = try Enrollment(resumingUnsent: d)
            }
            throw error
        }
        try check(api)
        let cert = try api.native.verify(d.bundle)
        do {
            try DeviceIdentityStore.history(site, account).requireAllowed(cert.id)
            let me = try await api.finishLogin(d, challenge: challenge)
            let own = TrustedDevice(d.bundle, cert)
            try await verifyAuthorization(api, own: own)
            try check(api)
            let candidate = d
            d.application = nil
            if target.identity.pending {
                try DeviceIdentityStore.save(d, site: site, context: auth)
                try DeviceIdentityStore.finishPending(site, device: candidate, context: auth)
            } else if paired != nil {
                try DeviceIdentityStore.select(account, site: site)
            }
            let enabled = automatic ?? (savedLogin?.pin == PeerPin(own) ? automaticLogin : true)
            try await loadSession(api, d, own: own, me: me, unlock: auth, automatic: enabled)
            if let attempt = pairingAttempt, attempt.reminder == PairingAttempt(account: account, device: cert.id) {
                do {
                    try DeviceIdentityStore.finishPickup(attempt, site: site, context: auth, keepReminder: false)
                    pairingAttempt = nil; pairingSaved = nil
                } catch { failure = .capture(error) }
            }
        } catch {
            if self.api === api { disconnect(); failure = .capture(error) }
            throw error
        }
    }
    private func verifyAuthorization(_ api: APIClient, own: TrustedDevice) async throws {
        let started = ContinuousClock.now
        let status = try await api.requireCurrent(account: own.account, device: own.id, root: own.root, fingerprint: own.fingerprint)
        try current(api)
        try networkClock.requireReady()
        try acceptDeadline(status.expires, started: started)
    }
    private func loadSession(_ api: APIClient, _ local: LocalDevice, own: TrustedDevice,
                             me: (name: String, admin: Bool), unlock: LAContext? = nil, automatic: Bool? = nil) async throws {
        try await refreshTrust(api, local, own: own)
        try await refreshProfiles(api, account: local.bundle.account)
        let snapshot = try await LobbySnapshot(api.post("/state"))
        try current(api); try checkDeadline()
        try networkClock.requireReady()
        try applyLobby(snapshot, own: own)
        if let unlock {
            // Recheck the promoted identity after the final network wait.
            // A cancelled or superseded unlock must not replace a newer choice.
            guard try DeviceIdentityStore.selected(api.site) == own.account,
                  try DeviceIdentityStore.saved(api.site, account: own.account, context: unlock)?.bundle == local.bundle,
                  let marker = api.loginContinuity else { throw ClientFailure(.identityChanged) }
            let enabled = automatic ?? automaticLogin
            var choice = SavedSignIn(site: api.site, own: own, name: snapshot.profile.name, enabled: enabled)
            if let previous = savedLogin, previous.scope == choice.scope, previous.pin == choice.pin,
               previous.portrait?.revision == snapshot.profile.avatarRevision {
                choice.portrait = previous.portrait
            }
            try DeviceIdentityStore.rememberLogin(choice, marker: marker, context: unlock)
            defaults.set(!enabled, forKey: Self.disarmedKey)
            savedLogin = choice
            automaticLogin = enabled
        }
        isAdmin = me.admin
        signedIn = true; device = local; receipts = .init()
        interruptedLogin = nil; recovery = nil; needsManualSignIn = false
        recoveryContext?.invalidate(); recoveryContext = nil
        startMonitors(api, local, own: own)
        syncAvatars()
    }
    private func applyLobby(_ snapshot: LobbySnapshot, own: TrustedDevice) throws {
        try snapshot.validateRecipient(own)
        if let maintenance {
            guard snapshot.maintenance.revision > maintenance.revision || snapshot.maintenance == maintenance else {
                throw ClientFailure(.invalidResponse)
            }
        }
        if maintenance != snapshot.maintenance {
            maintenance = snapshot.maintenance
            call?.attachments.setMaintenance(snapshot.maintenance.active)
        }
        lobbyUpdate = UUID()
        applyProfile(snapshot.profile)
        if rooms != snapshot.rooms { rooms = snapshot.rooms }
        if invitations != snapshot.invitations { invitations = snapshot.invitations }
    }
    private func acceptDeadline(_ expires: UInt64, started: ContinuousClock.Instant) throws {
        let now = Date().timeIntervalSince1970
        let limit = started + .seconds(60)
        guard now >= 0, Double(expires) > now, ContinuousClock.now < limit else { throw ClientFailure(.authorizationStale) }
        wallExpiry = expires
        expiry = min(limit, .now + .seconds(min(60, Double(expires) - now)))
    }
    func administrator(on connection: APIClient) throws -> TrustedDevice {
        guard api === connection, connection.isOpen, signedIn, isAdmin, let own = authorization?.own
        else { throw ClientFailure(.adminTargetChanged) }
        try checkDeadline()
        return own
    }

    func revokeDevice(_ row: AdminDevice, from expected: DeviceBundle, on connection: APIClient) async throws {
        let signer = try TrustedDevice(expected, connection.native.verify(expected))
        func checkSession() throws {
            try current(connection)
            guard connection.isOpen, signedIn, device?.bundle == expected, authorization?.own == signer,
                  row.account == signer.account, row.id != signer.id, !row.blocked else {
                throw ClientFailure(.identityChanged)
            }
            try checkDeadline()
        }
        try checkSession()
        let auth = try await DeviceIdentityStore.authorize()
        defer { auth.invalidate() }
        try checkSession()
        // The list may include a new child. Bind the reviewed fingerprint to
        // a fresh signed status under the current account's root.
        let target = try await connection.requireCurrent(account: signer.account, device: row.id,
                                                         root: signer.root, fingerprint: row.fingerprint)
        try checkSession()
        let issuer = try DeviceIdentityStore.load(connection.site, account: signer.account, context: auth)
        guard issuer.bundle == expected else { throw ClientFailure(.identityChanged) }
        let statement = try connection.native.revoke(signer: expected, keys: issuer.keys, target: target.bundle)
        try checkSession()
        guard Date().timeIntervalSince1970 < Double(target.expires) else { throw ClientFailure(.authorizationStale) }
        try await connection.post("/revoke", ["device": .bytes(row.id), "statement": .bytes(statement)])
        try connection.recordAuthorization(account: row.account, device: row.id, revision: nil, banned: false, revoked: true)
    }

    var authorizationCurrent: Bool {
        guard let expiry, let wallExpiry else { return false }
        return ContinuousClock.now < expiry && Date().timeIntervalSince1970 < Double(wallExpiry)
    }
    private func checkDeadline() throws {
        guard authorizationCurrent else { throw ClientFailure(.authorizationStale) }
    }
    func becameInactive() {
        inactive = true
        wakeCheck?.cancel()
        // A second lock can suspend a recovery mid-challenge. Discard that
        // attempt, but don't cancel the system prompt when it takes focus.
        guard let saved = interruptedLogin, recovery != nil, !unlockingForRecovery else { return }
        disconnect()
        interruptedLogin = saved
    }

    func enteredBackground() {
        becameInactive()
        call?.cancelPendingMicrophone()
        if unlockingForRecovery || launchContext != nil || openingSavedSite {
            signInManually(ClientFailure(.localUnlockFailed))
        }
        // Keep controls available on an uninterrupted call. A normal wake
        // checks the live tunnel under the cover without rebuilding the UI.
        checkingOnWake = signedIn && call == nil && pairing == nil
    }

    func checkOnWake() {
        let wasInactive = inactive
        inactive = false
        if reconnecting { resumeIfNeeded(); return }
        guard signedIn, let api, let device else { return }
        do { try checkDeadline() } catch { ended(api, error: error); return }
        guard wasInactive else { return }
        // A suspended socket can still look open. Probe it without disturbing
        // a healthy room, its microphone or an in-progress verification.
        wakeCheck?.cancel()
        wakeCheck = Task {
            do {
                if checkingOnWake {
                    try await Self.withRecoveryTimeout(.seconds(4)) { _ = try await api.currentIdentity(device) }
                } else {
                    _ = try await api.currentIdentity(device)
                }
                try current(api)
                try checkDeadline()
                checkingOnWake = false
            } catch { ended(api, error: error) }
        }
    }

    static func transportInterrupted(_ error: any Error) -> Bool {
        if let url = error as? URLError {
            switch url.code {
            case .cancelled, .timedOut, .cannotFindHost, .cannotConnectToHost, .networkConnectionLost,
                 .dnsLookupFailed, .notConnectedToInternet, .internationalRoamingOff, .callIsActive,
                 .dataNotAllowed, .backgroundSessionWasDisconnected: return true
            default: return false
            }
        }
        if (error as NSError).domain == NSPOSIXErrorDomain { return true }
        guard let failure = error as? ClientFailure else { return false }
        return [.networkFailure, .networkTimeout, .networkUnavailable].contains { (code: ClientErrorCode) in
            failure.code == code.rawValue
        } || failure.httpStatus.map { (500...599).contains($0) } == true
    }

    private func ended(_ connection: APIClient, error: any Error) {
        guard api === connection, !Task.isCancelled else { return }
        #if os(macOS)
        // Deletion closes /events as part of the commit. Leave its HTTP/2
        // sibling alive long enough to receive the final response.
        if deletingOn === connection {
            deletionStreamFailure = .capture(error)
            return
        }
        #endif
        #if os(iOS)
        let expired = (error as? ClientFailure) == ClientFailure(.authorizationStale) && !authorizationCurrent
        if signedIn, let device, let previous = connection.loginContinuity, expired || Self.transportInterrupted(error) {
            // Withdraw expired privileges and stop the room before revalidating.
            disconnect()
            failure = nil
            interruptedLogin = InterruptedLogin(site: connection.site, step: .silent(device, previous: previous))
            resumeIfNeeded()
            return
        }
        #endif
        signInManually(.capture(error))
    }

    func signInManually(_ reason: ClientFailure? = nil) {
        disconnect()
        mayResume = false
        needsManualSignIn = true
        failure = reason
    }

    // Bound network waits, including multi-request authorization refreshes.
    // Time spent answering the system prompt is deliberately outside this limit.
    private static func withRecoveryTimeout(_ timeout: Duration, work: @escaping @MainActor @Sendable () async throws -> Void) async throws {
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask { try Task.checkCancellation(); try await work() }
            group.addTask { try await Task.sleep(for: timeout); throw URLError(.timedOut) }
            defer { group.cancelAll() }
            _ = try await group.next()
        }
    }

    private func resumeIfNeeded() {
        guard !inactive, recovery == nil, let saved = interruptedLogin else { return }
        let token = epoch
        recovery = Task {
            do {
                try await networkClock.verify()
                switch saved.step {
                case .silent(let device, let previous):
                    try await Self.withRecoveryTimeout(.seconds(8)) {
                        do { try await self.restore(saved.site, device, previous: previous) }
                        catch {
                            try Task.checkCancellation()
                            guard Self.transportInterrupted(error) else { throw error }
                            self.api?.close(); self.api = nil
                            try await Task.sleep(for: .milliseconds(400))
                            try await self.restore(saved.site, device, previous: previous)
                        }
                    }
                case .unlock(let expected, let previous):
                    try await unlockAndRestore(saved.site, expected: expected, previous: previous)
                }
            } catch {
                guard epoch == token, !Task.isCancelled, reconnecting else { return }
                let expired = error is APIClient.ForgottenLogin
                guard case .silent(let device, let previous) = saved.step,
                      expired || Self.transportInterrupted(error) else {
                    signInManually(.capture(error))
                    return
                }
                // A forgotten login leaves a verified, unauthenticated tunnel.
                // Drop all other connections and the in-memory identity.
                if expired { clearSession() } else { disconnect() }
                interruptedLogin = InterruptedLogin(site: saved.site, step: .unlock(device.bundle, previous: expired ? nil : previous))
                resumeIfNeeded()
            }
        }
    }

    private func restore(_ site: ServerConnection, _ local: LocalDevice, previous: Data) async throws {
        let connection = try await open(site)
        let me = try await conditionalLogin(connection, local, mode: .resume(previous), check: {})
        try await acceptRestoredSession(connection, local, me: me)
    }

    private func unlockAndRestore(_ site: ServerConnection, expected: DeviceBundle, previous: Data?) async throws {
        // Don't prompt while offline or before verifying the original site.
        if api == nil || api?.interrupted == true {
            try await Self.withRecoveryTimeout(.seconds(8)) { _ = try await self.open(site) }
        }
        try Task.checkCancellation()
        guard !inactive, let connection = api else { throw CancellationError() }
        try networkClock.requireReady()
        let context = LAContext()
        recoveryContext = context
        let local: LocalDevice
        do {
            guard try DeviceIdentityStore.selected(site) == expected.account else { throw ClientFailure(.identityChanged) }
            let id = try connection.native.verify(expected).id
            try DeviceIdentityStore.history(site, expected.account).requireAllowed(id)
            _ = try await DeviceIdentityStore.authorize(context, forRecovery: true)
            try current(connection)
            context.interactionNotAllowed = true
            local = try DeviceIdentityStore.load(connection.site, account: expected.account, context: context)
            guard local.bundle == expected, !local.activating, local.pendingRequest == nil else { throw ClientFailure(.identityChanged) }
        } catch {
            try current(connection)
            // The pinned tunnel is still unauthenticated. Keep it so
            // cancellation leads straight to the sign-in options.
            clearSession()
            loadPairingReminder(site)
            needsManualSignIn = true
            failure = .capture(error)
            return
        }
        defer { context.invalidate() }
        try await Self.withRecoveryTimeout(.seconds(15)) {
            try await self.resumeUnlocked(connection, local, previous: previous, context: context, choice: nil)
        }
    }

    /// Never retry a denial or take over someone else's session. Only an
    /// expired marker from /login itself permits a fresh idle-only challenge.
    private func resumeUnlocked(_ connection: APIClient, _ local: LocalDevice, previous: Data?,
                                context: LAContext, choice: SavedSignIn?) async throws {
        func check() throws {
            try current(connection)
            guard try DeviceIdentityStore.selected(connection.site) == local.bundle.account else {
                throw ClientFailure(.identityChanged)
            }
            if let choice, try DeviceIdentityStore.lastSignIn(for: connection.site) != choice {
                throw ClientFailure(.identityChanged)
            }
        }
        try check()
        let me: (name: String, admin: Bool)
        if let previous {
            do {
                me = try await conditionalLogin(connection, local, mode: .resume(previous), check: check)
            } catch is APIClient.ForgottenLogin {
                try check()
                me = try await conditionalLogin(connection, local, mode: .onlyIfIdle, check: check)
            }
        } else {
            me = try await conditionalLogin(connection, local, mode: .onlyIfIdle, check: check)
        }
        try check()
        let own = try TrustedDevice(local.bundle, connection.native.verify(local.bundle))
        try await verifyAuthorization(connection, own: own)
        try await loadSession(connection, local, own: own, me: me, unlock: context, automatic: choice?.enabled)
    }

    private func conditionalLogin(_ connection: APIClient, _ local: LocalDevice, mode: APIClient.LoginMode,
                                  check: () throws -> Void) async throws -> (name: String, admin: Bool) {
        try current(connection)
        let id = try connection.native.verify(local.bundle).id
        try DeviceIdentityStore.history(connection.site, local.bundle.account).requireAllowed(id)
        let challenge = try await connection.loginChallenge(local)
        try current(connection)
        try check()
        return try await connection.finishLogin(local, challenge: challenge, mode: mode)
    }

    private func acceptRestoredSession(_ connection: APIClient, _ local: LocalDevice, me: (name: String, admin: Bool)) async throws {
        try current(connection)
        let own = try TrustedDevice(local.bundle, connection.native.verify(local.bundle))
        try await verifyAuthorization(connection, own: own)
        try await loadSession(connection, local, own: own, me: me)
    }
    private func refreshTrust(_ api: APIClient, _ device: LocalDevice, own: TrustedDevice) async throws {
        await trustUpdates.begin()
        defer { trustUpdates.end() }
        try current(api)
        let started = ContinuousClock.now
        let targets = try await api.statusTargets(own: own)
        try current(api)
        let baseline: TrustBook
        if authorization == nil {
            let response = try await api.post("/sync/get")
            try current(api)
            baseline = try DeviceIdentityStore.acceptBook(response, site: api.site, own: own, key: device.syncKey)
            removed = try DeviceIdentityStore.removals(api.site, own: own)
        } else { baseline = book }
        var result = try await AuthorizationRefresh.read(own: own, core: api.native, pins: baseline,
                                                        targets: { targets }, status: api.checkedStatus)
        try current(api)
        guard result.allowed[own.id]?.bundle == device.bundle else { throw ClientFailure(.identityChanged) }
        let response = try await api.post("/sync/get")
        try current(api); try checkDeadline()
        let fresh = try DeviceIdentityStore.acceptBook(response, site: api.site, own: own, key: device.syncKey)
        try fresh.validate(previous: baseline, identities: result.identities)
        try result.enforceHistory(api.site)
        try acceptDeadline(result.expires, started: started)
        authorization = result
        book = fresh
        updateCallTrust()
    }

    // Only the optional directory read can fall back to a previous snapshot.
    // An incomplete initial login, denial or malformed response is still fatal.
    static func readProfiles(_ api: APIClient, hasSnapshot: Bool) async throws -> [MemberChoice]? {
        let response: CBOR
        do { response = try await api.post("/profiles") }
        catch {
            try Task.checkCancellation()
            guard hasSnapshot, transportInterrupted(error) else { throw error }
            return nil
        }
        return try response.items.map(MemberChoice.init)
    }

    private func refreshProfiles(_ api: APIClient, account: Data) async throws {
        guard let members = try await Self.readProfiles(api, hasSnapshot: signedIn && !profiles.isEmpty) else { return }
        try current(api); try checkDeadline()
        try directory.refresh(members, own: account)
        syncAvatars()
    }

    private func applyProfile(_ profile: MemberChoice) {
        if directory.update(profile) { syncAvatars() }
    }

    private func refreshSavedProfile(_ download: (portrait: SignInPortrait, png: Data)? = nil) {
        guard signedIn, let profile = ownProfile, let api, let own = authorization?.own,
              var choice = savedLogin, choice.scope == DeviceIdentityStore.accountScope(api.site),
              choice.pin == PeerPin(own), choice.pin.account == profile.id else { return }
        choice.refresh(profile)
        if let download {
            guard profile.avatarRevision == download.portrait.revision else { return }
            choice.portrait = download.portrait
        }
        guard choice != savedLogin || download != nil else { return }
        do {
            try DeviceIdentityStore.rememberSignIn(choice, portraitPNG: download?.png)
            savedLogin = choice
        } catch {
            // The directory and sign-in session remain usable without a preview.
            log.record(.account, "savedProfile", outcome: .failed)
        }
    }

    private func syncAvatars() {
        guard signedIn, let api, let device else { return }
        refreshSavedProfile()
        avatars.sync(profiles, own: device.bundle.account, savePortrait: { [weak self, weak api] portrait, png in
            guard let self, let api, self.api === api else { return }
            self.refreshSavedProfile((portrait, png))
        }) { [weak self] ref in
            guard let self, self.signedIn else { throw CancellationError() }
            try self.current(api)
            try self.checkDeadline()
            return try await api.avatar(ref)
        }
    }

    func updateNickname(_ value: String) async throws {
        guard signedIn, let api, let device else { throw ClientFailure(.loginIncomplete) }
        try checkDeadline()
        guard let requested = NicknameInput.value(value) else { throw ClientFailure(.invalid) }
        let response = try await api.post("/profile/name", ["name": .text(requested)])
        try current(api)
        try api.acceptProfile(response, account: device.bundle.account)
    }

    func updateAvatar(_ image: Data?) async throws {
        guard signedIn, let api, let device else { throw ClientFailure(.loginIncomplete) }
        try checkDeadline()
        let profile = try await api.changeAvatar(image, account: device.bundle.account)
        try current(api)
        applyProfile(profile)
    }

    private func updateCallTrust() {
        guard let authorization, let expiry else { return }
        trust = book.friends(identities: authorization.identities, removed: removed)
        revoked = authorization.revoked(in: trust)
        call?.updateTrust(RoomTrust(authorization, friends: trust, pins: book, expires: expiry))
    }

    private func changeBook(version: UInt64? = nil, validate: () throws -> Void,
                            edit: (inout TrustBook) throws -> Void) async throws {
        guard let api, let device, let own = authorization?.own else { throw ClientFailure(.loginIncomplete) }
        await trustUpdates.begin()
        defer { trustUpdates.end() }
        try await api.changeBook(own: own, key: device.syncKey, version: version, check: {
            try self.current(api)
            try self.checkDeadline()
            try validate()
        }, accept: { response in
            guard self.api === api, let directory = self.authorization else { throw CancellationError() }
            do {
                try self.checkDeadline()
                let next = try DeviceIdentityStore.acceptBook(response, site: api.site, own: own, key: device.syncKey)
                try next.validate(previous: self.book, identities: directory.identities)
                if self.book != next {
                    self.book = next
                    self.updateCallTrust()
                }
                return next
            } catch {
                self.ended(api, error: error)
                throw error
            }
        }, edit: edit)
    }

    private func pinBuilt(_ peers: [TrustedDevice], whileCurrent validate: () throws -> Void) async throws {
        func check() throws {
            try validate()
            guard let authorization, peers.allSatisfy({ authorization.allowed[$0.id]?.peer == $0 && book.matches($0) })
            else { throw ClientFailure(.identityChanged) }
        }
        try check()
        if peers.allSatisfy({ book.records[$0.id] != nil }) { return }
        try await changeBook(validate: check) { try $0.pin(peers) }
        try check()
        guard peers.allSatisfy({ book.records[$0.id] != nil }) else { throw ClientFailure(.trustChanged) }
    }

    @discardableResult
    func preflightSwitch(_ request: RoomSwitchRequest) async throws -> APIClient.RoomPreflight {
        guard signedIn, let api else { throw ClientFailure(.loginIncomplete) }
        func check() throws {
            try current(api)
            try checkDeadline()
            try request.validate(current: call?.entry.screen == .call ? call?.chat.admission : nil,
                                 destination: rooms.first { $0.id == request.target.id }, maintenance: maintenance?.active == true)
        }
        try check()
        let checked = try await api.preflight(room: request.target.id, password: request.password)
        try check()
        return checked
    }

    func join(_ room: LobbyRoom, password: String, replacing source: RoomAdmission? = nil,
              makeController: () -> CallController) async throws {
        guard let api, let device, signedIn, joining == nil else { throw ClientFailure(.groupStateChanged) }
        guard maintenance?.active != true else { throw ClientFailure(.maintenance) }
        let attempt = UUID()
        joining = attempt
        defer { if joining == attempt { joining = nil } }
        let checked: APIClient.RoomPreflight?
        if let source {
            // Repeat the preview after confirmation while the old call is
            // still intact. Reserve revalidates this same request on the server.
            checked = try await preflightSwitch(.init(source: source, target: room, password: password))
            guard let call else { throw ClientFailure(.groupStateChanged) }
            try await call.leaveForSwitch(from: source)
        } else {
            guard call == nil else { throw ClientFailure(.groupStateChanged) }
            checked = nil
            await leaving?.value
        }
        try current(api)
        try checkDeadline()
        // Audio preparation and the previous call’s cleanup can outlive the lobby snapshot.
        guard joining == attempt, call == nil, let currentRoom = rooms.first(where: { $0.id == room.id }),
              currentRoom.name == room.name, currentRoom.passwordRequired == room.passwordRequired
        else { throw ClientFailure(.groupStateChanged) }
        // Once the user has tapped, let preflight and reserve resolve capacity
        // and reuse. A lobby update can lag behind this login's own place.
        guard maintenance?.active != true else { throw ClientFailure(.maintenance) }
        let entry: RoomAdmission
        if let checked { entry = try await api.reserve(checked) }
        else { entry = try await api.reserve(room: room.id, password: password) }
        do {
            try current(api)
            try checkDeadline()
            guard joining == attempt, call == nil, let authorization, let expiry else { throw ClientFailure(.groupStateChanged) }
            let session = try GroupSession(api: api, admission: entry, local: device,
                                           trust: RoomTrust(authorization, friends: trust, pins: book, expires: expiry))
            session.memberName = { [weak self] account in
                self?.directory.members.first { $0.id == account }?.name
            }
            session.refreshDirectory = { [weak self, weak api] in
                guard let self, let api else { throw CancellationError() }
                try await self.refreshTrust(api, device, own: authorization.own)
            }
            session.pinBuilt = { [weak self] peers, check in
                guard let self else { throw CancellationError() }
                try await self.pinBuilt(peers, whileCurrent: check)
            }
            let controller = makeController()
            controller.attachments.setMaintenance(maintenance?.active == true)
            call = controller
            controller.onVerificationChange = { [weak self] in self?.checkRoomVerification() }
            controller.onRelease = { [weak self, weak api] result in
                guard let self, let api, self.api === api, signedIn, call == nil, failure == nil else { return }
                if case .failure(let error) = result { failure = error }
            }
            controller.onEnd = { [weak self, weak controller] error in
                guard let self, call === controller else { return }
                leaving = controller?.cleanup
                if pairing?.request?.room != nil { stopPairing() }
                call = nil
                if roomJoin?.roomID == room.id { roomJoin = nil }
                checkRoomVerification()
                if let error { failure = error }
            }
            controller.start(session, openMicrophone: !inactive && roomJoin?.startMuted != true)
        } catch {
            _ = try await Task { try await api.leaveRoom(entry) }.value
            throw error
        }
    }
    private func startMonitors(_ api: APIClient, _ device: LocalDevice, own: TrustedDevice) {
        do {
            certificateExpiry = isAdmin ? try api.native.onlineCertificateExpiry() : nil
        } catch {
            certificateExpiry = nil
            failure = .capture(error)
        }

        func updateCertificateReminder(_ session: ApplicationSession) {
            let reminder = OnlineCertificateReminder(isAdmin: session.isAdmin, expires: session.certificateExpiry, now: .now)
            if session.certificateReminder != reminder { session.certificateReminder = reminder }
        }
        updateCertificateReminder(self)

        monitors.append(Task { [weak self] in
            do {
                let (s, v) = try await api.request("/events", onEvent: { [weak self] event in
                    guard let self else { throw CancellationError() }
                    try self.current(api)
                    try self.applyLobby(LobbySnapshot(event), own: own)
                })
                throw s == 200 ? ClientFailure(.networkFailure) : api.failure(s, v)
            } catch { self?.ended(api, error: error) }
        })
        // A slow /profiles response cannot delay signed authorization or
        // friend sync. Each job has at most one in-flight request sequence.
        monitor(api, every: .seconds(20)) { try await $0.refreshTrust(api, device, own: own) }
        monitor(api, every: .seconds(20)) { try await $0.refreshProfiles(api, account: device.bundle.account) }
        monitor(api, every: .seconds(1)) {
            try $0.checkDeadline()
            updateCertificateReminder($0)
        }
    }

    private func monitor(_ api: APIClient, every interval: Duration,
                         _ refresh: @escaping @MainActor (ApplicationSession) async throws -> Void) {
        monitors.append(Task { [weak self] in
            do {
                var wake = ContinuousClock.now + interval
                while !Task.isCancelled {
                    try await Task.sleep(until: wake, clock: .continuous)
                    guard let self else { return }
                    try current(api)
                    wake = .now + interval
                    try await refresh(self)
                }
            } catch { self?.ended(api, error: error) }
        })
    }

    private func updateInvitationSounds() {
        call?.updateInvitations(activeInvitations.compactMap(\.invitationID))
    }

    private func checkRoomVerification() {
        updateInvitationSounds()
        if let target = busyInvitation?.original.room, call?.verificationTargets.contains(target) != true {
            busyInvitation = nil
        }
        if let target = pairing?.request?.room, call?.verificationTargets.contains(target) != true {
            stopPairing()
            failure = ClientFailure(.verificationEnded)
        }
    }

    private func requireCurrent(_ target: RoomVerification?) throws {
        try checkDeadline()
        if let target, call?.verificationTargets.contains(target) != true { throw ClientFailure(.groupStateChanged) }
    }

    private func freshInvitations(_ api: APIClient, own: LocalDevice) async throws -> [FriendInvitation] {
        let update = lobbyUpdate
        let state = try await LobbySnapshot(api.post("/state"))
        try current(api)
        guard let recipient = authorization?.own, recipient.account == own.bundle.account else { throw ClientFailure(.identityChanged) }
        try state.validateRecipient(recipient)
        // Don't roll back a newer stream update (or any room/profile fields)
        // when the single read returns late. Join/decline still checks the ID.
        if update == lobbyUpdate { invitations = state.invitations }
        return state.invitations
    }

    func verifyFriend(_ selection: VerificationOptions.Request, decline: Bool = false) async throws {
        guard let api, let device, signedIn, pairing == nil, openingFriend == nil else { throw CancellationError() }
        let token = UUID()
        openingFriend = token
        defer { if openingFriend == token { openingFriend = nil } }
        busyInvitation = nil
        let request = selection
        let target = request.room
        guard call?.canVerify == true else { throw ClientFailure(.groupStateChanged) }
        let initialLabel = book.label(request.account)
        guard let initialRecord = book.records[target.peer.id], book.matches(target.peer),
              let bundle = authorization?.allowed[target.peer.id]?.bundle else { throw ClientFailure(.identityChanged) }
        func check() throws {
            try current(api)
            guard openingFriend == token, pairing == nil else { throw CancellationError() }
            try requireCurrent(target)
            guard book.records[target.peer.id] == initialRecord, book.label(request.account) == initialLabel,
                  authorization?.allowed[target.peer.id]?.bundle == bundle else { throw ClientFailure(.trustChanged) }
        }
        try check()
        if request.invitationID != nil {
            let fresh = try await freshInvitations(api, own: device)
            try check()
            guard fresh.contains(where: { request.accepting($0) == request }) else { throw ClientFailure(.verificationEnded) }
        }
        if decline {
            guard let id = request.invitationID else { throw ClientFailure(.verificationEnded) }
            try await api.post("/sas/decline", ["id": .bytes(id)])
            try current(api)
            invitations.removeAll { $0.id == id }
            return
        }
        do {
            let p = try await DevicePairingSession.verifyFriend(api, own: device, request: request)
            do {
                try check()
                p.initialLabel = initialLabel
                p.initialRecord = initialRecord
                p.roomLabelDraft = trust.devices.first { $0.device.account == target.peer.account }?.label
                p.peerBundle = bundle
                try begin(p)
            } catch { p.cancel(); throw error }
        } catch let error as ClientFailure where request.invitationID == nil && error == ClientFailure(.verificationPeerBusy, httpStatus: 409) {
            let fresh = try await freshInvitations(api, own: device)
            try check()
            busyInvitation = VerificationOptions.Conflict(request, invitations: fresh)
        }
    }

    func begin(_ p: DevicePairingSession) throws {
        try current(p.api)
        guard pairing == nil else { p.cancel(); throw CancellationError() }
        busyInvitation = nil
        pairingCollapsed = false
        pairing = p
        pairExpiry = Task {
            do { try await Task.sleep(until: p.deadline, clock: .continuous) } catch { return }
            if pairing === p { stopPairing(); failure = ClientFailure(.identityExpired) }
        }
        handshake = Task {
            do {
                try await p.exchange()
                try await p.watchFriendCancellation()
            } catch {
                if pairing === p && !Task.isCancelled { failure = .capture(error); stopPairing() }
            }
        }
    }
    func stopPairing(_ expected: DevicePairingSession? = nil) {
        if let expected, pairing !== expected { return }
        openingFriend = nil
        busyInvitation = nil
        pairExpiry?.cancel(); pairExpiry = nil; handshake?.cancel(); handshake = nil
        pairing?.cancel(); pairing = nil; pairingCollapsed = false; replacingFingerprint = nil
    }
    func confirmPairing(friendLabel: String? = nil, candidateContext: LAContext = LAContext(), replacing: Data? = nil) async throws {
        guard let p = pairing, let api, p.phase == .comparing else { throw ClientFailure(.loginIncomplete) }
        do {
            try await confirm(p, api: api, friendLabel: friendLabel, candidateContext: candidateContext, replacing: replacing)
        } catch {
            stopPairing(p)
            throw error
        }
    }

    private func confirm(_ p: DevicePairingSession, api: APIClient, friendLabel: String?,
                         candidateContext: LAContext, replacing: Data?) async throws {
        if p.isDevicePairing { try networkClock.requireReady() }
        let namedFriend = try p.friend?.named(friendLabel ?? "")
        // The candidate's confirmation MAC releases the issuer to sign. Obtain
        // presence first and keep that context for the eventual Keychain save.
        let auth = p.candidateID != nil ? try await DeviceIdentityStore.authorize(candidateContext) : nil
        defer { auth?.invalidate() }
        try current(api); guard pairing === p else { throw CancellationError() }
        var approved = PairingSlots()
        if let attempt = try p.checkedCandidate() {
            try networkClock.requireReady()
            guard let auth else { throw ClientFailure(.localUnlockFailed) }
            guard try canStage(api, account: attempt.account, replacing: replacing, auth: auth) else { return }
            approved = try DeviceIdentityStore.pairingSlots(attempt, site: api.site, context: auth)
            try DeviceIdentityStore.rememberAttempt(attempt, site: api.site)
            pairingAttempt = attempt; pairingSaved = nil
        }
        let target = p.request?.room
        if let target {
            try requireCurrent(target)
            guard p.friend == target.peer else { throw ClientFailure(.groupStateChanged) }
        }
        // Confirmation resumes normal message reads, which also observe cancellation.
        handshake?.cancel(); handshake = nil
        let result = try await p.confirm(replacing: approved)
        try current(api); guard pairing === p else { throw CancellationError() }
        switch result {
        case .issued: break
        case .trusted(let verified):
            guard let target, let namedFriend, namedFriend.device == verified, let own = authorization?.own else {
                throw MLSError.rejected
            }
            let friend = try FriendDevice(verified, label: namedFriend.label, platform: call?.platform(target.peerEntry) ?? "")
            func check() throws {
                try current(api)
                guard pairing === p, p.deadline > .now, authorization?.allowed[verified.id]?.bundle == p.peerBundle
                else { throw ClientFailure(.verificationEnded) }
                try requireCurrent(target)
            }
            try await changeBook(validate: check) { next in
                guard next.records[verified.id] == p.initialRecord else { throw ClientFailure(.trustChanged) }
                try next.verify(friend, previousLabel: p.initialLabel)
            }
            try check()
            guard let saved = book.records[verified.id], saved.label == friend.label, saved.platform == friend.platform
            else { throw ClientFailure(.trustChanged) }
            if removed[verified.id] == verified.fingerprint {
                removed = try DeviceIdentityStore.setRemoved(false, peer: verified, site: api.site, own: own)
                updateCallTrust()
            }
        case .pickup(let ticket):
            guard let auth else { throw ClientFailure(.localUnlockFailed) }
            // The bearer claim has a separate lifetime from the SAS exchange.
            // Make it recoverable before the first request, even on process exit.
            try DeviceIdentityStore.hold(ticket, site: api.site, context: auth)
            pairingAttempt = ticket.attempt
            stopPairing(p)
            try await collect(ticket, api: api, auth: auth)
            return
        }
        stopPairing(p)
    }
    func forget(_ peer: TrustedDevice) async throws {
        guard let api else { throw ClientFailure(.loginIncomplete) }
        await trustUpdates.begin()
        defer { trustUpdates.end() }
        try current(api)
        try checkDeadline()
        guard let own = authorization?.own, trust.devices.contains(where: { $0.device == peer }) else {
            throw ClientFailure(.trustChanged)
        }
        removed = try DeviceIdentityStore.setRemoved(true, peer: peer, site: api.site, own: own)
        if pairing?.request?.room.peer == peer { stopPairing() }
        openingFriend = nil
        updateCallTrust()
    }

    func rename(_ peer: FriendDevice, to label: String) async throws {
        try await changeBook(validate: {
            // This runs again after the verified read-back, when the label
            // has changed. TrustBook.rename checks the old label before PUT.
            guard self.trust.devices.contains(where: { $0.device == peer.device }) else {
                throw ClientFailure(.trustChanged)
            }
        }) { try $0.rename(peer, to: label) }
    }

    var cleanupCandidates: [TrustedDevice] {
        guard let authorization, authorizationCurrent else { return [] }
        let protected = protectedDevices
        return book.records.compactMap { id, record in
            guard !record.verified, !protected.contains(id), let peer = authorization.allowed[id]?.peer,
                  book.matches(peer) else { return nil }
            return peer
        }.sorted { $0.id.lexicographicallyPrecedes($1.id) }
    }

    private var protectedDevices: Set<Data> {
        var result = call?.protectedDevices ?? []
        result.formUnion(removed.keys)
        if let peer = pairing?.request?.room.peer { result.insert(peer.id) }
        return result
    }

    var blacklisted: [TrustedDevice] { authorization.map { Array($0.denied.values) } ?? [] }
    func isBanned(_ peer: TrustedDevice) -> Bool { authorization?.bannedAccounts.contains(peer.account) == true }
    func isRevoked(_ peer: TrustedDevice) -> Bool { authorization?.revokedDevices.contains(peer.id) == true }

    func previewCleanup(_ peers: [TrustedDevice]) -> TrustBook.Cleanup? {
        guard authorizationCurrent, peers.allSatisfy({ authorization?.allowed[$0.id]?.peer == $0 }) else { return nil }
        return book.cleanup(peers, protected: protectedDevices)
    }

    func forgetSeen(_ preview: TrustBook.Cleanup) async throws {
        try await changeBook(version: preview.version, validate: {
            let protected = self.protectedDevices
            guard preview.peers.allSatisfy({ self.authorization?.allowed[$0.id]?.peer == $0 && !protected.contains($0.id) })
            else { throw ClientFailure(.trustChanged) }
        }) { try $0.forget(preview, protected: self.protectedDevices) }
    }

    #if os(macOS)
    func deleteAccount(_ own: TrustedDevice, on connection: APIClient) async throws {
        func checkSession() throws {
            try current(connection)
            guard signedIn, connection.isOpen, ownDevice == own, device?.bundle.account == own.account,
                  pairing == nil else { throw ClientFailure(.identityChanged) }
            try checkDeadline()
        }
        guard !busy else { throw ClientFailure(.tunnelBusy) }
        try checkSession()
        busy = true
        defer {
            if api === connection { busy = false }
            if deletingOn === connection {
                deletingOn = nil
                if api === connection, let error = deletionStreamFailure { signInManually(error) }
                deletionStreamFailure = nil
            }
        }
        let context = try await DeviceIdentityStore.authorize(purpose: "验证身份以永久删除当前站点账号")
        defer { context.invalidate() }
        try checkSession()
        let local = try DeviceIdentityStore.load(connection.site, account: own.account, context: context)
        guard local.bundle == device?.bundle else { throw ClientFailure(.identityChanged) }
        let challenge = try await connection.accountDeletionChallenge()
        try checkSession()
        let mac = try connection.native.loginMAC(bundle: local.bundle, keys: local.keys, challenge: challenge)
        deletingOn = connection
        do {
            try await connection.submitAccountDeletion(mac: mac)
        } catch let error as ClientFailure where error == ClientFailure(.accountDeletionUncertain) {
            guard api === connection else { return }
            defaults.set(true, forKey: Self.disarmedKey)
            automaticLogin = false
            signInManually()
            accountDeletionNotice = .uncertain
            return
        }
        guard api === connection else { return }
        defaults.set(true, forKey: Self.disarmedKey)
        defaults.removeObject(forKey: Self.invitationKey)
        disconnect()
        invite = ""
        failure = nil
        do {
            try DeviceIdentityStore.removeDeletedAccount(own, site: connection.site, context: context)
            accountDeletionNotice = .deleted
        } catch {
            accountDeletionNotice = .localCleanupIncomplete
        }
    }
    #endif

    func logout() async {
        // Retire the local session first. A simultaneous stream failure or
        // wake must not start recovery while the logout reply is in flight.
        defaults.set(true, forKey: Self.disarmedKey)
        try? DeviceIdentityStore.discardLoginMarker()
        if var choice = savedLogin {
            choice.enabled = false
            try? DeviceIdentityStore.rememberSignIn(choice)
            savedLogin = choice
        }
        automaticLogin = false
        let connection = api
        api = nil
        disconnect()
        guard let connection else { return }
        await Task {
            _ = try? await connection.post("/logout")
            connection.close()
        }.value
    }
}
