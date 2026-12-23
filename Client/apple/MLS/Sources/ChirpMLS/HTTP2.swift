import Foundation
import Synchronization
import NIOCore
import NIOEmbedded
import NIOHPACK
import NIOHTTP2

/// HTTP/2 over rustls plaintext. The embedded channel has no socket. Owning it
/// on the main actor keeps NIO's synchronous in-memory event loop on one thread.
@MainActor public final class TunnelHTTP2 {
    public enum Event {
        case headers(Int, Int, String?, Int?, Bool), data(Int, Data, Bool), reset(Int)
    }
    private let channel: EmbeddedChannel
    private var next = 1
    private let epoch = NIODeadline.now()
    private var closed = false

    public init() throws {
        channel = EmbeddedChannel(handler: NIOHTTP2Handler(mode: .client, initialSettings: [
            HTTP2Setting(parameter: .enablePush, value: 0),
            HTTP2Setting(parameter: .maxHeaderListSize, value: 16384),
        ]))
        // Activates the codec and writes the HTTP/2 client connection preface.
        try channel.connect(to: SocketAddress(ipAddress: "::1", port: 0)).wait()
    }
    public func close() {
        guard !closed else { return }; closed = true
        _ = try? channel.finish()
    }
    private func frame(_ id: HTTP2StreamID, _ payload: HTTP2Frame.FramePayload) {
        // A flow-controlled write can stay pending until the peer increases
        // its window. Never block the loop waiting for the write promise.
        channel.writeAndFlush(HTTP2Frame(streamID: id, payload: payload), promise: nil)
    }
    /// The final DATA can be blocked on either HTTP/2 flow-control window.
    /// This marker covers the codec only. The caller also waits for its socket.
    public final class BodyWrite: Sendable {
        private let complete = Mutex(false)
        public init() {}
        public var drained: Bool { complete.withLock { $0 } }
        fileprivate func mark() { complete.withLock { $0 = true } }
    }

    public func request(authority: String, path: String, body: Data, intent: String? = nil,
                        marker: BodyWrite? = nil) throws -> Int {
        guard !closed, next <= Int(Int32.max), path.first == "/", body.count <= CBOR.limit else { throw MLSError.invalid }
        let id = next; next += 2
        var h = HPACKHeaders([(":method", "POST"), (":scheme", "https"), (":authority", authority),
                              (":path", path), ("content-type", "application/cbor"), ("content-length", String(body.count))])
        if let intent { h.add(name: "chirp-intent", value: intent, indexing: .neverIndexed) }
        frame(HTTP2StreamID(id), .headers(.init(headers: h, endStream: body.isEmpty)))
        if !body.isEmpty {
            let payload = HTTP2Frame.FramePayload.data(.init(data: .byteBuffer(ByteBuffer(bytes: body)), endStream: true))
            if let marker {
                let promise = channel.eventLoop.makePromise(of: Void.self)
                promise.futureResult.whenSuccess { marker.mark() }
                channel.writeAndFlush(HTTP2Frame(streamID: HTTP2StreamID(id), payload: payload), promise: promise)
            } else {
                frame(HTTP2StreamID(id), payload)
            }
        }
        try channel.throwIfErrorCaught()
        return id
    }
    public static let signalType = "application/vnd.chirp.signal"

    public func openSignal(authority: String, room: String, entry: String, offer: Data?) throws -> Int {
        guard !closed, next <= Int(Int32.max) else { throw MLSError.unavailable }
        if let offer, offer.isEmpty || offer.count > 256 * 1024 { throw MLSError.invalid }
        let id = next
        next += 2
        var headers = HPACKHeaders([(":method", "POST"), (":scheme", "https"), (":authority", authority),
                                    (":path", "/room/signal"), ("content-type", Self.signalType)])
        headers.add(name: "chirp-room", value: room, indexing: .neverIndexed)
        headers.add(name: "chirp-entry", value: entry, indexing: .neverIndexed)
        frame(HTTP2StreamID(id), .headers(.init(headers: headers, endStream: false)))
        // Go needs the initial offer before it can dial and return headers.
        // Zero length here means native negotiation will follow JOIN.
        try writeSignal(id, bytes: offer ?? Data())
        return id
    }

    public func signal(_ id: Int, bytes: Data) throws {
        guard !closed, !bytes.isEmpty, bytes.count <= 256 * 1024 else { throw MLSError.invalid }
        try writeSignal(id, bytes: bytes)
    }

    private func writeSignal(_ id: Int, bytes: Data) throws {
        var b = ByteBuffer()
        b.writeInteger(UInt32(bytes.count))
        b.writeBytes(bytes)
        frame(HTTP2StreamID(id), .data(.init(data: .byteBuffer(b), endStream: false)))
        try channel.throwIfErrorCaught()
    }

    public func cancel(_ id: Int) {
        if !closed { frame(HTTP2StreamID(id), .rstStream(.cancel)) }
    }
    public func drain() throws -> Data {
        var data = Data()
        while let buffer = try channel.readOutbound(as: ByteBuffer.self) { data.append(contentsOf: buffer.readableBytesView) }
        try channel.throwIfErrorCaught()
        return data
    }
    public func receive(_ data: Data) throws -> [Event] {
        guard !closed else { throw MLSError.unavailable }
        channel.embeddedEventLoop.advanceTime(to: .uptimeNanoseconds(UInt64((NIODeadline.now() - epoch).nanoseconds)))
        try channel.writeInbound(ByteBuffer(bytes: data))
        var events: [Event] = []
        while let frame = try channel.readInbound(as: HTTP2Frame.self) {
            let id = Int(frame.streamID)
            switch frame.payload {
            case .headers(let h):
                let status = h.headers[":status"], type = h.headers["content-type"]
                guard status.count == 1, status[0].utf8.count == 3, let code = Int(status[0]), type.count <= 1 else { throw MLSError.invalid }
                let lengths = h.headers["content-length"]
                let length = lengths.first.flatMap(Int.init)
                guard lengths.isEmpty || (lengths.count == 1 && length.map { $0 >= 0 && String($0) == lengths.first } == true)
                    else { throw MLSError.invalid }
                events.append(.headers(id, code, type.first, length, h.endStream))
            case .data(let d):
                guard case .byteBuffer(let b) = d.data else { throw MLSError.invalid }
                events.append(.data(id, Data(b.readableBytesView), d.endStream))
                let n = b.readableBytes + (d.paddingBytes.map { $0 + 1 } ?? 0)
                if n > 0 {
                    self.frame(.rootStream, .windowUpdate(windowSizeIncrement: n))
                    if !d.endStream { self.frame(frame.streamID, .windowUpdate(windowSizeIncrement: n)) }
                }
            case .rstStream: events.append(.reset(id))
            case .goAway, .pushPromise: throw MLSError.unavailable
            default: break // SETTINGS and PING acknowledgements are generated by NIO.
            }
        }
        try channel.throwIfErrorCaught()
        return events
    }
}
