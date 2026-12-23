import SwiftUI
#if os(iOS)
import AVKit
#endif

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

#if os(macOS)
enum MacAudioSettingsTab: Hashable {
    case devices, playback, processing
}

struct AppVolumeSection: View {
    @ObservedObject var audio: CallAudioController
    var showMicrophone = true
    var showPlayback = true

    var body: some View {
        Section {
            if showMicrophone {
                level("麦克风音量", percent: audio.inputPercent, id: "microphone-volume", set: audio.setInputVolume) {
                    switch audio.inputPercent {
                    case 0: Text("别人听不到你的声音。要停止采集，请将麦克风静音。")
                    case 101...: Text("如果听到破音或底噪，请调低麦克风音量。")
                    default: Text("调节后再检测语音激活。你可以在入房前试听。")
                    }
                }
            }
            if showPlayback {
                level("Chirp 播放音量", percent: audio.playbackPercent, id: "playback-volume", set: audio.setPlaybackVolume) {
                    switch audio.playbackPercent {
                    case 0: Text("你将听不到通话、麦克风试听和提示音。")
                    case 101...: Text("只放大通话和麦克风试听，提示音保持原音量。")
                    default: Text("仅调节 Chirp，不改变 Mac 系统音量。")
                    }
                }
                .disabled(audio.testPhase == .stopping || audio.testPhase == .playing)
            }
        } header: {
            Text("音量").foregroundStyle(ChirpTheme.secondary)
        }
    }

    private func level(_ title: LocalizedStringKey, percent: Int, id: String,
                       set: @escaping @MainActor @Sendable (Double) -> Void,
                       @ViewBuilder hint: () -> some View) -> some View {
        VStack(alignment: .leading, spacing: 6) {
            HStack {
                Text(title).font(.headline)
                Text(Double(percent) / 100, format: .percent)
                    .monospacedDigit().foregroundStyle(ChirpTheme.accent)
                Spacer()
                Button("恢复 100%") { set(100) }.disabled(percent == 100)
            }
            Slider(value: Binding(get: { Double(percent) }, set: set), in: MemberVolume.range, step: MemberVolume.step) {
                Text(title)
            } minimumValueLabel: {
                Text(0.0, format: .percent)
            } maximumValueLabel: {
                Text(2.0, format: .percent)
            }
            .labelsHidden()
            .accessibilityValue(Text(Double(percent) / 100, format: .percent))
            .accessibilityIdentifier(id)
            hint().font(.callout)
                .foregroundStyle(percent == 0 ? ChirpTheme.warning.foreground : ChirpTheme.secondary)
        }
        .padding(.vertical, 5)
    }
}
#endif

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
        #if os(macOS)
        AppVolumeSection(audio: audio)
        #endif
        CallListeningSettingsSection(call: call)
        RoomCuesSettingsSection(audio: audio)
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
    #if os(macOS)
    @State private var tab = MacAudioSettingsTab.devices
    #endif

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
                #if os(macOS)
                Section {
                    MacPageHeading(title: "入房前声音设置", symbol: "mic").containerValue(\.macFormRole, .heading)
                    Picker("声音设置分类", selection: $tab) {
                        Text("设备与试音").tag(MacAudioSettingsTab.devices)
                        Text("播放与提示音").tag(MacAudioSettingsTab.playback)
                        Text("声音处理").tag(MacAudioSettingsTab.processing)
                    }
                    .pickerStyle(.segmented).labelsHidden()
                    .frame(maxWidth: .infinity)
                    .containerValue(\.macFormRole, .plain)
                }
                switch tab {
                case .devices:
                    microphoneTestSection
                    AudioDeviceSettingsSection(audio: audio, disabled: request != nil, error: $error)
                    AppVolumeSection(audio: audio, showMicrophone: true, showPlayback: false)
                case .playback:
                    AppVolumeSection(audio: audio, showMicrophone: false, showPlayback: true)
                    RoomCuesSettingsSection(audio: audio)
                case .processing:
                    Section {
                        AudioPresetPicker(selection: $preset).disabled(audio.hasPendingWork || request != nil)
                    } header: {
                        Text("音频预设").foregroundStyle(ChirpTheme.secondary)
                    } footer: {
                        Text("此预设用于下次麦克风测试和通话。")
                    }
                    VoiceActivationSettingsSection(activation: activation, capturing: audio.testPhase == .measuring, muted: false, testing: true)
                }
                #else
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
                #endif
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

    private var microphoneTestSection: some View {
        Section {
            #if os(macOS)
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
