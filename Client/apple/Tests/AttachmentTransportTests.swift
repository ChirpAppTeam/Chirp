import Foundation
import Synchronization
import Testing
#if SWIFT_PACKAGE
@testable import ChirpCore
#else
@testable import Chirp
#endif

private final class ChunkURLProtocol: URLProtocol, @unchecked Sendable {
    struct Reply: Sendable {
        let status: Int
        var range: String? = nil
        let body: Data
        var declaredLength: Int? = nil
    }

    struct Script {
        var replies: [Reply] = []
        var requests: [URLRequest] = []
    }
    static let script = Mutex(Script())
    static var requests: [URLRequest] { script.withLock { $0.requests } }

    override class func canInit(with request: URLRequest) -> Bool { true }
    override class func canonicalRequest(for request: URLRequest) -> URLRequest { request }
    override func startLoading() {
        let reply = Self.script.withLock { script -> Reply? in
            script.requests.append(request)
            return script.replies.isEmpty ? nil : script.replies.removeFirst()
        }
        guard let reply, let url = request.url else {
            client?.urlProtocol(self, didFailWithError: URLError(.badServerResponse)); return
        }
        var headers = ["Content-Type": "application/octet-stream"]
        headers["Content-Range"] = reply.range
        headers["Content-Length"] = reply.declaredLength.map { String($0) }
        let response = HTTPURLResponse(url: url, statusCode: reply.status, httpVersion: "HTTP/1.1", headerFields: headers)!
        client?.urlProtocol(self, didReceive: response, cacheStoragePolicy: .notAllowed)
        client?.urlProtocol(self, didLoad: reply.body)
        client?.urlProtocolDidFinishLoading(self)
    }
    override func stopLoading() {}
}

@Suite(.serialized) struct AttachmentRangeTests {
    private let part = AttachmentChunkPart(offset: 4, count: 3, total: 7)
    private let tail = Data([4, 5, 6])

    private func read(_ reply: ChunkURLProtocol.Reply) async throws -> Data {
        ChunkURLProtocol.script.withLock { $0 = .init(replies: [reply]) }
        let config = URLSessionConfiguration.ephemeral
        config.protocolClasses = [ChunkURLProtocol.self]
        let responses = AttachmentResponseDelegate(trust: nil)
        let session = URLSession(configuration: config, delegate: responses, delegateQueue: nil)
        defer { responses.close(session: session) }
        var request = URLRequest(url: try #require(URL(string: "https://attachment-range.invalid/chunk")))
        request.setValue(part.rangeHeader, forHTTPHeaderField: "Range")
        return try await responses.perform(request, session: session, maxBytes: part.count, part: part)
    }

    @Test func acceptsExactShortTailOnly() async throws {
        let data = try await read(.init(status: 206, range: "bytes 4-6/7", body: tail, declaredLength: 3))
        #expect(data == tail)
        #expect(ChunkURLProtocol.requests.map { $0.value(forHTTPHeaderField: "Range") } == ["bytes=4-6"])
    }

    @Test func rejectsWholeResponsesInvalidRangesAndWrongBodyLengths() async {
        let invalid: [ChunkURLProtocol.Reply] = [
            .init(status: 200, body: tail),
            .init(status: 206, body: tail),
            .init(status: 206, range: "bytes 0-2/7", body: tail),
            .init(status: 206, range: "bytes 4-6/8", body: tail),
            .init(status: 206, range: "bytes 4-6/7", body: tail, declaredLength: 4),
            .init(status: 206, range: "bytes 4-6/7", body: tail.dropLast()),
            .init(status: 206, range: "bytes 4-6/7", body: tail + Data([7]))
        ]
        for reply in invalid {
            do {
                _ = try await read(reply)
                Issue.record("Accepted an invalid partial response")
            } catch let e as ClientFailure {
                #expect(e.code == ClientFailure(.attachmentIntegrity).code)
            } catch {
                Issue.record(error)
            }
        }
    }
}
