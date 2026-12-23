import ChirpMLSNative
import Foundation
import Synchronization

public enum MLSError: Error, Equatable { case invalid, rejected, unavailable }

/// A site-bound Rust context. Permit calls can run concurrently with room
/// preparation. The owner sequences multi-flight exchanges and checks the
/// admission and round before using results.
public final class MLSClient: Sendable {
    private final class Handle: @unchecked Sendable {
        let raw: OpaquePointer
        init(_ raw: OpaquePointer) { self.raw = raw }
        deinit { chirp_mls_free(raw) }
    }
    private let handle: Handle
    // All holders of one admission share its terminal flag and teardown
    // callback. A late track still refers only to its original admission.
    private let voice = Mutex<NativeVoice?>(nil)
    public let sid: Data
    public let origin: String

    public init(sid: Data, origin: String) throws {
        let pointer = sid.withUnsafeBytes { s in Data(origin.utf8).withUnsafeBytes { o in
            chirp_mls_new(Self.borrow(s), Self.borrow(o))
        }}
        guard let pointer else { throw MLSError.invalid }
        self.handle = Handle(pointer)
        self.sid = sid
        self.origin = origin
    }

    public func enterRoom(roomID: String, session: Data, entry: Data, own: DeviceBundle,
                          onInternalFailure: @escaping @MainActor @Sendable () -> Void = {}) throws {
        _ = try call(CHIRP_ROOM_ENTER, [Data(roomID.utf8), session, entry, own.cbor.data])
        guard let pointer = chirp_voice_acquire(handle.raw) else {
            leaveRoom()
            throw MLSError.unavailable
        }
        voice.withLock { $0 = NativeVoice(pointer, onInternalFailure: onInternalFailure) }
    }

    public func mediaSession() throws -> NativeVoice {
        guard let current = voice.withLock({ $0 }), !current.hasFailed else { throw MLSError.rejected }
        return current
    }

    public func leaveRoom() {
        let current = voice.withLock { value in
            defer { value = nil }
            return value
        }
        current?.revoke()
        _ = try? call(CHIRP_ROOM_LEAVE)
    }

    private static func borrow(_ raw: UnsafeRawBufferPointer) -> ChirpBytes {
        ChirpBytes(ptr: raw.bindMemory(to: UInt8.self).baseAddress, len: raw.count)
    }

    func call(_ op: ChirpOperation, _ args: [Data] = []) throws -> Data {
        var output = ChirpBuffer()
        var inputs = [ChirpBytes]()
        func invoke(_ n: Int) -> Int32 {
            if n == args.count {
                return inputs.withUnsafeBufferPointer {
                    chirp_mls_call(handle.raw, op.rawValue, $0.baseAddress, $0.count, &output)
                }
            }
            return args[n].withUnsafeBytes { raw in
                inputs.append(Self.borrow(raw))
                defer { inputs.removeLast() }
                return invoke(n + 1)
            }
        }
        // Keep the edit window local to the two synchronous permit calls.
        // In particular it never covers the network round trip or consent.
        let status: Int32
        if (op == CHIRP_PERMIT_BEGIN || op == CHIRP_PERMIT_FINISH), let session = voice.withLock({ $0 }) {
            status = session.withPermitUpdate { invoke(0) }
        } else {
            status = invoke(0)
        }
        guard status == 0 else {
            chirp_mls_buffer_free(output)
            if status == -2 { voice.withLock { $0 }?.internalFailure() }
            throw status == -1 ? MLSError.rejected : MLSError.unavailable
        }
        guard let ptr = output.ptr else { return Data() }
        let length = output.len, capacity = output.capacity
        return Data(bytesNoCopy: ptr, count: length, deallocator: .custom { p, _ in
            chirp_mls_buffer_free(ChirpBuffer(ptr: p.assumingMemoryBound(to: UInt8.self), len: length, capacity: capacity))
        })
    }

    private func scalar(_ op: ChirpOperation, _ args: [Data] = []) throws -> UInt64 {
        let bytes = try call(op, args)
        guard bytes.count == 8 else { throw MLSError.invalid }
        return bytes.reduce(0) { ($0 << 8) | UInt64($1) }
    }
    public func startTLS(pin: Data, root: Data, der: Data, delegation: Data, manifest: Data, minimum: UInt64) throws -> UInt64 {
        try scalar(CHIRP_TLS_START, [pin, root, der, delegation, manifest, minimum.bigEndianBytes])
    }
    public func onlineCertificateExpiry() throws -> Date {
        Date(timeIntervalSince1970: TimeInterval(try scalar(CHIRP_TLS_ONLINE_EXPIRY)))
    }
    public func feedTLS(_ records: Data) throws -> Data { try call(CHIRP_TLS_FEED, [records]) }
    public func drainTLS() throws -> Data { try call(CHIRP_TLS_DRAIN) }
    public func sendTLS(_ plaintext: Data) throws -> Data { try call(CHIRP_TLS_SEND, [plaintext]) }
    public func binding() throws -> Data { try call(CHIRP_TLS_BINDING) }
    public func closeTLS() { _ = try? call(CHIRP_TLS_CLOSE) }
}
extension UInt64 {
    var bigEndianBytes: Data { withUnsafeBytes(of: bigEndian) { Data($0) } }
}
