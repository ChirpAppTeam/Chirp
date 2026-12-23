import ChirpMLS
import Combine
import Foundation

@MainActor final class CallController: ObservableObject {
    let entry = RoomEntry()
    @Published private(set) var phase: CallPhase = .idle
    @Published private(set) var chat = RoomChat()
    // Publish transitions for SwiftUI, but read expiring evidence against the
    // current clock even when a redraw beats the scheduled expiry callback.
    @Published private var displayedRequests = [WaitingRequest]()
    var requests: [WaitingRequest] { group?.requests ?? [] }
    var ownRequest: WaitingRequest? { requests.first { $0.id == group?.admission.entry } }
    var joinDelayReason: LocalizedMessage? {
        guard let request = ownRequest else { return nil }
        if group?.retryingRequest == request.id && (request.status == .queued || request.status == .preparing) {
            return "上次密钥协商未完成，房间会自动重试。"
        }
        return request.delayReason
    }
    var verificationTargets: [RoomVerification] { group?.verificationTargets ?? [] }
    var protectedDevices: Set<Data> { group?.protectedDevices ?? [] }
    func platform(_ entry: Data) -> String? { group?.members.first { $0.entry == entry }?.platform }
    var onVerificationChange: (() -> Void)?
    @Published private(set) var members = [CallMember]()
    @Published private var displayedSecurity = RoomSecurity()
    var security: RoomSecurity { group?.security ?? .init() }
    @Published private(set) var openingOnEntry = false
    @Published private(set) var isMuted = true
    private var lastReport: RoomAudioStatus?
    var wantsMicrophone: Bool { openingOnEntry || !isMuted }
    var isAdmitted: Bool { attached && !closed }
    var canVerify: Bool { isConnected && audioInterruption == nil && security.level != .unsafe }
    var canSwitchRooms: Bool { !closed && entry.screen == .call && group != nil }
    var encryptedHere: Bool { canVerify && !recoveringVoice }
    var localEntry: Data? { group?.admission.entry }
    @Published private(set) var playback = CallPlayback()
    var listening: Bool { playback.listening }
    @Published private(set) var audioInterruption: CallAudioInterruption?
    @Published private(set) var error: ClientFailure?
    let attachments: RoomAttachmentController
    private(set) var cleanup: Task<Void, Never>?
    private let media: any CallMedia
    private let requestMicrophoneAccess: @MainActor () async -> Bool
    private var group: GroupSession?
    private var connecting: Task<Void, Never>?
    private var recoveryNotice: Task<Void, Never>?
    @Published private var recoveringVoice = false
    private var resuming: Task<Void, Never>?
    private var sending: Task<Void, Error>?
    private var attached = false
    private var connectionFinished = false
    private let audioReadyTimeout: Duration
    private var waitingForAudio: Task<Void, Never>?
    @Published private(set) var audioStartDelayed = false
    private var presence = RoomPresenceTracker()
    private let sounds: RoomPresenceSounds
    private var warningID: UUID?
    private var participants = [CallMediaParticipant]()
    private var closed = false
    var onEnd: ((ClientFailure?) -> Void)?
    var onRelease: ((Result<ReleasedPlace, ClientFailure>) -> Void)?
    var isConnected: Bool { phase == .active && group?.permitted == true && media.isConnected }
    // The active roster stays identifiable during a same-roster permit renewal.
    // Availability to send is checked separately, including at sealing time.
    var chatAudience: RoomAudience? { group?.audience }
    var recipients: [CallMember] {
        guard chatAudience != nil else { return [] }
        return members.filter { $0.identity != .own }
    }
    var canSendChat: Bool { isConnected && chat.canSend }
    var canSendAttachment: Bool { isConnected && (group?.entries.count ?? 0) > 1 && chat.pendingID == nil }
    private var attachmentAudience: AttachmentAudience? {
        guard isConnected, let group, let id = group.active, let context = group.audience else { return nil }
        return AttachmentAudience(groupID: id, context: context)
    }
    var canResumeAudio: Bool { audioInterruption == .needsUser }
    var isMicrophoneEnabled: Bool { media.isMicrophoneEnabled && audioInterruption == nil }

    let audio: CallAudioController
    private let presetDefaults: UserDefaults
    @Published private(set) var audioPreset: AudioPreset
    @Published private(set) var isChangingAudioPreset = false
    private enum PresetState { case pending, confirmed, unconfirmed }
    @Published private var presetState = PresetState.pending
    var audioPresetNeedsRetry: Bool { presetState == .unconfirmed }
    var audioProcessingStatus: LocalizedMessage {
        if isMuted { return "麦克风已静音，下次开麦时确认预设。" }
        if isChangingAudioPreset || changingMicrophone { return "正在确认音频预设…" }
        switch presetState {
        case .pending: return "正在确认音频预设…"
        case .confirmed: return "已生效：\(audioPreset.title)"
        case .unconfirmed: return "尚未确认预设生效，可以重新应用。"
        }
    }
    var hasSession: Bool { group != nil }
    // Absorb the same short permit gap as the voice recovery notice. Keep
    // this strictly presentational: isConnected and send checks stay live.
    var isSwitchingKeys: Bool {
        entry.screen == .call && media.isConnected && audioInterruption == nil && !recoveringVoice && group?.switchingKeys == true
    }
    var showsConnectionWarning: Bool { !isConnected && !isSwitchingKeys }
    var rotationStatus: RoomRotationStatus {
        guard let group else { return .unavailable }
        return isConnected || isSwitchingKeys ? group.rotationDisplay : group.rotationStatus
    }
    var isBusy: Bool { phase != .idle && phase != .active }
    var isChangingMicrophone: Bool { changingMicrophone }
    private var canPrepareMicrophone: Bool {
        guard entry.screen == .call, media.isConnected, let group else { return false }
        return group.canPrepareMicrophone
    }
    private var microphoneAction: MicrophoneAction? {
        guard !closed else { return nil }
        if openingOnEntry && attached { return .mute }
        return .available(isMuted: isMuted, connected: canPrepareMicrophone, interrupted: audioInterruption != nil,
                          changingPreset: isChangingAudioPreset, changingMicrophone: changingMicrophone)
    }
    var canToggleMicrophone: Bool { microphoneAction != nil }
    var status: LocalizedMessage {
        if encryptedHere { return "端到端加密已就绪" }
        if isSwitchingKeys { return "正在换钥" }
        return recoveringVoice ? "正在恢复语音" : "安全连接更新中"
    }
    var canChangeAudioPreset: Bool { !closed && !isBusy && !changingMicrophone && !isChangingAudioPreset && !audio.hasPendingWork }

    func changeAudioPreset(to next: AudioPreset) async throws {
        guard canChangeAudioPreset else { throw ClientFailure(.groupStateChanged) }
        isChangingAudioPreset = true
        defer { isChangingAudioPreset = false }
        let live = !isMuted && isMicrophoneEnabled
        do {
            try await media.applyAudioPreset(next, microphoneEnabled: live)
            guard !closed else { throw CancellationError() }
            audioPreset = next
            presetState = live && !isMuted && isMicrophoneEnabled ? .confirmed : .pending
            next.save(to: presetDefaults)
        } catch {
            guard !closed else { throw CancellationError() }
            // Applying the SDK options and observing the capture processor are
            // separate steps. Restore both, even if the caller was cancelled.
            // Neither applying nor restoring a preset ever unmutes a track.
            let restored = await Task { [self] in
                guard !closed else { throw CancellationError() }
                let confirm = !isMuted && isMicrophoneEnabled
                try await media.applyAudioPreset(audioPreset, microphoneEnabled: confirm)
                return confirm
            }.result
            guard !closed else { throw CancellationError() }
            switch restored {
            case .success(let live): presetState = live && !isMuted && isMicrophoneEnabled ? .confirmed : .pending
            case .failure: presetState = .unconfirmed
            }
            throw error
        }
    }

    init(media: any CallMedia,
         audio: CallAudioController = CallAudioController(hardware: nil),
         cache: AttachmentCache = .shared, sounds: RoomPresenceSounds? = nil,
         audioReadyTimeout: Duration = .seconds(8), presetDefaults: UserDefaults = .standard,
         requestMicrophoneAccess: @escaping @MainActor () async -> Bool = { await MicrophoneAuthorization.request() }) {
        self.audioReadyTimeout = audioReadyTimeout
        self.presetDefaults = presetDefaults
        self.audioPreset = .load(from: presetDefaults)
        self.sounds = sounds ?? RoomPresenceSounds()
        attachments = RoomAttachmentController(cache: cache)
        self.audio = audio
        self.media = media
        self.requestMicrophoneAccess = requestMicrophoneAccess
        media.setVoiceActivation(audio.voiceActivation.control)
        #if os(macOS)
        applyPlaybackVolume(audio.playbackPercent)
        audio.onPlaybackChange = { [weak self] in self?.applyPlaybackVolume($0) }
        self.sounds.setOutputDeviceID(audio.devices.outputID == "system" ? nil : audio.devices.outputID)
        audio.onOutputChange = { [weak self] id in
            guard let self, !closed else { return }
            self.sounds.setOutputDeviceID(id)
            do { try self.media.setOutputDeviceID(id) }
            catch { self.error = .capture(error, fallback: .audioDeviceChangeFailed) }
        }
        #endif
        audio.onMembershipSoundsChange = { [weak self] enabled in
            guard let self, !closed, !enabled else { return }
            presence.discardJoin()
            self.sounds.silenceMembership()
        }
        audio.onSystemEvent = { [weak self] in self?.event(.audioSystem($0)) }
    }

    func start(_ session: GroupSession, openMicrophone: Bool) {
        guard !closed, group == nil else { return }
        phase = .securing
        group = session
        openingOnEntry = openMicrophone
        chat.begin(session.admission)
        session.securityChanged = { [weak self] level in self?.announce(level) }
        session.localAudio = { [weak self] in self?.localAudio }
        session.changed = { [weak self] in try self?.update() }
        session.failed = { [weak self] error in
            guard let self else { return }
            let failure = ClientFailure.capture(error, fallback: .v6Verification)
            // A closed stream cannot tell expiry from removal. Do not claim
            // that a waiting applicant was speaking or that a specific timer fired.
            let ended: [ClientErrorCode] = [.groupUnavailable, .groupStateChanged, .denied]
            if !attached, ended.contains(where: { $0.rawValue == failure.code }) {
                leave(ClientFailure(.joinEnded))
            } else { leave(failure) }
        }
        session.received = { [weak self] peer, file, data in try self?.receive(peer, file: file, data: data) }
        session.start()
    }

    func updateTrust(_ trust: RoomTrust) {
        group?.updateTrust(trust)
    }

    // Arm before a changed callback can install the next capture window.
    // The gate also expires independently of audio output and the main actor.
    private func announce(_ level: RoomSecurity.Level) {
        guard !closed, group != nil else { return }
        let audible = listening && audioInterruption == nil && media.isConnected
        guard level == .limited else {
            if audible { sounds.security(.restored) }
            return
        }
        presence.discardJoin()
        let id = UUID()
        warningID = id
        media.suppressMicrophone(until: .now + .milliseconds(300))
        let release = { [weak self] in
            guard let self, !closed, warningID == id else { return }
            warningID = nil
            media.suppressMicrophone(until: nil)
        }
        if audible { sounds.security(.limited, acknowledge: release) }
        else { release() }
    }

    func updateInvitations(_ ids: [Data]) {
        guard !closed, entry.screen == .call else { return }
        sounds.invitations(ids, audible: listening && canVerify)
    }

    private func reportAudio() {
        let current = localAudio
        if current != lastReport {
            lastReport = current
            group?.audioChanged()
        }
    }

    private var localAudio: RoomAudioStatus? {
        guard isConnected else { return nil }
        let off = isMuted || audioInterruption != nil
        guard off || (!changingMicrophone && isMicrophoneEnabled) else { return nil }
        return RoomAudioStatus(microphone: !off, listening: listening && audioInterruption == nil)
    }

    private func refreshMembers() {
        guard let group else { return }
        reportAudio()
        guard attached else { return }
        let reports = group.audioReports
        let next = group.members.map { member in
            let identity = group.identity(for: member)
            let report = reports?[member.entry.hexString]
            return CallMember(member, identity: identity, participants: participants,
                              audio: identity == .own ? localAudio : report?.status, expires: report?.expires)
        }
        guard next != members else { return }
        members = next
        changePlayback { $0.retainMembers(members) }
    }

    private func update() throws {
        guard let group, !closed else { return }
        // Apply withdrawals to the audio threads before publishing UI changes.
        try media.update(group)
        let latestSecurity = group.security, latestRequests = group.requests
        if displayedSecurity != latestSecurity { displayedSecurity = latestSecurity }
        if displayedRequests != latestRequests { displayedRequests = latestRequests }
        if !group.permitted || audioInterruption != nil { participants.removeAll() }
        if !group.permitted || audioInterruption != nil || group.awaitingSwitch || reception.sample?.round != group.active {
            reception.reset()
        }
        if group.active != nil && !attached {
            attached = true
            attachments.begin(login: group.api, admission: group.admission, authorize: { [weak self] in
                guard let self else { throw CancellationError() }; try await self.authorizeTransfer()
            }, audience: { [weak self] in
                guard let audience = self?.attachmentAudience else { throw ClientFailure(.groupStateChanged) }
                return audience
            }, announce: { [weak self] descriptor in
                guard let self else { throw CancellationError() }
                // Text typed during file preparation shares the same chain.
                // Let its submission finish before spending another step.
                while let sending {
                    _ = await sending.result
                    try await authorizeTransfer()
                }
                try Task.checkCancellation()
                var file = try descriptor()
                defer { file.clearKey() }
                guard let group = self.group, canSendAttachment, let round = group.active,
                      group.audience == file.info.audience else {
                    throw ClientFailure(.recipientsChanged)
                }
                return try send(group, round: round, file: file)
            })
            connecting = Task {
                do {
                    await audio.refresh()
                    try Task.checkCancellation()
                    try await media.connect(api: group.api, admission: group.admission)
                    connectionFinished = true
                    try update()
                } catch { if !closed { leave(.capture(error, fallback: .voiceConnectionFailed)) } }
            }
        }
        let connected = group.permitted && media.isConnected
        entry.update(admitted: attached,
                     ready: connected && connectionFinished && audioInterruption == nil && media.isAudioReady)
        let next: CallPhase = switch entry.screen {
        case .negotiating, .connecting: .securing
        case .call: connected ? .active : .securing
        }
        if phase != next { phase = next }
        // Consume the intent once. An interruption, manual cancellation,
        // denial or subsequent re-key must never request a second unmute.
        if openingOnEntry && isConnected && audioInterruption == nil && !changingMicrophone {
            #if os(macOS)
            // Starting voice processing can stop and restart the already warm output.
            sounds.waitingForEntryMicrophone = true
            #endif
            changeMicrophone(.unmute)
        }
        watchAudioStart(waiting: entry.screen == .connecting && connected && connectionFinished && audioInterruption == nil)
        updateRecoveryNotice(waiting: entry.screen == .call && group.waitingForMediaPermit && audioInterruption == nil)
        refreshMembers()
        if chat.isReady != isConnected { chat.isReady = isConnected }
        confirmPresence()
        onVerificationChange?()
        updateAttachmentPolicy()
    }

    private func updateAttachmentPolicy() {
        let policy = AttachmentNetworkPolicy.forCall(phase: phase, tracks: reception.sample?.tracks ?? [])
        if policy != attachments.networkPolicy { attachments.updatePolicy(policy) }
    }

    private func updateRecoveryNotice(waiting: Bool) {
        guard waiting else {
            recoveryNotice?.cancel()
            recoveryNotice = nil
            if recoveringVoice { recoveringVoice = false }
            return
        }
        guard recoveryNotice == nil else { return }
        let showAt = ContinuousClock.now + .milliseconds(MediaPermit.refreshMS)
        recoveryNotice = Task { [weak self] in
            do { try await Task.sleep(until: showAt, clock: .continuous) } catch { return }
            guard !Task.isCancelled else { return }
            self?.recoveringVoice = true
        }
    }

    private func confirmPresence() {
        guard let group else { return }
        let audible = listening && audioInterruption == nil
        // Reservations and candidate rounds can change the visible list before
        // cutover. Only a permitted roster establishes or advances the baseline.
        guard isConnected else { return }
        let changes = presence.confirm(Set(group.entries.map(\.hexString)), localIdentity: group.admission.entryID,
                                       level: security.level)
        guard audible, audio.membershipSounds else { presence.discardJoin(); return }
        for sound in changes { sounds.enqueue(sound, expiresAt: sound == .joined ? presence.joinDeadline : nil) }
    }

    private let reception = CallReception()

    private func watchAudioStart(waiting: Bool) {
        guard waiting else {
            waitingForAudio?.cancel()
            waitingForAudio = nil
            if audioStartDelayed { audioStartDelayed = false }
            return
        }
        guard waitingForAudio == nil else { return }
        waitingForAudio = Task { [weak self, audioReadyTimeout] in
            do { try await Task.sleep(for: audioReadyTimeout) } catch { return }
            guard let self, !closed, entry.screen == .connecting, !Task.isCancelled else { return }
            audioStartDelayed = true
        }
    }

    func audioDelayed(for member: CallMember) -> Bool {
        listening && audioInterruption == nil && group?.permitted == true &&
            reception.delayed.contains(member.id) && playback.volume(for: member)?.isMuted == false
    }

    var delayedAudioMembers: [CallMember] { members.filter { audioDelayed(for: $0) } }

    func retryAudio(for entryID: String? = nil) {
        guard !closed, isConnected || audioStartDelayed, let sample = reception.sample,
              sample.round == group?.active, sample.isCurrent(at: .now) else { return }
        let entries = Set(delayedAudioMembers.map(\.id).filter { entryID == nil || $0 == entryID })
        guard !entries.isEmpty else { return }
        reception.retrying(entries)
        media.retryAudio(for: entries)
    }

    func receivedTracks(for entryID: String, at now: ContinuousClock.Instant = .now) -> [CallTrackDiagnostic] {
        guard isConnected, audioInterruption == nil, listening, let group, !group.awaitingSwitch, let round = group.active,
              let member = members.first(where: { $0.id == entryID }), member.identity.isPeer else { return [] }
        return reception.sample?.tracks(for: entryID, round: round, at: now) ?? []
    }

    private func authorizeTransfer() async throws {
        // A switch and its first permit arrive on separate HTTP/2 streams.
        // Keep the sealed transfer paused while that grant is in flight.
        while let group, !group.stopped, !group.permitted {
            try await Task.sleep(for: .milliseconds(50))
        }
        try Task.checkCancellation()
        try requirePermit()
    }
    private func requirePermit() throws {
        guard !closed, group?.permitted == true else { throw ClientFailure(.groupStateChanged) }
    }
    func leave(_ failure: ClientFailure? = nil) { _ = endCall(failure) }

    func leaveForSwitch(from source: RoomAdmission) async throws {
        guard source == chat.admission, let withdrawal = endCall(nil) else { throw ClientFailure(.groupStateChanged) }
        await cleanup?.value
        _ = try await withdrawal.value
    }

    private func endCall(_ failure: ClientFailure?) -> Task<ReleasedPlace, Error>? {
        guard !closed else { return nil }
        closed = true
        watchAudioStart(waiting: false)
        updateRecoveryNotice(waiting: false)
        microphoneChanges.cancel()
        media.invalidate()
        sounds.stop()
        resuming?.cancel()
        connecting?.cancel()
        sending?.cancel()
        let withdrawal = group?.withdraw()
        group = nil
        attachments.end()
        chat.end()
        members.removeAll()
        reception.reset()
        playback = CallPlayback()
        displayedRequests.removeAll()
        displayedSecurity = RoomSecurity()
        openingOnEntry = false
        phase = .idle
        isMuted = true
        audioInterruption = nil
        cleanup = Task { [media, onRelease] in
            let stop = Task { await media.stop() }
            if let withdrawal {
                let result = await withdrawal.result.mapError { ClientFailure.capture($0) }
                onRelease?(result)
            }
            await stop.value
        }
        onEnd?(failure)
        return withdrawal
    }

    func event(_ event: CallMediaEvent) {
        guard !closed else { return }
        switch event {
        case .disconnected, .reconnecting, .reconnected:
            leave(ClientFailure(attached && entry.screen != .call ? .voiceConnectionFailed : .voiceDisconnected))
        case .failed(let failure): leave(failure)
        case .microphonePermissionRevoked:
            changeMicrophone(.mute, reason: ClientFailure(.microphonePermissionRequired))
        case .participants(let list): participants = list
        case .trackDiagnostics(let sample, let subscriptionFailed):
            if let group, group.permitted, !group.awaitingSwitch, let round = group.active,
               sample.round == round, listening, audioInterruption == nil {
                // Late subscription failures must match the live round just
                // like successful samples before they can affect admission.
                if subscriptionFailed && attached && entry.screen != .call {
                    leave(ClientFailure(.voiceConnectionFailed))
                    return
                }
                reception.record(sample, continuingFrom: group.continuousFrom)
            } else if sample.round == nil || group?.permitted != true {
                reception.reset()
            }
            // During entry a newly muted or removed publication can unblock
            // readiness. In an active call the media and roster are unchanged.
            if entry.screen == .call {
                updateAttachmentPolicy()
                return
            }
        case .audioSystem(.routeChanged): break
        case .audioSystem(.systemSleep):
            if group != nil { leave(ClientFailure(.voiceDisconnected)) }
            return
        case .audioSystem:
            sounds.stop()
            resuming?.cancel()
            media.suspendAudio()
            if wantsMicrophone || changingMicrophone { changeMicrophone(.mute) }
            audioInterruption = .needsUser
        case .audioStatus(let selected, let confirmed):
            guard !isMuted, isMicrophoneEnabled, !isChangingAudioPreset, selected == audioPreset else { return }
            let next: PresetState = confirmed ? .confirmed : .unconfirmed
            if presetState != next { presetState = next }
            return
        case .connected, .audioReady: break
        }
        do { try update() } catch { leave(.capture(error, fallback: .audioEncryptionFailed)) }
    }

    func resumeAudio() {
        guard !closed, canResumeAudio else { return }
        audioInterruption = .resuming
        resuming = Task {
            do {
                try Task.checkCancellation()
                try await media.resumeAudio()
                guard !closed, !Task.isCancelled else { return }
                audioInterruption = nil
                presence.resynchronize()
                try update()
            }
            catch {
                guard !closed, !Task.isCancelled else { return }
                audioInterruption = .needsUser
                self.error = .capture(error)
            }
        }
    }
    private let microphoneChanges = MicrophoneChanges()
    @Published private var changingMicrophone = false
    func dismissError() { error = nil }

    #if os(iOS)
    func switchOutput(to output: CallAudioOutput) async {
        guard !closed, audio.devices.alternateBuiltInOutput == output else { return }
        do { try await audio.preferOutput(output) }
        catch { self.error = .capture(error, fallback: .audioDeviceChangeFailed) }
    }
    #endif

    func toggleMicrophone() {
        guard let action = microphoneAction else { return }
        changeMicrophone(action)
    }

    /// A second shortcut or a delayed button action must never turn the mic on.
    func muteIfNeeded() {
        guard microphoneAction == .mute else { return }
        changeMicrophone(.mute)
    }

    func cancelPendingMicrophone() {
        guard !closed, openingOnEntry || (changingMicrophone && !isMuted) else { return }
        changeMicrophone(.mute)
    }

    func muteForWindowClose() {
        guard !closed, changingMicrophone || wantsMicrophone else { return }
        changeMicrophone(.mute)
    }

    private func changeMicrophone(_ action: MicrophoneAction, reason: ClientFailure? = nil) {
        openingOnEntry = false
        changingMicrophone = true
        if presetState != .pending { presetState = .pending }
        microphoneChanges.apply(action, to: media, authorize: { [weak self] in
            guard let self else { throw CancellationError() }
            guard await requestMicrophoneAccess() else { throw ClientFailure(.microphonePermissionRequired) }
            guard canPrepareMicrophone else { throw ClientFailure(.groupStateChanged) }
        }, permitted: { [weak self] in
            self?.canPrepareMicrophone == true && self?.audioInterruption == nil
        }, finish: { [weak self] failure in
            guard let self else { return }
            changingMicrophone = false
            if failure != nil { isMuted = true }
            // The latest change also finishes a cancelled or denied entry unmute.
            sounds.waitingForEntryMicrophone = false
            refreshMembers()
            error = failure ?? reason
        })
        // A mute closes the frame gate synchronously, before publishing the switch.
        isMuted = action == .mute
        refreshMembers()
    }

    private func changePlayback(_ edit: (inout CallPlayback) -> Void) {
        guard !closed else { return }
        var next = playback
        edit(&next)
        guard next != playback else { return }
        playback = next
        media.setPlayback(next)
    }

    #if os(macOS)
    private func applyPlaybackVolume(_ percent: Int) {
        guard !closed else { return }
        sounds.setPlaybackVolume(percent)
        changePlayback { $0.playbackPercent = percent }
    }
    #endif

    func setMemberVolume(_ percent: Double, for id: String) {
        changePlayback { $0.setVolume(percent, for: id, in: members) }
    }

    func toggleListening() {
        guard !closed else { return }
        reception.reset()
        changePlayback { $0.listening.toggle() }
        updateAttachmentPolicy()
        refreshMembers()
        if listening { presence.resynchronize() }
        else { sounds.stop() }
        confirmPresence()
    }
    func setChatDraft(_ text: String, entryID: String) {
        let bound = group?.permitted == true || isSwitchingKeys ? chatAudience : nil
        chat.setDraft(text, entryID: entryID, audience: bound)
    }

    func currentAuthor(of message: ChatMessage) -> CallMember? {
        guard let group, let scope = message.scope, let audience = group.audience,
              scope.audience.sid == audience.sid, scope.audience.session == audience.session,
              scope.author.id == message.sender, scope.author.identity.isPeer,
              group.activeMembers.contains(where: scope.author.matches),
              let member = members.first(where: { $0.id == message.sender }),
              member.identity.fingerprint == scope.author.fingerprint else { return nil }
        return member
    }
    func markChatRead(through id: String) {
        guard chat.unreadCount > 0 else { return }
        chat.markRead(through: id)
    }
    func restoreFailedChat(_ id: UUID, entryID: String) { chat.restoreFailed(id, entryID: entryID) }

    @discardableResult func sendChat(to displayed: RoomAudience?, review: DraftReview? = nil) -> Bool {
        guard canSendChat, let group, let round = group.active else { return false }
        guard let displayed, group.audience == displayed,
              review?.matches(chat.draft, audience: displayed) ?? (chat.draftAudience == displayed) else {
            chat.recipientsChanged()
            return false
        }
        // Freeze the draft, chain step and round in the button action. Only
        // the HTTP submission can race a later roster or another edit.
        do {
            _ = try send(group, round: round, file: nil)
            return true
        } catch {
            if !closed { self.error = .capture(error, fallback: .chatSendFailed) }
            return false
        }
    }

    // Once sealed, text and file descriptors spend the same ordered chain.
    // Only leaving the call can cancel this request. Cancelling the upload
    // or clearing the file cache must not discard its delivery receipt.
    private func send(_ group: GroupSession, round: String, file: AttachmentDescriptor?) throws -> Task<Void, Error> {
        try requirePermit()
        let (id, packet): (UUID, Data)
        do {
            let scope = try group.chatScope(sender: group.admission.entry)
            (id, packet) = try chat.prepare(core: group.core, file: file, scope: scope)
        }
        catch MLSError.unavailable {
            leave(ClientFailure(.v6Verification))
            throw MLSError.unavailable
        }
        let submission = Task {
            do {
                try Task.checkCancellation()
                _ = try await group.api.group(group.admission, "chat", round: round, fields: ["data": .bytes(packet)])
                guard !closed else { throw CancellationError() }
                sending = nil
                chat.finish(id, succeeded: true)
            } catch {
                sending = nil
                chat.finish(id, succeeded: false)
                if !closed { await group.sendFailed(in: round) }
                throw error
            }
        }
        sending = submission
        return submission
    }
    private func receive(_ peer: RoomMember, file: Bool, data: Data) throws {
        guard let group, let audience = group.audience else { throw MLSError.rejected }
        let sender = peer.entry.hexString
        let scope = try group.chatScope(sender: peer.entry)
        let identity = scope.author.identity
        guard scope.author.matches(peer), identity.isPeer else { throw MLSError.rejected }
        if file {
            guard chat.admission == group.admission else { throw MLSError.rejected }
            var descriptor = try AttachmentDescriptor(packet: data, audience: audience, room: group.admission.roomID, sender: sender)
            defer { descriptor.clearKey() }
            guard try attachments.receive(descriptor) else { return }
            try chat.receive(sender: sender, identity: identity, text: "", attachment: descriptor.info, scope: scope)
        } else {
            guard let text = String(data: data, encoding: .utf8) else { throw MLSError.invalid }
            try chat.receive(sender: sender, identity: identity, text: text, attachment: nil, scope: scope)
        }
    }
}
