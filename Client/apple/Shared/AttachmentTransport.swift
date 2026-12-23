import ChirpMLS
import Foundation
import CryptoKit
import Synchronization

final class AttachmentTransport: AttachmentServing {
    static let chunkBytes = 1024 * 1024
    // A full disk read and authentication pass is synchronous. Serialize
    // just those passes off the cooperative pool, leaving range transfers,
    // thumbnail requests and user-selected files independent.
    private static let verification = DispatchQueue(label: "cn.youzifeile.chirp.attachment-verification", qos: .utility)
    let api: APIClient
    let admission: RoomAdmission
    let bandwidth: AttachmentBandwidth
    private let session: URLSession
    private let responses: AttachmentResponseDelegate
    // A reservation already grants exactly one PUT. Consume it before I/O,
    // so a failed or cancelled request can only retry with a fresh ticket.
    private let firstPut = Mutex<(transfer: String, index: Int, ticket: CBOR)?>(nil)

    @MainActor init(api: APIClient, admission: RoomAdmission, bandwidth: AttachmentBandwidth = AttachmentBandwidth()) {
        self.api = api
        self.admission = admission
        self.bandwidth = bandwidth
        let configuration = URLSessionConfiguration.ephemeral
        configuration.urlCache = nil
        configuration.urlCredentialStorage = nil
        configuration.httpCookieStorage = nil
        configuration.httpShouldSetCookies = false
        configuration.timeoutIntervalForRequest = 15
        configuration.timeoutIntervalForResource = 45
        responses = AttachmentResponseDelegate(trust: api.outerDelegate)
        session = URLSession(configuration: configuration, delegate: responses, delegateQueue: nil)
    }
    func close() {
        firstPut.withLock { $0 = nil }
        responses.close(session: session)
    }

    private func file(_ op: String, _ id: String, _ fields: [String: CBOR] = [:]) async throws -> CBOR {
        guard AttachmentInfo.validID(id) else { throw ClientFailure(.attachmentInvalid) }
        var q = admission.fields
        q["id"] = .text(id)
        for (k, v) in fields { q[k] = v }
        return try await api.post("/files/" + op, q)
    }

    func create(_ info: AttachmentInfo, round: String) async throws -> RemoteAttachment {
        guard info.isValid, info.sender == admission.entryID, info.roomID == admission.roomID else { throw ClientFailure(.attachmentInvalid) }
        let ticket = try await file("reserve", info.id, ["round": .text(round), "size": .uint(UInt64(info.ciphertextSize)), "sha384": .text(info.digest)])
        let report = try await status(info)
        guard try ticket.field("transfer_id").string == report.transferID else { throw MLSError.invalid }
        try report.requireActive()
        firstPut.withLock { $0 = (report.transferID, report.uploaded_chunks, ticket) }
        return report
    }

    func status(_ info: AttachmentInfo) async throws -> RemoteAttachment {
        let v = try await file("state", info.id)
        let report = try RemoteAttachment(v.field("file"), digests: v.field("chunk_sha384"))
        try report.validate(info, requireDigests: true)
        return report
    }

    func catalog() async throws -> AttachmentCatalog {
        let v = try await api.post("/files/catalog", admission.fields)
        let files = try v.field("files")
        let list = try AttachmentCatalog(revision: v.field("revision").number,
                                         attachments: files == .null ? [] : files.items.map { try RemoteAttachment($0) })
        try list.validate(room: admission.roomID)
        return list
    }

    func events() -> AttachmentEventSubscription {
        let pipe = AsyncThrowingStream<UInt64, Error>.makeStream(bufferingPolicy: .bufferingNewest(1))
        let task = Task { @MainActor [api, admission] in
            do {
                let (status, value) = try await api.request("/files/events", .map(admission.fields), onEvent: {
                    pipe.continuation.yield(try $0.field("revision").number)
                })
                throw status == 200 ? URLError(.networkConnectionLost) : api.failure(status, value)
            } catch { pipe.continuation.finish(throwing: error) }
        }
        return AttachmentEventSubscription(events: pipe.stream, cancel: { task.cancel() })
    }

    func cancel(_ info: AttachmentInfo) async throws -> RemoteAttachment {
        let result = try await RemoteAttachment(file("cancel", info.id))
        try result.validate(info)
        return result
    }
    func received(_ info: AttachmentInfo) async throws -> RemoteAttachment {
        let result = try await RemoteAttachment(file("received", info.id, ["sha384": .text(info.digest)]))
        try result.validate(info)
        guard result.state.isUploaded else { throw ClientFailure(.attachmentInvalid) }
        return result
    }
    func pause(_ id: String) async { _ = try? await file("pause", id) }
    func reportCancellation(_ ids: [String]) async {
        for id in ids { _ = try? await file("cancel", id) }
    }

    // Each attempt needs a fresh capability, bound to this method, chunk and range.
    private func request(_ id: String, transfer: String, index: Int, method: String, range: String = "") async throws -> URLRequest {
        var fields: [String: CBOR] = ["method": .text(method)]
        if index > 0 { fields["index"] = .uint(UInt64(index)) }
        if !range.isEmpty { fields["range"] = .text(range) }
        let reserved = firstPut.withLock { value -> CBOR? in
            guard method == "PUT", let grant = value, grant.transfer == transfer, grant.index == index else { return nil }
            value = nil
            return grant.ticket
        }
        let t: CBOR
        if let reserved { t = reserved }
        else { t = try await file("ticket", id, fields) }
        let token = try t.field("token").string
        _ = try Data(base64URL: token, count: 48)
        _ = try Data(hex: transfer, count: 32)
        guard try t.field("transfer_id").string == transfer,
              try Double(t.field("expires_at").number) > Date().timeIntervalSince1970,
              let url = URL(string: api.site.origin + "/v6/transfers/\(transfer)/chunks/\(index)") else { throw MLSError.invalid }
        var r = URLRequest(url: url)
        r.httpMethod = method
        r.setValue("Bearer " + token, forHTTPHeaderField: "Authorization")
        if !range.isEmpty { r.setValue(range, forHTTPHeaderField: "Range") }
        return r
    }

    @concurrent func upload(_ info: AttachmentInfo, lease: AttachmentLease, authorize: @escaping @Sendable () async throws -> Void,
                progress: @escaping @Sendable (Double) async -> Void) async throws -> RemoteAttachment {
        guard info.sender == admission.entryID else { throw ClientFailure(.attachmentInvalid) }
        let deadline = ContinuousClock.now.advanced(by: .seconds(900))
        try lease.check(); try await authorized(authorize, until: deadline)
        // Never re-encrypt on retry. Validate this exact sealed file and compare
        // every server-committed prefix hash before skipping a single byte.
        try await attachmentWork(on: Self.verification) {
            try AttachmentCrypto.validateCiphertext(info: info, lease: lease)
        }
        let remote = try await status(info); try remote.requireActive()
        let file = try FileHandle(forReadingFrom: lease.url(info.id)); defer { try? file.close() }
        let hashes = remote.chunk_sha384 ?? []
        var offset: Int64 = 0
        for index in 0..<remote.uploaded_chunks {
            try lease.check()
            let count = Int(min(Int64(Self.chunkBytes), info.ciphertextSize - offset))
            let data = try AttachmentCrypto.read(file, count: count)
            guard Self.hash(data) == hashes[index] else { throw ClientFailure(.attachmentIntegrity) }
            offset += Int64(count)
        }
        await progress(Double(offset) / Double(info.ciphertextSize))
        if remote.state.isUploaded { return remote }
        for index in remote.uploaded_chunks..<remote.chunkCount {
            try lease.check(); try await authorized(authorize, until: deadline)
            let count = Int(min(Int64(Self.chunkBytes), info.ciphertextSize - offset))
            let data = try AttachmentCrypto.read(file, count: count)
            try await bandwidth.acquire(count, deadline: deadline); try lease.check()
            try await retrying(until: min(deadline, .now + .seconds(30)), operation: "uploadChunk") { attempt in
                if attempt > 0 { try await self.bandwidth.acquire(count, deadline: deadline) }
                try await authorize()
                try lease.check()
                var request = try await self.request(info.id, transfer: remote.transferID, index: index, method: "PUT")
                request.setValue("application/octet-stream", forHTTPHeaderField: "Content-Type")
                request.httpBody = data
                _ = try await self.responses.perform(request, session: self.session, maxBytes: 0)
            }
            try lease.check(); offset += Int64(count)
            await progress(Double(offset) / Double(info.ciphertextSize))
        }
        let completed = try await RemoteAttachment(self.file("complete", info.id))
        try completed.validate(info)
        guard completed.state.isUploaded else { try completed.requireActive(); throw ClientFailure(.attachmentInvalid) }
        return completed
    }

    @concurrent func download(_ info: AttachmentInfo, lease: AttachmentLease, authorize: @escaping @Sendable () async throws -> Void,
                  progress: @escaping @Sendable (Double) async -> Void) async throws {
        let deadline = ContinuousClock.now.advanced(by: .seconds(900))
        let check: @Sendable () async throws -> Void = {
            try lease.check()
            try await self.authorized(authorize, until: deadline)
            try lease.check()
        }
        var remote: RemoteAttachment
        while true {
            try await check()
            remote = try await status(info); try remote.requireActive()
            if remote.state == .completed { break }
            if remote.state == .delivered { throw ClientFailure(.attachmentExpired) }
            guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
            try await Task.sleep(for: .seconds(2))
        }
        let partial = try lease.partialURL(info.id), destination = try lease.url(info.id)
        if !FileManager.default.fileExists(atPath: partial.path) {
            guard FileManager.default.createFile(atPath: partial.path, contents: nil, attributes: [.posixPermissions: 0o600]) else { throw ClientFailure(.attachmentCacheFailed) }
        }
        let output = try FileHandle(forUpdating: partial); defer { try? output.close() }
        let length = try output.seekToEnd(); try output.seek(toOffset: 0)
        let hashes = remote.chunk_sha384 ?? []
        var offset: Int64 = 0, next = 0
        // Preserve only complete authenticated ciphertext network chunks. A
        // torn/corrupt local prefix is truncated rather than trusted by length.
        while next < remote.chunkCount {
            try lease.check()
            let count = Int(min(Int64(Self.chunkBytes), info.ciphertextSize - offset))
            guard UInt64(offset) + UInt64(count) <= length else { break }
            let data = try AttachmentCrypto.read(output, count: count)
            guard Self.hash(data) == hashes[next] else { break }
            offset += Int64(count); next += 1
        }
        // Retain aligned in-progress ranges across cancellation. They are
        // untrusted until the whole network chunk matches its SHA-384 digest.
        var partialBytes = 0
        if next < remote.chunkCount, length < UInt64(info.ciphertextSize),
           length < UInt64(offset) + UInt64(Self.chunkBytes) {
            partialBytes = Int(length - UInt64(offset)) / 65536 * 65536
        }
        try output.truncate(atOffset: UInt64(offset) + UInt64(partialBytes))
        await progress(Double(offset + Int64(partialBytes)) / Double(info.ciphertextSize))
        while next < remote.chunkCount {
            let count = Int(min(Int64(Self.chunkBytes), info.ciphertextSize - offset))
            try output.seek(toOffset: UInt64(offset))
            var chunk = try AttachmentCrypto.read(output, count: partialBytes)
            while chunk.count < count {
                let start = chunk.count, index = next, transfer = remote.transferID
                let size = try await bandwidth.acquire(upTo: count - start, direction: .download, deadline: deadline, check: check)
                let part = AttachmentChunkPart(offset: start, count: size, total: count)
                let bytes = try await retrying(until: min(deadline, .now + .seconds(30)), operation: "downloadChunk") { attempt in
                    if attempt > 0 {
                        var left = size
                        while left > 0 { left -= try await self.bandwidth.acquire(upTo: left, direction: .download, deadline: deadline, check: check) }
                    }
                    try await check()
                    let r = try await self.request(info.id, transfer: transfer, index: index, method: "GET", range: part.rangeHeader)
                    return try await self.responses.perform(r, session: self.session, maxBytes: size, part: part)
                }
                try await check()
                try output.write(contentsOf: bytes)
                chunk.append(bytes)
                await progress(Double(offset + Int64(chunk.count)) / Double(info.ciphertextSize))
            }
            guard Self.hash(chunk) == hashes[next] else {
                try output.truncate(atOffset: UInt64(offset))
                throw ClientFailure(.attachmentIntegrity)
            }
            partialBytes = 0
            offset += Int64(count)
            next += 1
        }
        try output.synchronize()
        do {
            try await attachmentWork(on: Self.verification) {
                try AttachmentCrypto.validateCiphertext(info: info, lease: lease, source: partial)
            }
        } catch {
            try lease.check()
            try? FileManager.default.removeItem(at: partial)
            throw ClientFailure(.attachmentIntegrity)
        }
        try await check()
        if FileManager.default.fileExists(atPath: destination.path) { try FileManager.default.removeItem(at: destination) }
        try FileManager.default.moveItem(at: partial, to: destination)
    }

    private static func hash(_ data: Data) -> String { SHA384.hash(data: data).map { String(format: "%02x", $0) }.joined() }

    private func authorized(_ authorize: @escaping @Sendable () async throws -> Void, until deadline: ContinuousClock.Instant) async throws {
        try await withThrowingTaskGroup(of: Void.self) { group in
            group.addTask { try await authorize() }
            group.addTask { try await Task.sleep(until: deadline); throw URLError(.timedOut) }
            defer { group.cancelAll() }
            _ = try await group.next()
        }
    }

    static func retryable(_ error: Error) -> Bool {
        if let error = error as? URLError {
            return [.timedOut, .networkConnectionLost, .notConnectedToInternet, .cannotConnectToHost, .cannotFindHost, .dnsLookupFailed].contains(error.code)
        }
        if let error = error as? ClientFailure, let status = error.httpStatus {
            return error.code != ClientErrorCode.maintenance.rawValue && (status == 408 || status == 429 || status >= 500)
        }
        return false
    }

    private func retrying<T: Sendable>(until deadline: ContinuousClock.Instant, operation: StaticString,
                                       _ send: @escaping @Sendable (Int) async throws -> T) async throws -> T {
        for attempt in 0..<4 {
            try Task.checkCancellation()
            guard ContinuousClock.now < deadline else { throw URLError(.timedOut) }
            let span = ClientLog.shared.begin()
            do {
                let result = try await withThrowingTaskGroup(of: T.self) { group in
                    group.addTask { try await send(attempt) }
                    group.addTask { try await Task.sleep(until: deadline); throw URLError(.timedOut) }
                    defer { group.cancelAll() }
                    guard let first = try await group.next() else { throw CancellationError() }; return first
                }
                ClientLog.shared.finish(span, .network, operation)
                return result
            } catch {
                ClientLog.shared.finish(span, .network, operation, error: error)
                try Task.checkCancellation()
                guard attempt < 3, Self.retryable(error) else { throw error }
                let delay = max(Double((error as? ClientFailure)?.retryAfter ?? 0), 0.25 * pow(2, Double(attempt))) + Double.random(in: 0...0.15)
                guard ContinuousClock.now.advanced(by: .seconds(delay)) < deadline else { throw error }
                try await Task.sleep(for: .seconds(delay))
            }
        }
        throw ClientFailure(.attachmentUnavailable)
    }
}

struct AttachmentChunkPart: Sendable {
    let offset: Int
    let count: Int
    let total: Int

    private var bounds: String { "\(offset)-\(offset + count - 1)" }
    var rangeHeader: String { "bytes=\(bounds)" }

    func matches(_ response: HTTPURLResponse) -> Bool {
        response.statusCode == 206 && response.value(forHTTPHeaderField: "Content-Range") == "bytes \(bounds)/\(total)"
    }
}

/// URLSession delivers bounded buffers instead of iterating every byte through
/// an async iterator. All requests share the session's connection pool.
final class AttachmentResponseDelegate: NSObject, URLSessionDataDelegate, @unchecked Sendable {
    private let trust: (any URLSessionDelegate)?
    init(trust: (any URLSessionDelegate)?) { self.trust = trust }
    func urlSession(_ session: URLSession, didReceive challenge: URLAuthenticationChallenge,
                    completionHandler: @escaping @Sendable (URLSession.AuthChallengeDisposition, URLCredential?) -> Void) {
        if trust?.urlSession?(session, didReceive: challenge, completionHandler: completionHandler) == nil {
            completionHandler(.performDefaultHandling, nil)
        }
    }
    private let lock = NSLock()
    private var requests: [Int: AttachmentResponse] = [:]
    private var closed = false

    func close(session: URLSession) {
        // Request creation and closure share one admission lock. A cancelled
        // task may still reach perform(), including through a copied transport.
        let shouldInvalidate = lock.withLock {
            guard !closed else { return false }
            closed = true
            return true
        }
        // Invalidation can deliver delegate callbacks; never hold their lock.
        if shouldInvalidate { session.invalidateAndCancel() }
    }

    func perform(_ request: URLRequest, session: URLSession, maxBytes: Int, part: AttachmentChunkPart? = nil) async throws -> Data {
        let response = AttachmentResponse(maxBytes: maxBytes, part: part)
        return try await withTaskCancellationHandler {
            try Task.checkCancellation()
            return try await withCheckedThrowingContinuation { continuation in
                let task = lock.withLock { () -> URLSessionDataTask? in
                    guard !closed else { return nil }
                    let task = session.dataTask(with: request)
                    // Publish the continuation before the task can be observed
                    // by close() or receive a cancellation completion callback.
                    response.prepare(task, continuation: continuation)
                    requests[task.taskIdentifier] = response
                    return task
                }
                guard let task else { continuation.resume(throwing: CancellationError()); return }
                response.resume(task)
            }
        } onCancel: { response.cancel() }
    }

    func urlSession(_ session: URLSession, didBecomeInvalidWithError error: Error?) {
        let pending = lock.withLock {
            closed = true
            let pending = Array(requests.values)
            requests.removeAll()
            return pending
        }
        // Ensure every continuation completes even if invalidation precedes an
        // individual task's completion. Late task callbacks then find no entry.
        for response in pending { response.finish(error ?? URLError(.cancelled)) }
    }

    func urlSession(_ session: URLSession, task: URLSessionTask, willPerformHTTPRedirection response: HTTPURLResponse,
                    newRequest request: URLRequest, completionHandler: @escaping (URLRequest?) -> Void) {
        completionHandler(nil)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive response: URLResponse,
                    completionHandler: @escaping (URLSession.ResponseDisposition) -> Void) {
        let pending = lock.withLock { requests[dataTask.taskIdentifier] }
        completionHandler(pending?.receive(response) == true ? .allow : .cancel)
    }
    func urlSession(_ session: URLSession, dataTask: URLSessionDataTask, didReceive data: Data) {
        lock.withLock { requests[dataTask.taskIdentifier] }?.append(data)
    }
    func urlSession(_ session: URLSession, task: URLSessionTask, didCompleteWithError error: Error?) {
        lock.withLock { requests.removeValue(forKey: task.taskIdentifier) }?.finish(error)
    }
}

private final class AttachmentResponse: @unchecked Sendable {
    private let lock = NSLock()
    private let maxBytes: Int
    private let part: AttachmentChunkPart?
    private var limit: Int
    private var data = Data()
    private var response: HTTPURLResponse?
    private var task: URLSessionDataTask?
    private var continuation: CheckedContinuation<Data, Error>?
    private var cancelled = false
    private var failure: Error?

    init(maxBytes: Int, part: AttachmentChunkPart?) {
        self.maxBytes = maxBytes; self.part = part; limit = maxBytes
    }
    func prepare(_ task: URLSessionDataTask, continuation: CheckedContinuation<Data, Error>) {
        lock.withLock { self.task = task; self.continuation = continuation }
    }
    func resume(_ task: URLSessionDataTask) {
        let cancel = lock.withLock { cancelled }
        if cancel { task.cancel() }
        task.resume()
    }
    func cancel() {
        let task = lock.withLock { cancelled = true; return task }
        task?.cancel()
    }
    func receive(_ result: URLResponse) -> Bool {
        lock.withLock {
            guard let response = result as? HTTPURLResponse else { failure = ClientFailure(.invalidResponse); return false }
            self.response = response
            let success = (200..<300).contains(response.statusCode)
            limit = success ? maxBytes : 4096
            if success, part == nil, response.statusCode != 204 { failure = ClientFailure(.invalidResponse); return false }
            if success, let part {
                guard response.value(forHTTPHeaderField: "Content-Type") == "application/octet-stream",
                      part.matches(response),
                      response.expectedContentLength < 0 || response.expectedContentLength == Int64(part.count) else {
                    failure = ClientFailure(.attachmentIntegrity); return false
                }
            }
            guard response.expectedContentLength <= Int64(limit) else {
                failure = ClientFailure(.attachmentInvalid); return false
            }
            data.reserveCapacity(min(limit, AttachmentTransport.chunkBytes))
            return true
        }
    }
    func append(_ bytes: Data) {
        let task = lock.withLock { () -> URLSessionDataTask? in
            guard failure == nil, bytes.count <= limit - data.count else {
                failure = failure ?? ClientFailure(part == nil ? .attachmentInvalid : .attachmentIntegrity); return self.task
            }
            data.append(bytes); return nil
        }
        task?.cancel()
    }
    func finish(_ error: Error?) {
        let result: (CheckedContinuation<Data, Error>?, Result<Data, Error>) = lock.withLock {
            defer { continuation = nil; task = nil; data = Data() }
            if cancelled { return (continuation, .failure(CancellationError())) }
            if let error = failure ?? error { return (continuation, .failure(error)) }
            guard let response else { return (continuation, .failure(ClientFailure(.invalidResponse))) }
            guard (200..<300).contains(response.statusCode) else {
                return (continuation, .failure(ClientFailure.transferResponse(data: data, status: response.statusCode,
                    retryAfter: response.value(forHTTPHeaderField: "Retry-After"))))
            }
            if part != nil, data.count != limit { return (continuation, .failure(ClientFailure(.attachmentIntegrity))) }
            return (continuation, .success(data))
        }
        result.0?.resume(with: result.1)
    }
}
