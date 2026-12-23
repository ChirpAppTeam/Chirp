import ChirpMLS
import Foundation

enum RemoteAttachmentState: String, Decodable, Sendable { case reserved, uploading, paused, completed, delivered, cancelled, expired
    var isTerminal: Bool { self == .cancelled || self == .expired }
    var isUploaded: Bool { self == .completed || self == .delivered }
    var distributionEnded: Bool { isTerminal || self == .delivered }
}

struct AttachmentDelivery: Decodable, Equatable, Sendable {
    let pending: Int
    let received: Int
    let skipped: Int

    func validate(ended: Bool) throws {
        guard [pending, received, skipped].allSatisfy({ (0...9).contains($0) }),
              pending + received + skipped <= 9, !ended || pending == 0 else { throw ClientFailure(.attachmentInvalid) }
    }
}

struct RemoteAttachment: Sendable {
    let id: String
    let room_id: String
    let ciphertext_size: Int64
    let uploaded_chunks: Int
    let ciphertext_sha384: String
    let state: RemoteAttachmentState
    let revision: UInt64
    let updated_at: Int64
    let completed_at: Int64
    let expires_at: Int64
    let chunk_sha384: [String]?
    var delivery: AttachmentDelivery?
    let transferID: String
    var chunkCount: Int { Int((ciphertext_size + Int64(AttachmentTransport.chunkBytes) - 1) / Int64(AttachmentTransport.chunkBytes)) }

    func validate(_ info: AttachmentInfo, requireDigests: Bool = false) throws {
        guard id == info.id, room_id == info.roomID, ciphertext_size == info.ciphertextSize,
              ciphertext_sha384 == info.digest, revision > 0, updated_at > 0, (1...253_402_300_799).contains(expires_at),
              (0...chunkCount).contains(uploaded_chunks), completed_at >= 0,
              state != .reserved || uploaded_chunks == 0,
              !state.isUploaded || (uploaded_chunks == chunkCount && completed_at > 0),
              state != .cancelled || completed_at == 0,
              completed_at == 0 || (state.isUploaded || state == .expired),
              state.isTerminal || state == .delivered || expires_at > Int64(Date().timeIntervalSince1970) else { throw ClientFailure(.attachmentInvalid) }
        try delivery?.validate(ended: state.distributionEnded)
        if requireDigests {
            let hashes = chunk_sha384 ?? []
            guard hashes.count == uploaded_chunks, hashes.allSatisfy(Self.validDigest) else { throw ClientFailure(.attachmentIntegrity) }
        }
    }
    static func validDigest(_ value: String) -> Bool {
        value.utf8.count == 96 && value.utf8.allSatisfy { (48...57).contains($0) || (97...102).contains($0) }
    }
    func requireActive() throws {
        if state == .cancelled { throw ClientFailure(.attachmentCancelled) }
        if state == .expired { throw ClientFailure(.attachmentExpired) }
    }
}

extension RemoteAttachment {
    init(_ row: CBOR, digests: CBOR? = nil) throws {
        func integer(_ value: CBOR) throws -> Int64 {
            guard let n = Int64(exactly: try value.number) else { throw MLSError.invalid }
            return n
        }
        guard case .map(let fields) = row, let state = RemoteAttachmentState(rawValue: try row.field("state").string)
        else { throw MLSError.invalid }
        id = try row.field("id").string
        room_id = try row.field("room_id").string
        transferID = try row.field("transfer_id").string
        _ = try Data(hex: transferID, count: 32)
        ciphertext_size = try integer(row.field("ciphertext_size"))
        uploaded_chunks = try Int(integer(row.field("uploaded_chunks")))
        ciphertext_sha384 = try row.field("ciphertext_sha384").string
        self.state = state
        revision = try row.field("revision").number
        updated_at = try integer(row.field("updated_at"))
        completed_at = try integer(row.field("completed_at"))
        expires_at = try integer(row.field("expires_at"))
        chunk_sha384 = try digests?.items.map { try $0.string }
        if let d = fields["delivery"] {
            delivery = try AttachmentDelivery(pending: Int(integer(d.field("pending"))),
                                              received: Int(integer(d.field("received"))),
                                              skipped: Int(integer(d.field("skipped"))))
        }
        guard AttachmentInfo.validID(id), (16...104_864_000).contains(ciphertext_size),
              Self.validDigest(ciphertext_sha384), revision > 0 else { throw MLSError.invalid }
    }
}

struct AttachmentCatalog: Sendable {
    let revision: UInt64
    let attachments: [RemoteAttachment]
    func validate(room: String) throws {
        guard revision > 0, attachments.allSatisfy({ $0.room_id == room }),
              Set(attachments.map(\.id)).count == attachments.count else { throw ClientFailure(.attachmentInvalid) }
    }
}

struct AttachmentEventSubscription: Sendable {
    let events: AsyncThrowingStream<UInt64, Error>
    let cancel: @Sendable () -> Void
}

enum AttachmentTransferPhase: Equatable, Sendable {
    case waiting, reserving, uploading, waitingForUpload, downloading, verifying, completed
    case retryableFailure, failed, cancelling, cancelled, expired, downloadPaused
    var busy: Bool { [.reserving, .uploading, .waitingForUpload, .downloading, .verifying, .cancelling].contains(self) }
}
struct AttachmentTransferState: Equatable {
    enum Receipt: Equatable { case idle, sending, retry, acknowledged, unavailable }
    var receipt: Receipt = .idle
    var phase: AttachmentTransferPhase = .waiting
    var progress: Double = 0
    var cached = false
    var remoteState: RemoteAttachmentState?
    var remoteRevision: UInt64 = 0
    var completedAt: Int64 = 0
    var expiresAt: Int64?
    var delivery: AttachmentDelivery?
    var outgoing = false
    var pendingUpload: Bool { outgoing && remoteState?.isUploaded != true && remoteState?.isTerminal != true }
    var busy: Bool { phase.busy }
    var failed: Bool { phase == .retryableFailure || phase == .failed }
}

protocol AttachmentServing: Sendable {
    func create(_ info: AttachmentInfo, round: String) async throws -> RemoteAttachment
    func status(_ info: AttachmentInfo) async throws -> RemoteAttachment
    func catalog() async throws -> AttachmentCatalog
    func events() -> AttachmentEventSubscription
    func upload(_ info: AttachmentInfo, lease: AttachmentLease, authorize: @escaping @Sendable () async throws -> Void,
                progress: @escaping @Sendable (Double) async -> Void) async throws -> RemoteAttachment
    func download(_ info: AttachmentInfo, lease: AttachmentLease, authorize: @escaping @Sendable () async throws -> Void,
                  progress: @escaping @Sendable (Double) async -> Void) async throws
    func cancel(_ info: AttachmentInfo) async throws -> RemoteAttachment
    func received(_ info: AttachmentInfo) async throws -> RemoteAttachment
    func pause(_ id: String) async
    func reportCancellation(_ ids: [String]) async
    func close()
}
