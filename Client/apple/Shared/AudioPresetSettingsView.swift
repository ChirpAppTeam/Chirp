import SwiftUI

struct AudioPresetSettingsView: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var call: CallController
    @ObservedObject private var audio: CallAudioController
    @State private var selection: AudioPreset
    @State private var errorMessage: ClientFailure?
    @State private var deviceError: ClientFailure?

    init(call: CallController) {
        self.call = call
        audio = call.audio
        _selection = State(initialValue: call.audioPreset)
    }

    private var canApplySelection: Bool {
        !call.isChangingAudioPreset && (selection != call.audioPreset || call.audioPresetNeedsRetry)
    }

    var body: some View {
        #if os(macOS)
        macSettings
        #else
        phoneSettings
        #endif
    }

    #if os(macOS)
    private var macSettings: some View {
        MacSoundSettings(subtitle: call.audioInterruption?.status ?? call.microphoneDescription,
                         applying: call.isChangingAudioPreset, inCall: true) { page in
            if let failure = deviceError ?? audio.error { ChirpFailureNotice(failure) }
            if let failure = call.error { ChirpFailureNotice(failure, dismiss: call.dismissError) }
            if let errorMessage { ChirpFailureNotice(errorMessage) }
            if call.canResumeAudio {
                Button("恢复音频", action: call.resumeAudio)
                    .accessibilityIdentifier("resume-call-audio").chirpPrimaryAction()
            }
            switch page {
            case .devices:
                MacSoundDevices(audio: audio,
                                disabled: call.isBusy || call.isChangingAudioPreset || call.isChangingMicrophone,
                                error: $deviceError) {
                    VoiceInputMeter(activation: audio.voiceActivation,
                                    capturing: call.isConnected && call.isMicrophoneEnabled,
                                    identifier: "voice-activation-level")
                } listening: {
                    if call.hasSession {
                        Toggle(isOn: Binding(get: { call.listening }, set: {
                            if $0 != call.listening { call.toggleListening() }
                        })) {
                            HStack(spacing: 10) {
                                Text("收听房间音频").font(.callout)
                                if !call.listening && !call.isMuted {
                                    Text("已暂停收听，麦克风仍开启。")
                                        .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
                                }
                                Spacer(minLength: 0)
                            }
                        }
                        .accessibilityIdentifier("listen-to-call")
                        .help("收听开关只影响本机播放，麦克风静音状态保持不变。")
                    }
                }
            case .processing:
                MacSoundPresets(selection: $selection, current: call.audioPreset,
                                disabled: call.isChangingAudioPreset, status: call.audioProcessingStatus)
                VoiceActivationSettingsSection(activation: audio.voiceActivation,
                                               capturing: call.isConnected && call.isMicrophoneEnabled,
                                               muted: call.isMuted)
            }
        } footer: {
            if canApplySelection || call.isChangingAudioPreset {
                HStack(spacing: 12) {
                    Text("切换预设时声音可能短暂中断。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Spacer(minLength: 0)
                    Button("不应用预设并关闭") { dismiss() }.disabled(call.isChangingAudioPreset)
                        .macAction(.neutral, compact: true)
                    applyButton
                }
                .macSheetFooter()
            }
        }
        .onChange(of: selection) { errorMessage = nil }
        .onAppear { ClientLog.shared.record(.navigation, "audioSettings") }
        .monitorAudioSettings(audio, error: $deviceError)
    }
    #else
    private var phoneSettings: some View {
        NavigationStack {
            ChirpForm {
                if let failure = deviceError ?? audio.error { ChirpFailureNotice(failure) }
                if let failure = call.error { ChirpFailureNotice(failure, dismiss: call.dismissError) }
                CallAudioSettingsSections(call: call, audio: audio, deviceError: $deviceError)
                presetSections
            }
            .messageNavigationTitle("声音设置")
            .navigationBarTitleDisplayMode(.inline)
            .safeAreaInset(edge: .bottom, spacing: 0) {
                if canApplySelection {
                    applyButton.phoneFooter()
                }
            }
            .onChange(of: selection) { errorMessage = nil }
            .toolbar {
                ToolbarItem(placement: .cancellationAction) {
                    Button("关闭") { dismiss() }.disabled(call.isChangingAudioPreset)
                }
                if !call.isMuted {
                    ToolbarItem(placement: .primaryAction) {
                        CallMuteButton(call: call)
                    }
                }
            }
            .interactiveDismissDisabled(call.isChangingAudioPreset)
        }
        .onAppear { ClientLog.shared.record(.navigation, "audioSettings") }
        .monitorAudioSettings(audio, error: $deviceError)
    }
    #endif

    private var applyButton: some View {
        Button(action: apply) {
            #if os(macOS)
            Text(call.isChangingAudioPreset ? "正在切换音频预设" : "应用此预设")
            #else
            Text("应用此预设")
            #endif
        }
            .chirpPrimaryAction().controlSize(.large)
            .disabled(!call.canChangeAudioPreset)
            .accessibilityIdentifier("apply-audio-preset")
    }

    #if os(iOS)
    @ViewBuilder private var presetSections: some View {
        Section(header: Text("音频预设").foregroundStyle(ChirpTheme.secondary)) {
            AudioPresetPicker(selection: $selection).disabled(call.isChangingAudioPreset)
            if canApplySelection {
                Label("切换时声音可能短暂中断。麦克风的静音状态不会改变。", systemImage: "info.circle")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            if call.isChangingAudioPreset {
                ProgressView("正在切换音频预设")
            }
            if let errorMessage { ChirpFailureNotice(errorMessage) }
        }
        Section {
            LabeledContent("当前预设") { MessageText(call.audioPreset.title).foregroundStyle(ChirpTheme.secondary) }
            MessageText(call.audioProcessingStatus).font(.callout)
                .accessibilityIdentifier("audio-preset-status")
        } footer: {
            VStack(alignment: .leading, spacing: 4) {
                MessageText("所有预设都在本机处理音频后再加密发送。")
            }.foregroundStyle(ChirpTheme.secondary)
        }
    }
    #endif

    private func apply() {
        let next = selection
        errorMessage = nil
        Task {
            do { try await call.changeAudioPreset(to: next) }
            catch is CancellationError { return }
            catch { errorMessage = ClientFailure.capture(error, fallback: .audioPresetUnconfirmed) }
        }
    }
}

#if os(iOS)
struct AudioPresetPicker: View {
    @Binding var selection: AudioPreset

    var body: some View {
        VStack(spacing: 10) {
            ForEach(AudioPreset.allCases) { preset in
                let chosen = selection == preset
                Button {
                    selection = preset
                } label: {
                    HStack(alignment: .top, spacing: 12) {
                        Image(systemName: chosen ? "checkmark.circle.fill" : "circle")
                            .font(.title3)
                            .foregroundStyle(chosen ? ChirpTheme.accent : ChirpTheme.border)
                            .padding(.top, 1)
                        VStack(alignment: .leading, spacing: 4) {
                            MessageText(preset.title)
                                .font(.body.weight(.semibold))
                                .foregroundStyle(ChirpTheme.ink)
                            MessageText(preset.explanation)
                                .font(.footnote)
                                .foregroundStyle(ChirpTheme.secondary)
                                .fixedSize(horizontal: false, vertical: true)
                        }
                        Spacer(minLength: 0)
                    }
                    .padding(14)
                    .background(chosen ? ChirpTheme.accentSubtle : ChirpTheme.surfaceSubtle,
                                in: RoundedRectangle(cornerRadius: 14, style: .continuous))
                    .overlay {
                        RoundedRectangle(cornerRadius: 14, style: .continuous)
                            .strokeBorder(chosen ? ChirpTheme.accent : ChirpTheme.separator, lineWidth: chosen ? 1.5 : 0.75)
                            .allowsHitTesting(false)
                    }
                    .contentShape(RoundedRectangle(cornerRadius: 14, style: .continuous))
                }
                .buttonStyle(.plain)
                .accessibilityAddTraits(chosen ? .isSelected : [])
            }
        }
        .padding(.vertical, 4)
        .accessibilityElement(children: .contain)
        .accessibilityLabel("处理方式")
        .accessibilityIdentifier("audio-preset-picker")
    }
}
#endif
