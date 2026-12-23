import SwiftUI

struct AudioPresetSettingsView: View {
    @Environment(\.dismiss) private var dismiss
    @ObservedObject var call: CallController
    @ObservedObject private var audio: CallAudioController
    @State private var selection: AudioPreset
    @State private var errorMessage: ClientFailure?
    @State private var deviceError: ClientFailure?
    #if os(macOS)
    @State private var tab = MacAudioSettingsTab.devices
    #endif

    init(call: CallController) {
        self.call = call
        audio = call.audio
        _selection = State(initialValue: call.audioPreset)
    }

    private var canApplySelection: Bool {
        !call.isChangingAudioPreset && (selection != call.audioPreset || call.audioPresetNeedsRetry)
    }

    var body: some View {
        NavigationStack {
            ChirpForm {
                #if os(macOS)
                Section {
                    MacPageHeading(title: "声音设置", symbol: "speaker.wave.2").containerValue(\.macFormRole, .heading)
                    Picker("声音设置分类", selection: $tab) {
                        Text("设备与试音").tag(MacAudioSettingsTab.devices)
                        Text("播放与提示音").tag(MacAudioSettingsTab.playback)
                        Text("声音处理").tag(MacAudioSettingsTab.processing)
                    }
                    .pickerStyle(.segmented).labelsHidden()
                    .frame(maxWidth: .infinity)
                    .containerValue(\.macFormRole, .plain)
                }
                if let failure = deviceError ?? audio.error { ChirpFailureNotice(failure) }
                if let failure = call.error { ChirpFailureNotice(failure, dismiss: call.dismissError) }
                switch tab {
                case .devices:
                    AudioDeviceSettingsSection(audio: audio,
                                               disabled: call.isBusy || call.isChangingAudioPreset || call.isChangingMicrophone,
                                               error: $deviceError)
                    AppVolumeSection(audio: audio, showMicrophone: true, showPlayback: false)
                case .playback:
                    AppVolumeSection(audio: audio, showMicrophone: false, showPlayback: true)
                    CallListeningSettingsSection(call: call)
                    RoomCuesSettingsSection(audio: audio)
                case .processing:
                    presetSections
                    VoiceActivationSettingsSection(activation: audio.voiceActivation,
                                                   capturing: call.isConnected && call.isMicrophoneEnabled,
                                                   muted: call.isMuted)
                }
                #else
                if let failure = deviceError ?? audio.error { ChirpFailureNotice(failure) }
                if let failure = call.error { ChirpFailureNotice(failure, dismiss: call.dismissError) }
                CallAudioSettingsSections(call: call, audio: audio, deviceError: $deviceError)
                presetSections
                #endif
            }
            #if os(iOS)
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
            #else
            .safeAreaInset(edge: .bottom, spacing: 0) {
                VStack(alignment: .leading, spacing: 10) {
                    if canApplySelection {
                        Text("切换时声音可能短暂中断。麦克风的静音状态不会改变。")
                            .foregroundStyle(ChirpTheme.secondary).fixedSize(horizontal: false, vertical: true)
                    }
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 12) {
                            CallMuteButton(call: call)
                            Spacer(minLength: 0)
                            presetActions
                        }
                        VStack(alignment: .leading, spacing: 10) {
                            CallMuteButton(call: call)
                            HStack(spacing: 12) { Spacer(minLength: 0); presetActions }
                        }
                    }
                }.macSheetFooter()
            }
            .onChange(of: selection) { errorMessage = nil }
            #endif
            .interactiveDismissDisabled(call.isChangingAudioPreset)
        }
        .onAppear { ClientLog.shared.record(.navigation, "audioSettings") }
        .monitorAudioSettings(audio, error: $deviceError)
        #if os(macOS)
        .frame(minWidth: 460, idealWidth: 560, minHeight: 420, idealHeight: 620)
        #endif
    }

    #if os(macOS)
    @ViewBuilder private var presetActions: some View {
        Button(selection == call.audioPreset ? "关闭" : "不应用预设并关闭") { dismiss() }
            .disabled(call.isChangingAudioPreset)
        if call.isChangingAudioPreset { ProgressView().controlSize(.small) }
        else if canApplySelection { applyButton }
    }
    #endif

    private var applyButton: some View {
        Button("应用此预设", action: apply)
            .chirpPrimaryAction().controlSize(.large)
            .disabled(!call.canChangeAudioPreset)
            .accessibilityIdentifier("apply-audio-preset")
    }

    @ViewBuilder private var presetSections: some View {
        Section(header: Text("音频预设").foregroundStyle(ChirpTheme.secondary)) {
            AudioPresetPicker(selection: $selection).disabled(call.isChangingAudioPreset)
            #if os(iOS)
            if canApplySelection {
                Label("切换时声音可能短暂中断。麦克风的静音状态不会改变。", systemImage: "info.circle")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
            #endif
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
                #if os(macOS)
                Text("关闭主窗口会自动静音，通话仍会继续。")
                #endif
            }.foregroundStyle(ChirpTheme.secondary)
        }
    }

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

struct AudioPresetPicker: View {
    @Binding var selection: AudioPreset

    var body: some View {
        #if os(macOS)
        Picker("处理方式", selection: $selection) {
            ForEach(AudioPreset.allCases) { preset in MessageText(preset.title).tag(preset) }
        }
        .pickerStyle(.radioGroup)
        .accessibilityIdentifier("audio-preset-picker")
        MessageText(selection.explanation).font(.callout).foregroundStyle(ChirpTheme.secondary)
        #else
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
        #endif
    }
}
