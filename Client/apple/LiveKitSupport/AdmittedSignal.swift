import Foundation

// The ordinary SDK socket and the admitted binary stream share the SDK's
// response ordering, connection identity checks, timers and JOIN completion.
protocol SignalSocket: AnyObject, Sendable {
    func send(data: Data) async throws
    func close()
    func observe(_ client: SignalClient) -> AnyTaskCancellable
}

extension WebSocket: SignalSocket {
    nonisolated func observe(_ client: SignalClient) -> AnyTaskCancellable {
        subscribe(client) { observer, message in
            await observer.onWebSocketMessage(message, from: self)
        } onFailure: { observer, error in
            await observer.onWebSocketFailure(error, from: self)
        }
    }
}

/// One admitted duplex stream. The optional opening bytes are just the native
/// publisher SessionDescription. The gateway owns the endpoint and credential.
public final class ChirpSignal: SignalSocket {
    public typealias Open = @Sendable (Data?) async throws -> ChirpSignal

    private let messages: AsyncThrowingStream<Data, Error>
    private let write: @Sendable (Data) async throws -> Void
    private let finish: @Sendable () -> Void

    public init(messages: AsyncThrowingStream<Data, Error>,
                send: @escaping @Sendable (Data) async throws -> Void,
                close: @escaping @Sendable () -> Void) {
        self.messages = messages
        write = send
        finish = close
    }

    func send(data: Data) async throws { try await write(data) }
    func close() { finish() }

    /// Choose the send packet duration when the admitted SFU leaves it open.
    /// Shorter packets give the first authorized capture an earlier encode slot.
    static func preferShortOpusPackets(in answer: String) -> String {
        var document = SDP(parsing: answer)
        for i in document.mediaSections.indices {
            let section = document.mediaSections[i]
            guard section.mediaType == "audio", section.isRTP,
                  section.lines[0].split(separator: " ").dropFirst().first != "0",
                  section.direction != .sendonly, section.direction != .inactive,
                  let opus = section.payload(forCodec: "opus"),
                  section.attributeValue("ptime") == nil else { continue }
            if let maximum = section.attributeValue("maxptime"), (Int(maximum) ?? 0) < 10 { continue }
            let parameters = section.fmtp(forPayload: opus)?.parameters ?? []
            let compatible = parameters.allSatisfy { parameter in
                let parts = parameter.split(separator: "=", maxSplits: 1, omittingEmptySubsequences: false)
                guard parts.first?.trimmingCharacters(in: .whitespaces).lowercased() == "minptime" else { return true }
                return parts.count == 2 && (1...10).contains(Int(parts[1].trimmingCharacters(in: .whitespaces)) ?? 0)
            }
            if compatible { document.mediaSections[i].lines.append("a=ptime:10") }
        }
        return document.write()
    }

    func observe(_ client: SignalClient) -> AnyTaskCancellable {
        Task { [weak client] in
            do {
                for try await message in messages {
                    guard let client, !Task.isCancelled else { return }
                    await client.onWebSocketMessage(.data(message), from: self)
                }
            } catch {
                // Surface the same failure for EOF and transport errors. Never
                // include wire data or interpret errors as permission to retry.
            }
            await client?.onWebSocketFailure(LiveKitError(.network), from: self)
        }.cancellable()
    }
}

extension Room {
    // Room needs a non-Cloud origin for its state machine. The admitted
    // SignalClient never builds, validates or dials a URL.
    static let admittedOrigin = "wss://admitted.invalid"
    var requiresAdmission: Bool { signalClient.requiresAdmission }

    public func connectChirp(open: @escaping ChirpSignal.Open) async throws {
        try await signalClient.install(open)
        try await connect(url: Self.admittedOrigin, token: "",
                          connectOptions: ConnectOptions(autoSubscribe: false, enableMicrophone: false))
        guard case .publisherOnly = _state.transport else {
            await disconnect()
            throw LiveKitError(.invalidState)
        }
    }
}
