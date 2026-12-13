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
    private(set) var certificateReminder: OnlineCertificateReminder?
    var ownProfile: MemberChoice? { profiles.first { $0.id == device?.bundle.account } }
    var name: String { ownProfile?.name ?? "" }
    private(set) var rooms = [LobbyRoom]()
    private(set) var maintenance: LobbyMaintenance?
    private var directory = MemberDirectory()
    var profiles: [MemberChoice] { directory.members }
    let avatars = MemberAvatars()
    private(set) var trust = FriendList(version: 0, devices: [])
    private(set) var invitations = [FriendInvitation]()
    private(set) var revoked = Set<Data>()
    private(set) var receipt: Enrollment.Receipt?
    private(set) var pairingAttempt: PairingAttempt?
    private(set) var pairingSaved: Bool?
    private(set) var replacingFingerprint: Data?
    private(set) var call: CallController?
    struct RoomJoin: Equatable {
        let roomID: String
        private let id = UUID()
    }
    private(set) var roomJoin: RoomJoin?
    private(set) var cancellingJoin = false
    @ObservationIgnored private var joining: UUID?
    @ObservationIgnored private var leaving: Task<Void, Never>?
    private var authorization: AuthorizationRefresh?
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
    // Only the untouched link loaded at process launch can resume automatically.
    // Editing, scanning or opening a URL always requires an explicit connection.
    private var mayResume = true
    private var openingSavedSite = false
    var resumingLaunch: Bool { openingSavedSite || (mayResume && !invite.isEmpty) }
    private(set) var needsManualSignIn = false
    var invite: String { didSet { mayResume = false; needsManualSignIn = false } }

    private static let invitationKey = "v6-selected-invitation"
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
            guard self.invite == saved else { return }
            try await self.connect()
            if let api = self.api, try DeviceIdentityStore.selected(api.site) != nil { try await self.login() }
        }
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
            let site = try ServerConnection(invite: input)
            _ = try await open(site)
            loadPairingReminder(site)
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
        certificateReminder = nil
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
        let connection = try await loginConnection(api)
        try await begin(DevicePairingSession.requestDevice(connection))
    }
    func selectLocalAccount(_ account: Data, on connection: APIClient) throws {
        guard api === connection, !signedIn, !busy, !reconnecting, pairing == nil, draft == nil else {
            throw CancellationError()
        }
        try DeviceIdentityStore.select(account, site: connection.site)
        receipt = nil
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
        recovery?.cancel(); recovery = nil; interruptedLogin = nil
        recoveryContext?.invalidate(); recoveryContext = nil
        wakeCheck?.cancel(); wakeCheck = nil; checkingOnWake = false
        for task in monitors { task.cancel() }; monitors.removeAll()
        stopPairing()
        joining = nil
        call?.leave()
        authorization = nil
        signedIn = false; isAdmin = false; device = nil; draft = nil
        certificateReminder = nil
        expiry = nil; wallExpiry = nil; rooms = []; maintenance = nil; directory = MemberDirectory(); invitations = []
        avatars.reset()
        revoked = []; trust = FriendList(version: 0, devices: []); receipt = nil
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
            receipt = nil
            throw error
        }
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
        receipt = nil
        self.draft = submission
        do {
            let confirmed = try await submission.submit(api)
            try current(api)
            receipt = confirmed
            self.draft = nil
        } catch let error as ClientFailure {
            try current(api)
            if error == ClientFailure(.registrationRejected) {
                try DeviceIdentityStore.finishPending(api.site, device: local, context: auth)
                self.draft = nil
            } else {
                self.draft?.handleFormRejection(error)
            }
            throw error
        }
    }
    private func current(_ connection: APIClient) throws {
        try Task.checkCancellation()
        guard api === connection else { throw CancellationError() }
    }
    func login(paired: PairingAttempt? = nil) async throws {
        let span = log.begin(.account, "login")
        do {
            try await signIn(paired: paired)
            // A missing pairing candidate returns to the reminder without signing in.
            log.finish(span, .account, "login", error: signedIn ? nil : ClientFailure(.deviceIdentityRequired))
        } catch {
            log.finish(span, .account, "login", error: error)
            throw error
        }
    }
    private func signIn(paired: PairingAttempt?) async throws {
        guard let previous = api, let account = try paired?.account ?? DeviceIdentityStore.selected(previous.site) else { throw ClientFailure(.deviceIdentityRequired) }
        try await networkClock.verify()
        try current(previous)
        let auth = try await DeviceIdentityStore.authorize(); defer { auth.invalidate() }
        try networkClock.requireReady()
        let api = try await loginConnection(previous)
        let pending = try DeviceIdentityStore.pending(api.site, account: account, context: auth)
        var d: LocalDevice
        if let paired {
            // A crash between staging and updating the selected account can
            // leave complete keys. Never report a different login as this pair.
            guard pairingAttempt == paired else { throw ClientFailure(.identityChanged) }
            if let pending, try api.native.verify(pending.bundle).id == paired.device { d = pending }
            else if let saved = try DeviceIdentityStore.saved(api.site, account: account, context: auth),
                    try api.native.verify(saved.bundle).id == paired.device { d = saved }
            else { pairingSaved = false; return }
            pairingSaved = true
        } else {
            d = try pending ?? DeviceIdentityStore.load(api.site, account: account, context: auth)
        }
        receipt = nil
        func challengeFor(_ local: LocalDevice) async throws -> Data {
            let id = try api.native.verify(local.bundle).id
            try DeviceIdentityStore.history(api.site, account).requireAllowed(id)
            return try await api.loginChallenge(local) { confirmed in
                try current(api)
                receipt = confirmed
            }
        }
        let challenge: Data
        do { challenge = try await challengeFor(d) }
        catch let error as ClientFailure {
            try current(api)
            guard paired == nil, let pending else { throw error }
            let rejected = error == ClientFailure(.registrationRejected)
            let unsent = error == ClientFailure(.applicationNotReceived)
            if rejected { try DeviceIdentityStore.finishPending(api.site, device: pending, context: auth) }
            // A denial for a staged identity need not affect the saved device.
            // Its own history and fresh KEM challenge still have to pass.
            let denied = pending.pendingRequest == nil && error == ClientFailure(.denied, httpStatus: 403)
            let revokedChild = pending.bundle.chain.count > 1 && error == ClientFailure(.identityBlacklisted)
            guard !pending.activating, rejected || unsent || error == ClientFailure(.registrationPending) || denied || revokedChild,
                  let original = try DeviceIdentityStore.saved(api.site, account: account, context: auth) else {
                if unsent { draft = try Enrollment(resumingUnsent: pending) }
                throw error
            }
            d = original
            challenge = try await challengeFor(d)
        }
        try current(api)
        let cert = try api.native.verify(d.bundle)
        do {
            try DeviceIdentityStore.history(api.site, account).requireAllowed(cert.id)
            let me = try await api.finishLogin(d, challenge: challenge)
            let own = TrustedDevice(d.bundle, cert)
            try await verifyAuthorization(api, own: own)
            d.application = nil
            if pending?.bundle == d.bundle {
                try DeviceIdentityStore.save(d, site: api.site, context: auth)
                try DeviceIdentityStore.finishPending(api.site, device: d, context: auth)
            } else if paired != nil {
                try DeviceIdentityStore.select(account, site: api.site)
            }
            try await loadSession(api, d, own: own, me: me)
            if pairingAttempt == PairingAttempt(account: account, device: cert.id) {
                do { try dismissPairingAttempt() } catch { failure = .capture(error) }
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
                             me: (name: String, admin: Bool)) async throws {
        try await refreshTrust(api, local, own: own)
        try await refreshProfiles(api, account: local.bundle.account)
        let snapshot = try await LobbySnapshot(api.post("/state"))
        try current(api); try checkDeadline()
        try networkClock.requireReady()
        try applyLobby(snapshot, account: local.bundle.account)
        isAdmin = me.admin
        signedIn = true; device = local; receipt = nil
        interruptedLogin = nil; recovery = nil; needsManualSignIn = false
        recoveryContext?.invalidate(); recoveryContext = nil
        startMonitors(api, local, own: own)
        syncAvatars()
    }
    private func applyLobby(_ snapshot: LobbySnapshot, account: Data) throws {
        guard snapshot.profile.id == account else { throw ClientFailure(.invalidResponse) }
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
    func dismissPairingAttempt() throws {
        guard let api else { throw ClientFailure(.loginIncomplete) }
        try DeviceIdentityStore.rememberAttempt(nil, site: api.site)
        pairingAttempt = nil; pairingSaved = nil
    }
    private func acceptDeadline(_ expires: UInt64, started: ContinuousClock.Instant) throws {
        let now = Date().timeIntervalSince1970
        let limit = started + .seconds(60)
        guard now >= 0, Double(expires) > now, ContinuousClock.now < limit else { throw ClientFailure(.authorizationStale) }
        wallExpiry = expires
        expiry = min(limit, .now + .seconds(min(60, Double(expires) - now)))
    }
    private var authorizationCurrent: Bool {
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
        if unlockingForRecovery {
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
        try await recoverLogin(connection, local, mode: .resume(previous))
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
            context.invalidate()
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
        try await Self.withRecoveryTimeout(.seconds(15)) {
            // Even after Face ID, never take over another device's login.
            if let previous {
                do { return try await self.recoverLogin(connection, local, mode: .resume(previous)) }
                catch is APIClient.ForgottenLogin { /* Recheck that the account is still idle below. */ }
            }
            try await self.recoverLogin(connection, local, mode: .onlyIfIdle)
        }
    }

    private func recoverLogin(_ connection: APIClient, _ local: LocalDevice, mode: APIClient.LoginMode) async throws {
        try current(connection)
        let id = try connection.native.verify(local.bundle).id
        try DeviceIdentityStore.history(connection.site, local.bundle.account).requireAllowed(id)
        let challenge = try await connection.loginChallenge(local)
        try current(connection)
        let me = try await connection.finishLogin(local, challenge: challenge, mode: mode)
        try await acceptRestoredSession(connection, local, me: me)
    }

    private func acceptRestoredSession(_ connection: APIClient, _ local: LocalDevice, me: (name: String, admin: Bool)) async throws {
        try current(connection)
        let own = try TrustedDevice(local.bundle, connection.native.verify(local.bundle))
        try await verifyAuthorization(connection, own: own)
        try await loadSession(connection, local, own: own, me: me)
    }
    private func refreshTrust(_ api: APIClient, _ device: LocalDevice, own: TrustedDevice) async throws {
        let started = ContinuousClock.now
        var result = try await AuthorizationRefresh.read(own: own, core: api.native,
                                                        targets: { try await api.post("/status/targets") }, status: api.checkedStatus)
        // A signed denial takes effect before ancillary profile and sync I/O.
        try current(api); try checkDeadline(); try acceptDeadline(result.expires, started: started)
        try result.enforceHistory(api.site)
        authorization = result
        updateCallTrust()
        let requestedVersion = trust.version
        let contacts = try await api.post("/sync/get")
        try acceptFriends(contacts, api: api, local: device, requestedVersion: requestedVersion)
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

    private func syncAvatars() {
        guard signedIn, let api, let device else { return }
        avatars.sync(profiles, own: device.bundle.account) { [weak self] ref in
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

    // Check the active connection, persist the accepted version and update
    // room trust together on the main actor, without another suspension.
    private func acceptFriends(_ response: CBOR, api: APIClient, local: LocalDevice, requestedVersion: UInt64) throws {
        try current(api); try checkDeadline()
        do {
            let version = try response.field("version").number
            // A later read/edit may already have installed a higher verified
            // version. Still reject a rollback below the floor at request time.
            guard version >= requestedVersion else { throw ClientFailure(.authorizationStale) }
            if version < trust.version { return }
            trust = try DeviceIdentityStore.acceptFriends(response, site: api.site, local: local)
        } catch {
            // An edit must fail closed just like a refresh if the new list
            // cannot be verified or persisted. The cached list may grant more.
            ended(api, error: error)
            throw error
        }
        updateCallTrust()
    }

    private func updateCallTrust() {
        guard let authorization, let expiry else { return }
        revoked = authorization.revoked(in: trust)
        call?.updateTrust(RoomTrust(authorization, friends: trust, expires: expiry))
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
                                           trust: RoomTrust(authorization, friends: trust, expires: expiry))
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
            controller.start(session)
        } catch {
            _ = try await Task { try await api.leaveRoom(entry) }.value
            throw error
        }
    }
    private func startMonitors(_ api: APIClient, _ device: LocalDevice, own: TrustedDevice) {
        let certificateExpiry: Date?
        do {
            certificateExpiry = isAdmin ? try api.native.onlineCertificateExpiry() : nil
        } catch {
            certificateExpiry = nil
            failure = .capture(error)
        }

        func updateCertificateReminder(_ session: ApplicationSession) {
            let reminder = OnlineCertificateReminder(isAdmin: session.isAdmin, expires: certificateExpiry, now: .now)
            if session.certificateReminder != reminder { session.certificateReminder = reminder }
        }
        updateCertificateReminder(self)

        monitors.append(Task { [weak self] in
            do {
                let (s, v) = try await api.request("/events", onEvent: { [weak self] event in
                    guard let self else { throw CancellationError() }
                    try self.current(api)
                    try self.applyLobby(LobbySnapshot(event), account: device.bundle.account)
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

    private func checkRoomVerification() {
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
        guard state.profile.id == own.bundle.account else { throw ClientFailure(.invalidResponse) }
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
        // Directory and QR actions can also complete a waiting pair.
        var request = selection
        if selection.room == nil, let target = call?.verificationTargets.first(where: { selection.matches($0.peer) }) {
            request = .init(account: selection.account, pin: selection.pin, room: target, invitationID: selection.invitationID)
        }
        func check() throws {
            try current(api)
            guard openingFriend == token, pairing == nil else { throw CancellationError() }
            try requireCurrent(request.room)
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
        if let attempt = try p.checkedCandidate() {
            try networkClock.requireReady()
            guard let auth else { throw ClientFailure(.localUnlockFailed) }
            guard try canStage(api, account: attempt.account, replacing: replacing, auth: auth) else { return }
            try DeviceIdentityStore.rememberAttempt(attempt, site: api.site)
            pairingAttempt = attempt; pairingSaved = nil
        }
        let target = p.request?.room ?? p.friend.flatMap { peer in call?.verificationTargets.first { $0.peer == peer } }
        if let target {
            try requireCurrent(target)
            guard let call, p.friend == target.peer else { throw ClientFailure(.groupStateChanged) }
            try await call.requireSave(target, exchange: p.id)
            try current(api)
            guard pairing === p else { throw CancellationError() }
        }
        // Confirmation resumes normal message reads, which also observe cancellation.
        handshake?.cancel(); handshake = nil
        let result = try await p.confirm()
        try current(api); guard pairing === p else { throw CancellationError() }
        switch result {
        case .issued: break
        case .trusted(let verified):
            guard let namedFriend, namedFriend.device == verified else { throw MLSError.rejected }
            try requireCurrent(target)
            try await updateFriend(.verify(namedFriend), pairing: p, target: target)
            try current(api); guard pairing === p else { throw CancellationError() }
            if let target {
                guard let call else { throw ClientFailure(.groupStateChanged) }
                try call.saved(target, exchange: p.id)
            }
        case .child(let d):
            guard let auth else { throw ClientFailure(.localUnlockFailed) }
            // Only a fully verified and opened bundle is eligible for login.
            // Keep the previous working identity until login and status succeed.
            // The exchange above suspended. Do not replace a different pending
            // identity that appeared after the user confirmed this fingerprint.
            guard try canStage(api, account: d.bundle.account, incoming: d, replacing: replacing, auth: auth) else {
                throw ClientFailure(.identityChanged)
            }
            try DeviceIdentityStore.stage(d, site: api.site, context: auth)
            receipt = nil
            pairingSaved = true
        }
        stopPairing()
    }
    func forget(_ peer: TrustedDevice) async throws {
        try await updateFriend(.remove(peer))
    }
    func rename(_ peer: FriendDevice, to label: String) async throws {
        try await updateFriend(.rename(peer, label))
    }
    private func updateFriend(_ edit: FriendList.Edit, pairing expected: DevicePairingSession? = nil,
                              target: RoomVerification? = nil) async throws {
        guard let api, let device else { throw MLSError.rejected }
        // A fresh read may already remove a peer. Apply it even if the
        // subsequent edit conflicts, fails validation or loses its reply.
        let requestedVersion = trust.version
        let response = try await api.post("/sync/get")
        try acceptFriends(response, api: api, local: device, requestedVersion: requestedVersion)
        if let expected {
            guard pairing === expected else { throw CancellationError() }
            try requireCurrent(target)
        }
        let base = trust
        let updated = try await api.putFriend(edit, local: device, base: base)
        try acceptFriends(updated, api: api, local: device, requestedVersion: base.version + 1)
    }
    func logout() async {
        // Retire the local session first. A simultaneous stream failure or
        // wake must not start recovery while the logout reply is in flight.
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
