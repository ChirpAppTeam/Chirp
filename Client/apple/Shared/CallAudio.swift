import Combine
import Foundation

enum CallAudioRoute: String, Codable, Sendable {
    case unknown, speaker, receiver, wired, bluetooth, usb, airPlay, other

    var output: CallAudioOutput {
        switch self {
        case .speaker: .speaker
        case .receiver: .receiver
        default: .system
        }
    }
}
enum CallAudioOutput: String, CaseIterable, Sendable { case system, speaker, receiver }

struct CallAudioDevice: Identifiable, Equatable, Sendable {
    let id: String
    let name: String
}

/// Device names and IDs are UI-only. This type deliberately isn't Codable.
struct CallAudioSnapshot: Equatable, Sendable {
    var inputs: [CallAudioDevice] = []
    var outputs: [CallAudioDevice] = []
    var inputID = "system"
    var outputID = "system"
    var inputName = ""
    var outputName = ""
    var route: CallAudioRoute = .unknown
    var supportsReceiver = false
    var fellBackToDefault = false

    var alternateBuiltInOutput: CallAudioOutput? {
        guard supportsReceiver else { return nil }
        switch route {
        case .speaker: return .receiver
        case .receiver: return .speaker
        default: return nil
        }
    }

    var outputTitle: LocalizedMessage {
        #if os(macOS)
        if !outputName.isEmpty { return "\(outputName)" }
        #endif
        return switch route {
        case .speaker: "扬声器"
        case .receiver: "听筒"
        case .bluetooth: outputName.isEmpty ? "蓝牙耳机" : "\(outputName)"
        default: outputName.isEmpty ? "输出设备" : "\(outputName)"
        }
    }
}

enum CallAudioSystemEvent: Equatable, Sendable {
    case routeChanged, interrupted, takenOverByAnotherApp, systemSleep, resumeRecommended, resumeDeclined, servicesReset
}

enum CallAudioInterruption {
    case needsUser, resuming

    var status: LocalizedMessage {
        switch self {
        case .needsUser: "系统尚未建议恢复，请手动恢复音频"
        case .resuming: "正在恢复音频"
        }
    }
}

enum CallAudioEvent: Sendable {
    case devices(CallAudioSnapshot)
    case system(CallAudioSystemEvent)
    case failed(ClientFailure)
}

@MainActor
protocol CallAudioHardware: AnyObject {
    var onEvent: (@MainActor @Sendable (CallAudioEvent) -> Void)? { get set }
    var isTestPlaying: Bool { get }
    func acquireSettingsSession() async throws -> () -> Void
    func setVoiceActivation(_ control: VoiceActivationControl)
    func refresh() async
    func selectInput(_ id: String) async throws
    func selectOutput(_ id: String) async throws
    func preferOutput(_ output: CallAudioOutput) async throws
    func startTest(preset: AudioPreset) async throws
    func finishTest(playSample: Bool) async throws
}

/// Serializes audio device changes and local microphone tests.
@MainActor
final class CallAudioController: ObservableObject {
    let voiceActivation = VoiceActivationController(defaults: .standard)
    enum TestPhase { case idle, starting, measuring, stopping, playing }
    @Published private(set) var devices = CallAudioSnapshot()
    /// The picker follows the actual route, including changes made by iOS.
    var output: CallAudioOutput { devices.route.output }
    @Published private(set) var testPhase: TestPhase = .idle
    @Published private(set) var isChangingDevice = false
    @Published private(set) var error: ClientFailure?
    #if os(macOS)
    var onOutputChange: ((String?) -> Void)?
    #endif
    var onSystemEvent: (@MainActor (CallAudioSystemEvent) -> Void)?
    private let hardware: (any CallAudioHardware)?
    private var starting: Task<Void, Error>?
    private var metering: Task<Void, Never>?
    private var stopping: Task<Void, Never>?
    private var testID: UUID?
    private var stopID: UUID?
    private var cleanupFailed = false
    private var testOwner: UUID?

    var isAvailable: Bool { hardware != nil }
    var hasPendingWork: Bool { testPhase != .idle || isChangingDevice || stopID != nil }

    init(hardware: (any CallAudioHardware)?) {
        self.hardware = hardware
        hardware?.setVoiceActivation(voiceActivation.control)
        hardware?.onEvent = { [weak self] event in
            guard let self else { return }
            switch event {
            case let .devices(snapshot):
                devices = snapshot
                #if os(macOS)
                onOutputChange?(snapshot.outputID == "system" ? nil : snapshot.outputID)
                #endif
            case let .failed(failure): error = failure; _ = cancelTest()
            case let .system(event):
                switch event {
                case .interrupted, .takenOverByAnotherApp, .systemSleep, .servicesReset: _ = cancelTest()
                default: break
                }
                onSystemEvent?(event)
            }
        }
    }

    func refresh() async { await hardware?.refresh() }

    /// Keeps the system's input and output routes available while the picker is visible.
    func acquireSettingsSession() async throws -> () -> Void {
        guard let hardware else { throw ClientFailure(.audioControlUnavailable) }
        return try await hardware.acquireSettingsSession()
    }

    private func change(_ operation: StaticString = #function, _ action: @escaping @MainActor (any CallAudioHardware) async throws -> Void) async throws {
        guard let hardware else { throw ClientFailure(.audioControlUnavailable) }
        guard !isChangingDevice, testPhase == .idle else { throw ClientFailure(.audioControlBusy) }
        isChangingDevice = true; error = nil
        let task = Task { @MainActor in try await action(hardware); await hardware.refresh() }
        defer { isChangingDevice = false }
        let span = ClientLog.shared.begin()
        do {
            try await task.value
            ClientLog.shared.finish(span, .audio, operation)
        } catch {
            ClientLog.shared.finish(span, .audio, operation, error: error)
            self.error = ClientFailure.capture(error, fallback: .audioDeviceChangeFailed); throw error
        }
    }

    func selectInput(_ id: String) async throws { try await change { try await $0.selectInput(id) } }
    func selectOutput(_ id: String) async throws { try await change { try await $0.selectOutput(id) } }
    func preferOutput(_ output: CallAudioOutput) async throws {
        try await change { try await $0.preferOutput(output) }
    }
    func prepareForCall() async throws {
        await cancelTest()?.value
        if testPhase == .playing { await cancelTest()?.value }
        if cleanupFailed { throw error ?? ClientFailure(.microphoneTestFailed) }
        guard !hasPendingWork else { throw ClientFailure(.audioControlBusy) }
    }

    func startTest(preset: AudioPreset, owner: UUID? = nil) async throws {
        guard let hardware else { throw ClientFailure(.audioControlUnavailable) }
        guard testPhase == .idle, !isChangingDevice, stopID == nil else { throw ClientFailure(.audioControlBusy) }
        let id = UUID()
        testID = id; testOwner = owner; testPhase = .starting; error = nil
        let task = Task { @MainActor in try await hardware.startTest(preset: preset) }
        starting = task
        do {
            try await withTaskCancellationHandler { try await task.value } onCancel: { task.cancel() }
            try Task.checkCancellation()
            guard testID == id else { throw CancellationError() }
            starting = nil; testPhase = .measuring
            metering = Task { @MainActor [weak self] in
                do { try await Task.sleep(for: .seconds(10)) } catch { return }
                guard let self, testID == id, !Task.isCancelled else { return }
                await cancelTest()?.value
            }
        } catch {
            if testID == id {
                if !(error is CancellationError) { self.error = ClientFailure.capture(error, fallback: .microphoneTestFailed) }
                await cancelTest()?.value
            }
            throw error
        }
    }

    @discardableResult
    func cancelTest(owner: UUID? = nil, playSample: Bool = false) -> Task<Void, Never>? {
        if let owner, owner != testOwner { return nil }
        guard testID != nil || testPhase == .playing || cleanupFailed else {
            if !playSample { stopping?.cancel() }
            return stopping
        }
        let pending = starting, previous = stopping, id = UUID()
        testID = nil; stopID = id; starting = nil
        pending?.cancel(); metering?.cancel(); metering = nil
        testPhase = .stopping
        let task = Task { @MainActor [self] in
            await previous?.value
            _ = try? await pending?.value
            do { try await hardware?.finishTest(playSample: playSample); cleanupFailed = false }
            catch { cleanupFailed = true; self.error = ClientFailure.capture(error, fallback: .microphoneTestFailed) }
            guard stopID == id else { return }
            stopID = nil; stopping = nil
            testPhase = cleanupFailed ? .stopping : hardware?.isTestPlaying == true ? .playing : .idle
            if testPhase == .idle { testOwner = nil }
            if testPhase == .playing {
                metering = Task { @MainActor [weak self] in
                    while !Task.isCancelled {
                        do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
                        guard let self else { return }
                        if hardware?.isTestPlaying != true { await cancelTest()?.value; return }
                    }
                }
            }
        }
        stopping = task
        return task
    }
}
