import SwiftUI
#if os(iOS)
import AVKit

struct AudioDeviceSettingsSection: View {
    @ObservedObject var audio: CallAudioController
    let disabled: Bool
    @Binding var error: ClientFailure?

    var body: some View {
        Section(header: Text("麦克风与播放设备").foregroundStyle(ChirpTheme.secondary)) {
            Picker(selection: Binding(get: { audio.devices.inputID }, set: { id in
                perform { try await audio.selectInput(id) }
            })) {
                MessageText("系统默认").tag("system")
                ForEach(audio.devices.inputs) { Text($0.name).tag($0.id) }
            } label: {
                MessageLabel("输入设备", systemImage: "mic").labelStyle(PhoneSectionIcon(colors: ChirpTheme.teal))
            }
            .accessibilityIdentifier("audio-input-device")
            Picker(selection: Binding(get: { audio.output }, set: { output in
                perform { try await audio.preferOutput(output) }
            })) {
                MessageText("跟随系统").tag(CallAudioOutput.system)
                MessageText("扬声器").tag(CallAudioOutput.speaker)
                if audio.devices.supportsReceiver {
                    MessageText("听筒").tag(CallAudioOutput.receiver)
                }
            } label: {
                MessageLabel("输出设备", systemImage: "speaker.wave.2").chirpSectionIcon()
            }
            .pickerStyle(.menu)
            .accessibilityIdentifier("audio-output-device")
            HStack {
                MessageLabel("耳机与蓝牙", systemImage: "headphones").labelStyle(PhoneSectionIcon(colors: ChirpTheme.violet))
                Spacer(minLength: 4)
                CallAudioRoutePicker().frame(width: 44, height: 44)
                    .accessibilityLabel("耳机与蓝牙")
            }
            if !audio.devices.inputName.isEmpty {
                LabeledContent {
                    Text(audio.devices.inputName).foregroundStyle(ChirpTheme.secondary).multilineTextAlignment(.trailing)
                } label: { MessageText("当前输入") }
            }
            if !audio.devices.outputName.isEmpty {
                LabeledContent {
                    MessageText(audio.devices.outputTitle).foregroundStyle(ChirpTheme.secondary).multilineTextAlignment(.trailing)
                } label: { MessageText("当前输出") }
                .accessibilityElement(children: .ignore)
                .accessibilityLabel("当前输出")
                .messageAccessibilityValue(audio.devices.outputTitle)
                .accessibilityIdentifier("audio-current-output")
            }
            if audio.devices.fellBackToDefault {
                MessageLabel("原设备已断开，已回退到系统默认设备", systemImage: "exclamationmark.triangle")
                    .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
                    .listRowBackground(ChirpTheme.warning.background)
            }
            if audio.isChangingDevice { ProgressView("正在切换音频设备") }
        }
        .disabled(disabled || audio.hasPendingWork || !audio.isAvailable)
    }

    private func perform(_ action: @escaping @MainActor () async throws -> Void) {
        error = nil
        Task { @MainActor in
            do { try await action() }
            catch is CancellationError { return }
            catch { self.error = ClientFailure.capture(error, fallback: .audioDeviceChangeFailed) }
        }
    }
}


struct RoomCuesSettingsSection: View {
    @ObservedObject var audio: CallAudioController

    var body: some View {
        Section {
            Toggle("成员进出提示", isOn: Binding(get: { audio.membershipSounds }, set: { audio.setMembershipSounds($0) }))
                .accessibilityIdentifier("room-membership-sounds")
        } header: {
            Text("房间提示音").foregroundStyle(ChirpTheme.secondary)
        } footer: {
            Text("有人加入或离开时播放语音。核验邀请和安全提醒单独播放。")
        }
    }
}

struct CallListeningSettingsSection: View {
    @ObservedObject var call: CallController

    var body: some View {
        if call.hasSession {
            Section(header: Text("通话声音").foregroundStyle(ChirpTheme.secondary)) {
                Toggle(isOn: Binding(get: { call.listening }, set: { if $0 != call.listening { call.toggleListening() } })) {
                    MessageLabel("收听房间音频", systemImage: "ear").chirpSectionIcon()
                }
                .accessibilityIdentifier("listen-to-call")
                if !call.listening && !call.isMuted {
                    Label("已暂停收听，麦克风仍开启。", systemImage: "mic.fill")
                        .foregroundStyle(ChirpTheme.warning.foreground)
                        .listRowBackground(ChirpTheme.warning.background)
                }
                VStack(alignment: .leading, spacing: 8) {
                    MessageText("暂停收听只会关闭本机播放，不会让麦克风静音。")
                        .font(.subheadline).foregroundStyle(ChirpTheme.secondary)
                    MessageLabel(call.audioInterruption?.status ?? call.status,
                                 systemImage: call.audioInterruption == nil ? "waveform" : "exclamationmark.circle")
                        .font(.footnote.weight(.medium))
                        .foregroundStyle(call.audioInterruption == nil ? ChirpTheme.secondary : ChirpTheme.warning.foreground)
                }
                .padding(.vertical, 4)
                if call.canResumeAudio {
                    Button("恢复音频", action: call.resumeAudio).accessibilityIdentifier("resume-call-audio")
                        .chirpPrimaryAction()
                }
            }
        }
    }
}

struct CallAudioSettingsSections: View {
    @ObservedObject var call: CallController
    @ObservedObject var audio: CallAudioController
    @Binding var deviceError: ClientFailure?

    var body: some View {
        AudioDeviceSettingsSection(audio: audio,
                                   disabled: call.isBusy || call.isChangingAudioPreset || call.isChangingMicrophone,
                                   error: $deviceError)
        CallListeningSettingsSection(call: call)
        RoomCuesSettingsSection(audio: audio)
        VoiceActivationSettingsSection(activation: audio.voiceActivation, capturing: call.isConnected && call.isMicrophoneEnabled, muted: call.isMuted)
    }
}
#endif

extension View {
    func monitorAudioSettings(_ audio: CallAudioController, error failure: Binding<ClientFailure?>) -> some View {
        task { @MainActor in
            var releaseSession: (() -> Void)?
            do { releaseSession = try await audio.acquireSettingsSession() }
            catch is CancellationError { return }
            catch { failure.wrappedValue = .capture(error, fallback: .audioDeviceChangeFailed) }
            defer { releaseSession?() }
            guard !Task.isCancelled else { return }
            await audio.refresh()
            while !Task.isCancelled {
                audio.voiceActivation.refresh()
                do { try await Task.sleep(for: .milliseconds(100)) } catch { return }
            }
        }
    }
}

// A local test never creates a LiveKit room or a membership reservation.
struct MicrophoneTestView: View {
    #if os(iOS)
    @Environment(\.dismiss) private var dismiss
    @Environment(\.openURL) private var openURL
    #endif
    @ObservedObject var audio: CallAudioController
    @ObservedObject private var activation: VoiceActivationController
    @AppStorage(AudioPreset.preferenceKey) private var preset: AudioPreset = .defaultPreset
    @State private var testEnd: Date?
    @State private var request: UUID?
    @State private var owner = UUID()
    private let requestMicrophoneAccess: @MainActor () async -> Bool
    @State private var error: ClientFailure?

    #if os(iOS)
    private var testMeter: some View {
        VoiceInputMeter(activation: activation, capturing: audio.testPhase == .measuring,
                        identifier: "microphone-test-level")
    }
    #endif

    init(audio: CallAudioController,
         requestMicrophoneAccess: @escaping @MainActor () async -> Bool = { await MicrophoneAuthorization.request() }) {
        self.audio = audio
        self.requestMicrophoneAccess = requestMicrophoneAccess
        activation = audio.voiceActivation
    }

    var body: some View {
        Group {
            #if os(macOS)
            MacSoundSettings(subtitle: "入房前可以先试听自己的声音。") { page in
                if let failure = error ?? audio.error {
                    ChirpFailureNotice(failure)
                    if failure.code == ClientErrorCode.microphonePermissionRequired.rawValue {
                        MacPermissionHelp(message: "在「隐私与安全性」→「麦克风」中允许 Chirp 访问。")
                            .frame(maxWidth: .infinity)
                    }
                }
                switch page {
                case .devices:
                    MacSoundDevices(audio: audio, disabled: request != nil, error: $error) {
                        if audio.testPhase == .idle && request == nil {
                            HStack(spacing: 12) {
                                Text("仅在本机录音，最多 10 秒。可回听最后 3 秒。")
                                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                                    .fixedSize(horizontal: false, vertical: true)
                                Spacer(minLength: 0)
                                Button { request = UUID() } label: {
                                    Label("开始试音", systemImage: "waveform")
                                }
                                .macAction(.secondary, compact: true)
                                .disabled(audio.hasPendingWork)
                                .accessibilityIdentifier("start-microphone-test")
                            }
                        }
                    } listening: {
                        Text("仅调节 Chirp，不改变 Mac 系统音量。")
                            .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    }
                case .processing:
                    MacSoundPresets(selection: $preset, current: nil, disabled: audio.hasPendingWork || request != nil,
                                    status: "此预设用于下次麦克风测试和通话。")
                    VoiceActivationSettingsSection(activation: activation, capturing: audio.testPhase == .measuring,
                                                   muted: false, testing: true)
                }
            } footer: {
                if request != nil || audio.testPhase != .idle { macTestControls }
            }
            #else
            NavigationStack {
                ChirpForm {
                    microphoneTestSection
                    AudioDeviceSettingsSection(audio: audio, disabled: request != nil, error: $error)
                    RoomCuesSettingsSection(audio: audio)
                    Section {
                        AudioPresetPicker(selection: $preset).disabled(audio.hasPendingWork || request != nil)
                    } header: {
                        Text("音频预设").foregroundStyle(ChirpTheme.secondary)
                    } footer: {
                        Text("此预设用于下次麦克风测试和通话。")
                    }
                    VoiceActivationSettingsSection(activation: activation, capturing: audio.testPhase == .measuring, muted: false, testing: true)
                }
                .messageNavigationTitle("入房前声音设置")
                .navigationBarTitleDisplayMode(.inline)
                .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } } }
            }
            #endif
        }
        .onChange(of: audio.testPhase) {
            testEnd = audio.testPhase == .measuring ? Date().addingTimeInterval(10) : nil
        }
        .task(id: request) {
            guard request != nil else { return }
            defer { request = nil }
            error = nil
            do {
                let granted = await requestMicrophoneAccess()
                try Task.checkCancellation()
                guard granted else { throw ClientFailure(.microphonePermissionRequired) }
                try await audio.startTest(preset: preset, owner: owner)
            } catch is CancellationError { return }
            catch { self.error = .capture(error, fallback: .microphoneTestFailed) }
        }
        .monitorAudioSettings(audio, error: $error)
        .onDisappear { audio.cancelTest(owner: owner) }
    }

    #if os(macOS)
    // Keep stop and playback in reach on both tabs, even when the body scrolls.
    private var macTestControls: some View {
        HStack(spacing: 10) {
            if audio.testPhase == .measuring, let testEnd {
                Label("正在录音", systemImage: "record.circle")
                    .foregroundStyle(ChirpTheme.danger.foreground)
                Text(timerInterval: testEnd.addingTimeInterval(-10)...testEnd, countsDown: true)
                    .monospacedDigit().frame(width: 40)
                VoiceInputMeter(activation: activation, capturing: true, identifier: "microphone-test-level",
                                compact: true)
            } else if audio.testPhase == .playing {
                MessageLabel("正在试听本机录音", systemImage: "speaker.wave.2")
                Spacer()
            } else {
                ProgressView("正在调整测试音频").controlSize(.small)
                Spacer()
            }
            if audio.testPhase != .idle {
                Button { audio.cancelTest(owner: owner) } label: {
                    Label(audio.testPhase == .playing ? "停止播放" : "停止测试", systemImage: "stop.fill")
                }
                .macAction(.neutral, compact: true)
                .accessibilityIdentifier("stop-microphone-test")
            }
            if audio.testPhase == .measuring {
                Button { audio.cancelTest(owner: owner, playSample: true) } label: {
                    Label("停止并试听", systemImage: "play.fill")
                }
                .macAction(.primary, compact: true)
                .accessibilityIdentifier("play-microphone-test")
            }
        }
        .padding(.horizontal, 20).padding(.vertical, 12)
        .frame(maxWidth: .infinity)
        .background(ChirpTheme.raised)
    }
    #else
    private var microphoneTestSection: some View {
        Section {
            VStack(alignment: .leading, spacing: 14) {
                Label("仅在本机试听", systemImage: "waveform")
                    .font(.headline).labelStyle(PhoneSectionIcon(colors: ChirpTheme.teal))
                Text("说几句话，在 10 秒内点「停止并试听」回听最后 3 秒。录音不会上传，也不会存成文件。")
                    .font(.subheadline).lineSpacing(2).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
                testMeter
            }
            .padding(.top, 4)
            .listRowSeparator(.hidden)
            if audio.testPhase == .idle {
                Button {
                    request = UUID()
                } label: {
                    Label("开始麦克风测试", systemImage: "mic.fill")
                        .frame(maxWidth: .infinity)
                }
                .chirpPrimaryAction().controlSize(.large)
                .disabled(request != nil || audio.hasPendingWork)
                .accessibilityIdentifier("start-microphone-test")
                if request != nil { ProgressView("正在调整测试音频") }
            } else {
                if audio.testPhase == .measuring {
                    if let testEnd {
                        LabeledContent("正在录音") {
                            Text(timerInterval: testEnd.addingTimeInterval(-10)...testEnd, countsDown: true)
                                .monospacedDigit().multilineTextAlignment(.trailing)
                        }.foregroundStyle(ChirpTheme.accent)
                    }
                    Button {
                        audio.cancelTest(owner: owner, playSample: true)
                    } label: {
                        Label("停止并试听", systemImage: "play.fill")
                            .frame(maxWidth: .infinity)
                    }
                    .chirpPrimaryAction().controlSize(.large)
                    .accessibilityIdentifier("play-microphone-test")
                }
                Button { audio.cancelTest(owner: owner) } label: {
                    if audio.testPhase == .playing { Label("停止播放", systemImage: "stop.fill") }
                    else { Label("停止测试", systemImage: "stop.fill") }
                }
                .phoneAction(.neutral, expand: true)
                .accessibilityIdentifier("stop-microphone-test")
                if audio.testPhase == .starting || audio.testPhase == .stopping { ProgressView("正在调整测试音频") }
                if audio.testPhase == .playing { MessageText("正在试听本机录音").font(.callout) }
            }
            if let error = error ?? audio.error {
                ChirpFailureNotice(error)
                if error.code == ClientErrorCode.microphonePermissionRequired.rawValue {
                    Button("打开系统设置") {
                        if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                    }
                }
            }
        }
    }
    #endif
}

#if os(iOS)
struct CallAudioRoutePicker: UIViewRepresentable {
    @Environment(\.locale) private var locale
    func makeUIView(context: Context) -> AVRoutePickerView {
        let picker = AVRoutePickerView()
        picker.prioritizesVideoDevices = false
        picker.activeTintColor = UIColor(ChirpTheme.accent)
        picker.tintColor = UIColor(ChirpTheme.accent)
        return picker
    }
    func updateUIView(_ picker: AVRoutePickerView, context: Context) {
        let message: LocalizedMessage = "切换音频路由"
        picker.accessibilityLabel = message.localized(in: locale)
    }
}
#endif
