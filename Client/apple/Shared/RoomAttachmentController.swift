import Foundation
import Combine
import CryptoKit
import UniformTypeIdentifiers

struct AttachmentAudience: Sendable, Equatable { let groupID: String; let context: RoomAudience }

struct AttachmentSelection: Identifiable, Equatable {
    let id = UUID()
    let revision: UUID
    let audience: RoomAudience

    func isCurrent(revision: UUID, audience: RoomAudience?) -> Bool {
        self.revision == revision && self.audience == audience
    }
}
struct AttachmentPreview: Identifiable {
    let info: AttachmentInfo
    let image: AttachmentImage
    var id: String { info.id }
}

/// Work belongs to this admission, never to a row or preview's lifetime.
@MainActor
final class RoomAttachmentController: ObservableObject {
    typealias TransportFactory = @MainActor @Sendable (APIClient, RoomAdmission, AttachmentBandwidth) -> any AttachmentServing
    // Fetch the key synchronously only when the chat can seal this file.
    // A returned task owns the sealed request until its receipt arrives.
    typealias Announce = @MainActor (@MainActor () throws -> AttachmentDescriptor) async throws -> Task<Void, Error>
    private struct Outgoing {
        enum Publication { case preparing, reserving, reserved, sealed, confirmed }
        let info: AttachmentInfo
        var thumbnail: Data?
        var publication = Publication.preparing
        var cancellationRequested = false
        var reservationAttempted: Bool { publication != .preparing }
        var unpublished: Bool { publication != .sealed && publication != .confirmed }
    }
    private struct Download {
        let id: UUID
        let automatic: Bool
        let task: Task<Void, Error>
    }
    private let cache: AttachmentCache
    private let log: ClientLog
    private let makeTransport: TransportFactory
    init(cache: AttachmentCache = .shared, log: ClientLog = .shared, makeTransport: @escaping TransportFactory = {
        AttachmentTransport(api: $0, admission: $1, bandwidth: $2)
    }) { self.cache = cache; self.log = log; self.makeTransport = makeTransport }

    @Published private(set) var states: [String: AttachmentTransferState] = [:]
    @Published private(set) var isSending = false
    @Published private(set) var error: ClientFailure?
    @Published private(set) var revision = UUID()
    @Published private(set) var selectionRevision = UUID()
    @Published private(set) var maintenanceActive = false
    @Published private(set) var networkPolicy: AttachmentNetworkPolicy = .normal
    @Published var preview: AttachmentPreview?
    func dismissError() { error = nil }
    private var login: APIClient?
    private var lease: AttachmentLease?
    private var admission: RoomAdmission?
    private var transport: (any AttachmentServing)?
    private var bandwidth = AttachmentBandwidth()
    private var authorize: (@Sendable () async throws -> Void)?
    private var audience: (@MainActor () throws -> AttachmentAudience)?
    private var announce: Announce?
    private var infos: [String: AttachmentInfo] = [:]
    private var outgoing: [String: Outgoing] = [:]
    private var sending: Task<Void, Never>?
    private var sendingID: String?
    private var sendingJob = UUID()
    private var downloads: [String: Download] = [:]
    private var cancellations: [String: Task<Void, Never>] = [:]
    private var watcher: Task<Void, Never>?
    private var subscription: AttachmentEventSubscription?
    private var refresh: Task<Void, Never>?
    private var refreshRequested = false
    private var lastCatalog: (revision: UInt64, started: ContinuousClock.Instant)?
    private var hiddenSince: [String: ContinuousClock.Instant] = [:]
    private var receipts: [String: (job: UUID, task: Task<Void, Never>)] = [:]

    var unpublished: [AttachmentInfo] {
        outgoing.values.filter(\.unpublished).map(\.info).sorted { $0.id < $1.id }
    }

    func setMaintenance(_ active: Bool) {
        guard active != maintenanceActive else { return }
        maintenanceActive = active
        if active {
            selectionRevision = UUID()
            // A reservation already submitted may have succeeded. Continue with
            // that exact file, including publishing its descriptor or retrying it.
            if isSending, sendingID.flatMap({ outgoing[$0] })?.reservationAttempted != true {
                cancelActiveSend()
            }
            for record in outgoing.values where !record.reservationAttempted {
                discardUnpublished(record.info)
            }
        } else if error?.code == ClientErrorCode.maintenance.rawValue {
            error = nil
        }
    }

    func begin(login: APIClient, admission: RoomAdmission,
               authorize: @escaping @Sendable () async throws -> Void,
               audience: @escaping @MainActor () throws -> AttachmentAudience,
               announce: @escaping Announce) {
        end()
        self.login = login; self.admission = admission
        self.authorize = authorize; self.audience = audience; self.announce = announce
        createTransport()
    }

    private func createTransport() {
        guard let login, let admission else { return }
        bandwidth = AttachmentBandwidth()
        transport = makeTransport(login, admission, bandwidth)
        updatePolicy(networkPolicy)
        do { lease = try cache.begin(); startEvents() } catch { self.error = ClientFailure(.attachmentCacheFailed) }
    }

    private func stop() {
        // Revoke synchronously before canceling requests or scheduling cleanup.
        if let lease { cache.end(lease) }; lease = nil
        let ids = outgoing.values.filter { states[$0.info.id]?.remoteState?.isUploaded != true }.map { $0.info.id }
        if let transport, !ids.isEmpty { Task { await transport.reportCancellation(ids) } }
        transport?.close(); transport = nil
        sendingJob = UUID(); sending?.cancel(); sending = nil; sendingID = nil
        for download in downloads.values { download.task.cancel() }; downloads.removeAll()
        for cancellation in cancellations.values { cancellation.cancel() }; cancellations.removeAll()
        watcher?.cancel(); watcher = nil; subscription?.cancel(); subscription = nil
        refresh?.cancel(); refresh = nil; refreshRequested = false
        lastCatalog = nil; hiddenSince.removeAll()
        for receipt in receipts.values { receipt.task.cancel() }; receipts.removeAll()
        infos.removeAll(); outgoing.removeAll(); states.removeAll()
        preview = nil; isSending = false; error = nil; revision = UUID(); selectionRevision = UUID()
    }

    func end() {
        stop()
        login = nil; admission = nil; authorize = nil; audience = nil; announce = nil
    }

    func cacheWasCleared() {
        // Keep text and voice, but give new files a new lease and request session.
        stop(); createTransport()
    }

    func updatePolicy(_ policy: AttachmentNetworkPolicy) {
        networkPolicy = policy
        let bandwidth = bandwidth
        Task { await bandwidth.update(policy) }
    }

    func available(_ info: AttachmentInfo) -> Bool { lease?.contains(info.id) == true }

    /// False means the authenticated file could not be kept locally. Protocol errors throw.
    func receive(_ descriptor: AttachmentDescriptor) throws -> Bool {
        let info = descriptor.info
        guard let admission, info.roomID == admission.roomID, info.sender != admission.entryID else {
            throw ClientFailure(.attachmentInvalid)
        }
        if let failure = try AttachmentLease.receive(descriptor, in: lease, existing: infos) {
            error = ClientFailure(failure)
            return false
        }
        infos[info.id] = info
        states[info.id] = AttachmentTransferState()
        startEvents(); requestSnapshot()
        return true
    }

    @discardableResult func send(source: URL, selection: AttachmentSelection) -> Bool {
        log.record(.attachment, "selectFile")
        return send(selection) { lease, admission, context in
            try await attachmentWork { try Self.prepareFile(source: source, lease: lease, admission: admission, context: context) }
        }
    }
    @discardableResult func send(photo: AttachmentPhotoSource, selection: AttachmentSelection) -> Bool {
        log.record(.attachment, "selectPhoto")
        return send(selection) { lease, admission, context in try await photo.prepare(lease: lease, admission: admission, context: context) }
    }

    /// Consume provider files synchronously: their URLs expire when the callback returns.
    nonisolated static func prepareFile(source: URL, lease: AttachmentLease, admission: RoomAdmission, context: RoomAudience,
                                        contentType: UTType? = nil, name: String? = nil) throws -> AttachmentDescriptor {
        try lease.check()
        let scoped = source.startAccessingSecurityScopedResource()
        defer { if scoped { source.stopAccessingSecurityScopedResource() } }
        let attributes = try FileManager.default.attributesOfItem(atPath: source.path)
        guard attributes[.type] as? FileAttributeType == .typeRegular,
              let size = (attributes[.size] as? NSNumber)?.int64Value,
              size >= 0 else { throw ClientFailure(.attachmentInvalid) }
        guard size <= AttachmentInfo.maxFileBytes else { throw ClientFailure(.attachmentTooLarge) }
        let type = contentType ?? UTType(filenameExtension: source.pathExtension)
        var mime = type?.preferredMIMEType ?? "application/octet-stream"
        if size > AttachmentInfo.maxImageBytes, mime.hasPrefix("image/") {
            mime = "application/octet-stream"
        }
        let id = UUID().uuidString.replacingOccurrences(of: "-", with: "").lowercased()
        var metadata = AttachmentInfo(audience: context, id: id, roomID: admission.roomID, sender: admission.entryID,
            name: name ?? source.lastPathComponent, mimeType: mime, size: size, digest: String(repeating: "0", count: 96),
            hasThumbnail: AttachmentInfo.previewImageTypes.contains(mime))
        guard metadata.isValid else { throw ClientFailure(.attachmentInvalid) }
        var key = SymmetricKey(size: .bits256).withUnsafeBytes { Data($0) }
        defer { key.resetBytes(in: 0..<key.count) }
        try lease.register(metadata, key: key)
        var prepared = false
        defer { if !prepared { lease.discard(metadata) } }
        metadata = try AttachmentCrypto.encrypt(source: source, info: metadata, lease: lease)
        var thumbnail: Data?
        if metadata.hasThumbnail {
            var plaintext = try AttachmentImages.thumbnail(source: source)
            defer { plaintext.resetBytes(in: 0..<plaintext.count) }
            let encrypted = try AttachmentCrypto.thumbnail(plaintext, info: metadata, lease: lease, decrypt: false)
            let url = try lease.url(id, thumbnail: true)
            try lease.withKey(id) { _ in try encrypted.write(to: url, options: .atomic) }
            thumbnail = encrypted
        }
        prepared = true
        return AttachmentDescriptor(info: metadata, key: key, thumbnail: thumbnail)
    }

    private func send(_ selection: AttachmentSelection,
                      prepare: @escaping @Sendable (AttachmentLease, RoomAdmission, RoomAudience) async throws -> AttachmentDescriptor) -> Bool {
        guard !maintenanceActive else { error = ClientFailure(.maintenance); return false }
        guard !isSending, outgoing.count < 16 else { error = ClientFailure(.attachmentBusy); return false }
        guard infos.count < RoomChat.maxMessages else { error = ClientFailure(.attachmentQuota); return false }
        guard let lease, let admission, let audience else {
            error = ClientFailure(.attachmentUnavailable)
            return false
        }
        do {
            guard selection.isCurrent(revision: selectionRevision, audience: try audience().context) else {
                throw ClientFailure(.recipientsChanged)
            }
        } catch { self.error = .capture(error); return false }
        let token = revision, job = UUID()
        sendingJob = job; isSending = true; error = nil
        sending = Task { [weak self] in
            guard let self else { return }
            defer { finishSending(job) }
            do {
                var descriptor = try await prepare(lease, admission, selection.audience)
                // The lease already owns the key. No copy is needed to reserve
                // a file or to wait behind another message.
                descriptor.clearKey()
                var retained = false
                defer { if !retained { lease.discard(descriptor.info) } }
                try check(token, job: job); try lease.check()
                infos[descriptor.info.id] = descriptor.info
                outgoing[descriptor.info.id] = Outgoing(info: descriptor.info, thumbnail: descriptor.thumbnail)
                states[descriptor.info.id] = AttachmentTransferState(phase: .reserving, cached: true, outgoing: true)
                sendingID = descriptor.info.id; retained = true
                startEvents()
                try await sendPrepared(descriptor.info.id, token: token, job: job)
            } catch {
                guard revision == token, sendingJob == job else { return }
                if let id = sendingID { await failSending(id, error: error, token: token) }
                else if !(error is CancellationError) { self.error = ClientFailure.capture(error, fallback: .attachmentTransferFailed) }
            }
        }
        return true
    }

    private func sendPrepared(_ id: String, token: UUID, job: UUID) async throws {
        guard let lease, let transport, let authorize, let audience, let announce, let record = outgoing[id],
              !record.cancellationRequested else { throw CancellationError() }
        try await authorize(); try check(token, job: job); try lease.check()
        if record.unpublished {
            let beforePublish = try audience()
            guard beforePublish.context == record.info.audience else {
                throw ClientFailure(.recipientsChanged)
            }
            outgoing[id]?.publication = .reserving
            let remote = try await transport.create(record.info, round: beforePublish.groupID)
            try check(token, job: job); try lease.check(); try apply(remote)
            requestSnapshot()
            try remote.requireActive()
            outgoing[id]?.publication = .reserved
            // Reservation may straddle a rotation. Wait out a permit gap, then
            // check the exact original devices before releasing the file key.
            try await authorize(); try check(token, job: job); try lease.check()
            let current = try audience()
            guard current.context == record.info.audience else {
                throw ClientFailure(.recipientsChanged)
            }
            let submission = try await announce {
                try lease.withKey(id) { key in
                    AttachmentDescriptor(info: record.info, key: key.withUnsafeBytes { Data($0) }, thumbnail: record.thumbnail)
                }
            }
            // The chat row now owns the controls. A failed submission may
            // have reached some peers and must never republish this key.
            objectWillChange.send()
            outgoing[id]?.publication = .sealed
            outgoing[id]?.thumbnail = nil
            try await submission.value
            try check(token, job: job); try lease.check()
            outgoing[id]?.publication = .confirmed
        }
        states[id]?.phase = .uploading
        let remote = try await transport.upload(record.info, lease: lease, authorize: authorize) { [weak self] progress in
            await self?.update(id, progress: progress, token: token, job: job, upload: true)
        }
        try check(token, job: job); try lease.check(); try apply(remote)
        requestSnapshot()
        guard remote.state.isUploaded else { throw ClientFailure(.attachmentInvalid) }
        log.record(.attachment, "upload", outcome: .succeeded)
        states[id]?.phase = .completed; states[id]?.progress = 1
        outgoing[id] = nil
    }

    private func failSending(_ id: String, error: Error, token: UUID) async {
        log.record(.attachment, "upload", outcome: .failed, failure: ClientFailure.capture(error))
        guard let record = outgoing[id], revision == token else { return }
        if states[id]?.remoteState?.isTerminal == true { return }
        let failure = ClientFailure.capture(error, fallback: .attachmentTransferFailed)
        self.error = failure
        if !record.reservationAttempted || (record.unpublished &&
            (failure.code == ClientErrorCode.maintenance.rawValue || failure.httpStatus == 404)) {
            discardUnpublished(record.info)
            return
        }
        // Only a known unpublished reservation or an announced immutable file
        // may retry. An ambiguous key publication always resolves via cancel.
        if record.publication == .sealed || !AttachmentTransport.retryable(error) {
            states[id]?.phase = .failed
            cancelUpload(record.info)
        } else {
            states[id]?.phase = .retryableFailure
            if let transport { Task { await transport.pause(id) } }
        }
    }

    private func discardUnpublished(_ info: AttachmentInfo) {
        lease?.discard(info)
        outgoing[info.id] = nil
        infos[info.id] = nil
        states[info.id] = nil
        hiddenSince[info.id] = nil
    }

    private func finishSending(_ job: UUID) {
        guard sendingJob == job else { return }
        sending = nil; sendingID = nil; isSending = false
    }
    private func check(_ token: UUID, job: UUID? = nil) throws {
        try Task.checkCancellation()
        guard revision == token, job == nil || job == sendingJob else { throw CancellationError() }
    }
    private func update(_ id: String, progress: Double, token: UUID, job: UUID, upload: Bool) {
        guard revision == token, upload ? sendingJob == job : downloads[id]?.id == job,
              states[id]?.remoteState?.isTerminal != true, states[id]?.phase != .downloadPaused else { return }
        states[id]?.progress = min(1, max(0, progress))
        if !upload { states[id]?.phase = progress >= 1 ? .verifying : .downloading }
    }

    func canRetry(_ info: AttachmentInfo) -> Bool {
        guard infos[info.id] == info, available(info), let state = states[info.id] else { return false }
        if state.receipt == .retry { return state.cached && receipts[info.id] == nil }
        guard state.phase == .retryableFailure || state.phase == .downloadPaused else { return false }
        return outgoing[info.id] != nil ? !isSending : downloads[info.id] == nil
    }
    func retry(_ info: AttachmentInfo) {
        guard canRetry(info) else { return }
        if states[info.id]?.receipt == .retry {
            // The verified local file remains usable. This path never starts
            // or joins a download and does not claim a transfer slot.
            sendReceipt(info)
            return
        }
        error = nil
        guard outgoing[info.id] != nil else {
            log.record(.attachment, "retryDownload")
            Task { await download(info) }
            return
        }
        log.record(.attachment, "retryUpload")
        let token = revision, job = UUID()
        sendingJob = job; sendingID = info.id; isSending = true; states[info.id]?.phase = .reserving
        sending = Task { [weak self] in
            guard let self else { return }
            defer { finishSending(job) }
            do { try await sendPrepared(info.id, token: token, job: job) }
            catch {
                if revision == token, sendingJob == job { await failSending(info.id, error: error, token: token) }
            }
        }
    }

    func cancelPreparation() {
        log.record(.attachment, "cancelPreparation")
        if let sendingID, let info = infos[sendingID] { cancelUpload(info); return }
        sendingJob = UUID(); sending?.cancel(); sending = nil; isSending = false
    }
    func canCancel(_ info: AttachmentInfo) -> Bool {
        guard let state = states[info.id], state.outgoing, outgoing[info.id] != nil,
              state.remoteState?.isUploaded != true, state.remoteState?.isTerminal != true else { return false }
        return cancellations[info.id] == nil
    }
    func cancelUpload(_ info: AttachmentInfo) {
        guard canCancel(info), let transport, let record = outgoing[info.id] else { return }
        log.record(.attachment, "cancelUpload")
        // A reserved, unsealed file may be waiting for an unrelated text
        // receipt. Its cancelled job cannot seal, so cancel the reservation now.
        let token = revision, oldTask = sendingID == info.id && record.publication != .reserved ? sending : nil
        if sendingID == info.id { cancelActiveSend() }
        if !record.reservationAttempted { discardUnpublished(info); return }
        outgoing[info.id]?.cancellationRequested = true
        states[info.id]?.phase = .cancelling
        cancellations[info.id] = Task { [weak self] in
            guard let self else { return }
            defer { if revision == token { cancellations[info.id] = nil } }
            // Drain callbacks from the old job before asking the server which
            // terminal state won. Cancellation itself may be retried safely.
            await oldTask?.value
            do {
                try check(token)
                let remote = try await transport.cancel(info)
                try check(token); try apply(remote)
                requestSnapshot()
                guard remote.state.isUploaded || remote.state.isTerminal else { throw ClientFailure(.attachmentInvalid) }
                outgoing[info.id] = nil
            } catch {
                guard revision == token, !(error is CancellationError) else { return }
                let failure = ClientFailure.capture(error, fallback: .attachmentTransferFailed)
                // A stale round may have lost the race before reserve wrote
                // anything. There is no unpublished upload left to cancel.
                if record.unpublished && failure.httpStatus == 404 {
                    discardUnpublished(info)
                    return
                }
                self.error = failure
                // A lost cancel response is unknown, never permission to upload.
                states[info.id]?.phase = .cancelling
            }
        }
    }
    private func cancelActiveSend() {
        sendingJob = UUID(); sending?.cancel(); sending = nil; sendingID = nil; isSending = false
    }
    func pauseDownload(_ info: AttachmentInfo) {
        guard let download = downloads[info.id] else { return }
        log.record(.attachment, "pauseDownload")
        download.task.cancel()
        states[info.id]?.phase = .downloadPaused
    }

    // Between verification and an acknowledgement the OS can evict a cache
    // file. Never acknowledge a missing file, partial write or symbolic link.
    private func stillCached(_ info: AttachmentInfo, lease: AttachmentLease) throws -> Bool {
        try lease.check()
        guard infos[info.id] == info, let state = states[info.id], state.cached else { return false }
        let url = try lease.url(info.id)
        let attributes = try? FileManager.default.attributesOfItem(atPath: url.path)
        if attributes?[.type] as? FileAttributeType == .typeRegular,
           (attributes?[.size] as? NSNumber)?.int64Value == info.ciphertextSize { return true }
        receipts.removeValue(forKey: info.id)?.task.cancel()
        states[info.id]?.cached = false
        states[info.id]?.progress = 0
        let ended = state.remoteState?.distributionEnded == true || state.receipt == .unavailable
        states[info.id]?.phase = ended ? .expired : .retryableFailure
        if state.receipt != .acknowledged { states[info.id]?.receipt = .idle }
        if ended {
            lease.discard(info)
            if preview?.id == info.id { preview = nil }
        }
        return false
    }

    func ensureDownloaded(_ info: AttachmentInfo) async throws {
        guard let lease, let transport, let authorize, infos[info.id] == info, available(info) else {
            throw ClientFailure(.attachmentUnavailable)
        }
        if try stillCached(info, lease: lease) { return }
        guard let state = states[info.id], state.phase != .expired, state.remoteState?.distributionEnded != true else {
            throw ClientFailure(states[info.id]?.remoteState == .cancelled ? .attachmentCancelled : .attachmentExpired)
        }
        // An outgoing incomplete file must never be downloaded over itself.
        guard outgoing[info.id] == nil else { throw ClientFailure(.attachmentPending) }
        if let pending = downloads[info.id] { try await pending.task.value; return }
        guard downloads.count < 2 else { throw ClientFailure(.attachmentBusy) }
        try await startDownload(info, automatic: false, lease: lease, transport: transport, authorize: authorize).value
    }

    private func startDownload(_ info: AttachmentInfo, automatic: Bool, lease: AttachmentLease,
                               transport: any AttachmentServing,
                               authorize: @escaping @Sendable () async throws -> Void) -> Task<Void, Error> {
        let token = revision, job = UUID()
        states[info.id]?.phase = states[info.id]?.remoteState == .completed ? .downloading : .waitingForUpload
        let task = Task { [weak self] in
            guard let self else { throw CancellationError() }
            defer {
                if revision == token {
                    if downloads[info.id]?.id == job { downloads[info.id] = nil }
                    scheduleAutomaticDownloads()
                }
            }
            let span = log.begin()
            log.record(.attachment, "download", outcome: .started)
            do {
                try check(token); try lease.check()
                try await transport.download(info, lease: lease, authorize: authorize) { [weak self] progress in
                    await self?.update(info.id, progress: progress, token: token, job: job, upload: false)
                }
                try lease.check(); try check(token)
                guard downloads[info.id]?.id == job else { throw CancellationError() }
                states[info.id]?.phase = .completed; states[info.id]?.cached = true; states[info.id]?.progress = 1
                sendReceipt(info)
                log.finish(span, .attachment, "download")
            } catch {
                log.finish(span, .attachment, "download", error: error)
                if revision == token, downloads[info.id]?.id == job {
                    states[info.id]?.phase = Task.isCancelled || error is CancellationError ? .downloadPaused
                        : AttachmentTransport.retryable(error) ? .retryableFailure : .failed
                    let failure = ClientFailure.capture(error, fallback: .attachmentTransferFailed)
                    if failure.code == ClientErrorCode.attachmentCancelled.rawValue { states[info.id]?.phase = .cancelled; lease.discard(info) }
                    if failure.code == ClientErrorCode.attachmentExpired.rawValue { states[info.id]?.phase = .expired; lease.discard(info) }
                }
                throw error
            }
        }
        downloads[info.id] = Download(id: job, automatic: automatic, task: task)
        return task
    }

    private enum ResponseSource { case write, catalog, detail }

    private func apply(_ remote: RemoteAttachment, source: ResponseSource = .write) throws {
        guard let info = infos[remote.id], var state = states[remote.id] else { return }
        try remote.validate(info)
        guard remote.revision >= state.remoteRevision else { return }
        // Late snapshots cannot roll back a terminal result or a completed file.
        if state.remoteState?.isTerminal == true, !remote.state.isTerminal { return }
        if state.remoteState == .delivered, remote.state != .delivered { return }
        if state.remoteState == .completed, !remote.state.isUploaded && remote.state != .expired { return }
        // Write replies omit sender statistics. A same-revision write cannot
        // erase a newer read.
        if remote.revision > state.remoteRevision {
            state.delivery = nil
        }
        if source != .write {
            state.delivery = state.outgoing && info.sender == admission?.entryID ? remote.delivery : nil
        }
        state.expiresAt = remote.expires_at
        state.remoteState = remote.state; state.remoteRevision = remote.revision; state.completedAt = remote.completed_at
        if remote.state.distributionEnded {
            receipts.removeValue(forKey: info.id)?.task.cancel()
            state.receipt = .idle
        }
        if remote.state == .cancelled || (remote.state == .expired && (!state.cached || remote.completed_at == 0))
            || (remote.state == .delivered && !state.cached) {
            state.phase = remote.state == .cancelled ? .cancelled : .expired
            state.cached = false
            if sendingID == info.id { cancelActiveSend() }
            // Without a chat row, a terminal record would occupy the local
            // attachment limit but have no visible use.
            if outgoing[info.id]?.unpublished == true { discardUnpublished(info); return }
            downloads.removeValue(forKey: info.id)?.task.cancel()
            lease?.discard(info); outgoing[info.id] = nil
            if preview?.id == info.id { preview = nil }
        } else if remote.state.isUploaded, state.outgoing, state.cached {
            // A sender can also be downloading after local cache eviction.
            // A server-side upload status cannot complete that download.
            state.phase = .completed; state.progress = 1; outgoing[info.id] = nil
        } else if outgoing[info.id]?.cancellationRequested == true {
            state.phase = .cancelling
        }
        states[info.id] = state
    }

    private func forgetReport(_ id: String) {
        hiddenSince[id] = .now
        states[id]?.delivery = nil
        states[id]?.expiresAt = nil
    }

    /// Owned by the expanded row. The disk cleanup result can change without
    /// a revision or file event. The SwiftUI task cancels the request on exit.
    func watchDelivery(_ info: AttachmentInfo) async {
        guard let transport, info.sender == admission?.entryID, infos[info.id] == info else { return }
        let token = revision
        while !Task.isCancelled, revision == token, states[info.id]?.delivery != nil,
              states[info.id]?.remoteState?.distributionEnded == true {
            let started = ContinuousClock.now
            do {
                let detail = try await transport.status(info)
                try check(token)
                guard states[info.id]?.delivery != nil else { return }
                if let hidden = hiddenSince[info.id], started < hidden { return }
                try apply(detail, source: .detail)
                if detail.delivery == nil { forgetReport(info.id); return }
                if detail.state.distributionEnded { return }
            } catch {
                guard !Task.isCancelled, revision == token else { return }
                let failure = ClientFailure.capture(error)
                if [401, 403, 404, 410].contains(failure.httpStatus) || failure.code == ClientErrorCode.conflict.rawValue {
                    forgetReport(info.id)
                    return
                }
            }
            do { try await Task.sleep(for: .seconds(4)) } catch { return }
        }
    }

    private func readCatalog(_ transport: any AttachmentServing, token: UUID) async throws -> AttachmentCatalog {
        let started = ContinuousClock.now
        let known = states.mapValues(\.remoteRevision)
        let catalog = try await transport.catalog()
        try check(token)
        guard let admission else { throw CancellationError() }
        try catalog.validate(room: admission.roomID)
        if let last = lastCatalog,
           catalog.revision < last.revision || (catalog.revision == last.revision && started < last.started) {
            return catalog
        }
        lastCatalog = (catalog.revision, started)
        // A slow list must not restore counts after a newer detail denied access,
        // or expire a file created while this request was in flight.
        for remote in catalog.attachments where infos[remote.id] != nil {
            if let hidden = hiddenSince[remote.id], started < hidden { continue }
            try apply(remote, source: .catalog)
        }
        let present = Set(catalog.attachments.map(\.id))
        for (id, info) in infos where !present.contains(id) {
            guard let previous = known[id], previous > 0, previous == states[id]?.remoteRevision else { continue }
            // A previously visible object cannot return after access ends.
            // Fence detail and list requests already in flight when it vanished.
            forgetReport(id)
            guard outgoing[id] == nil, states[id]?.remoteState != nil else { continue }
            receipts.removeValue(forKey: id)?.task.cancel()
            if states[id]?.cached == true {
                states[id]?.receipt = .unavailable
            } else {
                downloads.removeValue(forKey: id)?.task.cancel()
                states[id]?.phase = .expired
                lease?.discard(info)
            }
        }
        scheduleAutomaticDownloads()
        return catalog
    }

    // Reconsider the current catalog whenever a slot opens. No queued intent
    // can outlive a manual pause. Keep one of the two slots for user actions.
    private func scheduleAutomaticDownloads() {
        guard downloads.count < 2, !downloads.values.contains(where: \.automatic),
              let lease, let transport, let authorize else { return }
        let next = infos.values.filter { info in
            guard let state = states[info.id] else { return false }
            return !state.outgoing && !state.cached && state.phase == .waiting
                && state.remoteState == .completed && available(info)
        }.min { $0.id < $1.id }
        if let next {
            _ = startDownload(next, automatic: true, lease: lease, transport: transport, authorize: authorize)
        }
    }

    private func sendReceipt(_ info: AttachmentInfo) {
        let id = info.id
        guard let state = states[id], !state.outgoing, state.cached, info.sender != admission?.entryID,
              state.remoteState?.distributionEnded != true, state.receipt == .idle || state.receipt == .retry,
              receipts[id] == nil, let transport, let lease, let authorize else { return }
        let token = revision, job = UUID()
        states[id]?.receipt = .sending
        let task = Task { [weak self] in
            guard let self else { return }
            defer {
                // A cancelled request can finish after a replacement download.
                if revision == token, receipts[id]?.job == job {
                    receipts[id] = nil
                    if states[id]?.receipt == .sending { states[id]?.receipt = .retry }
                }
            }
            let deadline = ContinuousClock.now.advanced(by: .seconds(900))
            while !Task.isCancelled, revision == token, ContinuousClock.now < deadline {
                do {
                    try await authorize()
                    try check(token)
                    guard states[id]?.receipt == .sending, try stillCached(info, lease: lease) else { return }
                    if let expiry = states[id]?.expiresAt, Date().timeIntervalSince1970 >= Double(expiry) {
                        states[id]?.receipt = .unavailable
                        requestSnapshot()
                        return
                    }
                    let remote = try await transport.received(info)
                    try check(token)
                    try lease.check()
                    try apply(remote)
                    states[id]?.receipt = .acknowledged
                    requestSnapshot()
                    return
                } catch {
                    guard revision == token, !Task.isCancelled, AttachmentTransport.retryable(error) else { return }
                    do { try await Task.sleep(for: .seconds(2)) } catch { return }
                }
            }
        }
        receipts[id] = (job, task)
    }

    private func requestSnapshot() {
        refreshRequested = true
        guard refresh == nil, let transport else { return }
        let token = revision
        refresh = Task { [weak self] in
            guard let self else { return }
            defer { if revision == token { refresh = nil } }
            while refreshRequested, revision == token, !Task.isCancelled {
                refreshRequested = false
                do { _ = try await readCatalog(transport, token: token) }
                catch {
                    guard revision == token, !Task.isCancelled else { return }
                    subscription?.cancel()
                }
            }
        }
    }
    private func startEvents() {
        guard watcher == nil, let transport, admission != nil else { return }
        let token = revision
        watcher = Task { [weak self] in
            guard let self else { return }
            var failures = 0
            while !Task.isCancelled, revision == token {
                let stream = transport.events(); subscription = stream
                do {
                    var catalog = try await readCatalog(transport, token: token)
                    for try await event in stream.events {
                        try check(token)
                        guard event > 0 else { throw ClientFailure(.attachmentInvalid) }
                        failures = 0
                        if event > catalog.revision {
                            catalog = try await readCatalog(transport, token: token)
                        }
                    }
                    throw URLError(.networkConnectionLost)
                } catch {
                    stream.cancel()
                    guard !Task.isCancelled, revision == token else { return }
                    subscription = nil
                    if let failure = error as? ClientFailure, [401, 403].contains(failure.httpStatus) { end(); return }
                    for id in infos.keys { forgetReport(id) }
                    failures = min(4, failures + 1)
                    do { try await Task.sleep(for: .milliseconds([500, 1_000, 2_000, 5_000][failures - 1])) } catch { return }
                }
            }
        }
    }

    func thumbnail(_ info: AttachmentInfo) async -> AttachmentImage? {
        guard let lease, info.hasThumbnail, available(info) else { return nil }
        return try? await attachmentWork {
            let file = try FileHandle(forReadingFrom: lease.url(info.id, thumbnail: true))
            defer { try? file.close() }
            let ciphertext = try file.read(upToCount: AttachmentInfo.maxThumbnailBytes + 1) ?? Data()
            guard ciphertext.count <= AttachmentInfo.maxThumbnailBytes else { throw ClientFailure(.attachmentInvalid) }
            var plaintext = try AttachmentCrypto.thumbnail(ciphertext, info: info, lease: lease, decrypt: true)
            defer { plaintext.resetBytes(in: 0..<plaintext.count) }
            let image = try AttachmentImages.decode(plaintext, maxPixels: 256)
            try lease.check(); return image
        }
    }

    func showPreview(_ info: AttachmentInfo) async {
        log.record(.attachment, "previewAttachment")
        let token = revision
        do {
            guard info.isImage else { return }; try await ensureDownloaded(info)
            guard let lease, revision == token else { return }
            let image = try await attachmentWork {
                var plaintext = Data()
                defer { plaintext.resetBytes(in: 0..<plaintext.count) }
                try AttachmentCrypto.decrypt(info: info, lease: lease) { data in
                    guard plaintext.count + data.count <= AttachmentInfo.maxImageBytes else { throw ClientFailure(.attachmentInvalid) }
                    plaintext.append(data)
                }
                let image = try AttachmentImages.decode(plaintext)
                try lease.check(); return image
            }
            guard revision == token, available(info) else { return }
            preview = AttachmentPreview(info: info, image: image)
        } catch {
            if revision == token, !(error is CancellationError) {
                self.error = ClientFailure.capture(error, fallback: .attachmentTransferFailed)
            }
        }
    }

    func prepareExport(_ info: AttachmentInfo) async -> Bool {
        guard available(info) else { return false }
        log.record(.attachment, "prepareExport")
        return await download(info)
    }

    @discardableResult func download(_ info: AttachmentInfo) async -> Bool {
        let token = revision
        do { try await ensureDownloaded(info); return available(info) }
        catch { if revision == token, !(error is CancellationError) { self.error = ClientFailure.capture(error, fallback: .attachmentTransferFailed) }; return false }
    }

    @discardableResult
    func export(_ info: AttachmentInfo, to directory: URL) async -> Bool {
        log.record(.attachment, "exportAttachment")
        guard let lease, available(info) else { return false }
        let token = revision
        do {
            try await attachmentWork {
                let scoped = directory.startAccessingSecurityScopedResource()
                defer { if scoped { directory.stopAccessingSecurityScopedResource() } }
                try lease.check()
                // An explicit folder selection is the user-controlled export
                // boundary. Never stage a plaintext copy in an app cache.
                let destination = directory.appendingPathComponent(info.name)
                try Data().write(to: destination, options: .withoutOverwriting)
                var succeeded = false
                defer { if !succeeded { try? FileManager.default.removeItem(at: destination) } }
                try FileManager.default.setAttributes([.posixPermissions: 0o600], ofItemAtPath: destination.path)
                let output = try FileHandle(forWritingTo: destination); defer { try? output.close() }
                try AttachmentCrypto.decrypt(info: info, lease: lease) { data in try output.write(contentsOf: data) }
                try lease.check(); try output.synchronize(); succeeded = true
            }
            return revision == token
        } catch {
            if revision == token, !(error is CancellationError) {
                self.error = ClientFailure.capture(error, fallback: .attachmentTransferFailed)
            }
            return false
        }
    }

}
