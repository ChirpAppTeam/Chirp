import SwiftUI
#if os(iOS)
import AVKit
#endif

private struct AudioDeviceSettingsSection: View {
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
                #if os(iOS)
                MessageLabel("输入设备", systemImage: "mic").labelStyle(PhoneSectionIcon(colors: ChirpTheme.teal))
                #else
                Text("输入设备")
                #endif
            }
            .accessibilityIdentifier("audio-input-device")
            #if os(macOS)
            Picker("输出设备", selection: Binding(get: { audio.devices.outputID }, set: { id in
                perform { try await audio.selectOutput(id) }
            })) {
                MessageText("系统默认").tag("system")
                ForEach(audio.devices.outputs) { Text($0.name).tag($0.id) }
            }
            .accessibilityIdentifier("audio-output-device")
            #else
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
            #endif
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
                    #if os(iOS)
                    .listRowBackground(ChirpTheme.warning.background)
                    #endif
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

struct CallAudioSettingsSections: View {
    @ObservedObject var call: CallController
    @ObservedObject var audio: CallAudioController
    @Binding var deviceError: ClientFailure?

    var body: some View {
        AudioDeviceSettingsSection(audio: audio,
                                   disabled: call.isBusy || call.isChangingAudioPreset || call.isChangingMicrophone,
                                   error: $deviceError)
        if call.hasSession {
            Section(header: Text("通话声音").foregroundStyle(ChirpTheme.secondary)) {
                Toggle(isOn: Binding(get: { call.listening }, set: { if $0 != call.listening { call.toggleListening() } })) {
                    #if os(iOS)
                    MessageLabel("收听房间音频", systemImage: "ear").chirpSectionIcon()
                    #else
                    MessageText("收听房间音频")
                    #endif
                }
                .accessibilityIdentifier("listen-to-call")
                #if os(iOS)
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
                #else
                MessageText("收听开关只影响本机播放，麦克风静音状态保持不变。")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                MessageText(call.audioInterruption?.status ?? call.status).font(.callout)
                #endif
                if call.canResumeAudio {
                    Button("恢复音频", action: call.resumeAudio).accessibilityIdentifier("resume-call-audio")
                        .chirpPrimaryAction()
                }
            }
        }
        VoiceActivationSettingsSection(activation: audio.voiceActivation, capturing: call.isConnected && call.isMicrophoneEnabled, muted: call.isMuted)
    }
}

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
    @Environment(\.dismiss) private var dismiss
    #if os(iOS)
    @Environment(\.openURL) private var openURL
    #endif
    @ObservedObject var audio: CallAudioController
    @ObservedObject private var activation: VoiceActivationController
    @AppStorage(AudioPreset.preferenceKey) private var preset: AudioPreset = .defaultPreset
    @State private var testEnd: Date?
    @State private var request: UUID?
    @State private var owner = UUID()
    @State private var error: ClientFailure?

    private var testMeter: some View {
        VoiceInputMeter(activation: activation, capturing: audio.testPhase == .measuring,
                        identifier: "microphone-test-level")
    }

    init(audio: CallAudioController) {
        self.audio = audio
        activation = audio.voiceActivation
    }

    var body: some View {
        NavigationStack {
            ChirpForm {
                Section {
                    #if os(macOS)
                    MacPageHeading(title: "入房前声音设置", symbol: "mic")
                    Text("说几句话，在 10 秒内点「停止并试听」，就能听到最后 3 秒。录音不会上传或保存为文件。")
                        .foregroundStyle(ChirpTheme.secondary)
                        .font(.callout).lineSpacing(3).fixedSize(horizontal: false, vertical: true)
                    testMeter
                    #else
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
                    #endif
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
                        #if os(macOS)
                        .help("仅在本机试听")
                        #endif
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
                        #if os(macOS)
                        .macSecondaryAction()
                        #else
                        .phoneAction(.neutral, expand: true)
                        #endif
                        .accessibilityIdentifier("stop-microphone-test")
                        if audio.testPhase == .starting || audio.testPhase == .stopping { ProgressView("正在调整测试音频") }
                        if audio.testPhase == .playing { MessageText("正在试听本机录音").font(.callout) }
                    }
                    if let error = error ?? audio.error {
                        ChirpFailureNotice(error)
                        #if os(iOS)
                        if error.code == ClientErrorCode.microphonePermissionRequired.rawValue {
                            Button("打开系统设置") {
                                if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                            }
                        }
                        #else
                        if error.code == ClientErrorCode.microphonePermissionRequired.rawValue {
                            MacPermissionHelp(message: "在「隐私与安全性」→「麦克风」中允许 Chirp 访问。")
                        }
                        #endif
                    }
                }
                AudioDeviceSettingsSection(audio: audio, disabled: request != nil, error: $error)
                Section {
                    AudioPresetPicker(selection: $preset).disabled(audio.hasPendingWork || request != nil)
                } header: {
                    Text("音频预设").foregroundStyle(ChirpTheme.secondary)
                } footer: {
                    Text("此预设用于下次麦克风测试和通话。")
                }
                VoiceActivationSettingsSection(activation: activation, capturing: audio.testPhase == .measuring, muted: false, testing: true)
            }
            #if os(iOS)
            .messageNavigationTitle("入房前声音设置")
            .navigationBarTitleDisplayMode(.inline)
            .toolbar { ToolbarItem(placement: .confirmationAction) { Button("完成") { dismiss() } } }
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                Button("完成") { dismiss() }.macSheetFooter()
            }
            #endif
            .onChange(of: audio.testPhase) {
                testEnd = audio.testPhase == .measuring ? Date().addingTimeInterval(10) : nil
            }
        }
        .task(id: request) {
            guard request != nil else { return }
            defer { request = nil }
            error = nil
            do {
                let granted = await MicrophoneAuthorization.request()
                try Task.checkCancellation()
                guard granted else { throw ClientFailure(.microphonePermissionRequired) }
                try await audio.startTest(preset: preset, owner: owner)
            } catch is CancellationError { return }
            catch { self.error = .capture(error, fallback: .microphoneTestFailed) }
        }
        .monitorAudioSettings(audio, error: $error)
        .onDisappear { audio.cancelTest(owner: owner) }
        #if os(macOS)
        .frame(minWidth: 440, idealWidth: 520, minHeight: 420, idealHeight: 550)
        #endif
    }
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
