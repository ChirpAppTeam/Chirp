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
        NavigationStack {
            ChirpForm {
                #if os(macOS)
                MacPageHeading(title: "声音设置", symbol: "speaker.wave.2")
                #endif
                if let failure = deviceError ?? audio.error { ChirpFailureNotice(failure) }
                if let failure = call.error { ChirpFailureNotice(failure, dismiss: call.dismissError) }
                CallAudioSettingsSections(call: call, audio: audio, deviceError: $deviceError)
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
        Picker("处理方式", selection: $selection) {
            ForEach(AudioPreset.allCases) { preset in MessageText(preset.title).tag(preset) }
        }
        #if os(macOS)
        .pickerStyle(.radioGroup)
        #else
        .pickerStyle(.inline)
        .labelsHidden()
        .accessibilityLabel("处理方式")
        #endif
        .accessibilityIdentifier("audio-preset-picker")
        MessageText(selection.explanation).font(.callout).foregroundStyle(ChirpTheme.secondary)
            #if os(iOS)
            .fixedSize(horizontal: false, vertical: true)
            .padding(.vertical, 6)
            .listRowBackground(ChirpTheme.controlFill)
            #endif
    }
}
