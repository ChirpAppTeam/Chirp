#if os(macOS)
import SwiftUI

enum MacSoundPage { case devices, processing }

/// The same two pages serve an ongoing call and a private, pre-call test.
/// The presenting view keeps ownership of the test or pending preset change.
struct MacSoundSettings<Content: View, Footer: View>: View {
    @Environment(\.dismiss) private var dismiss
    @State private var page = MacSoundPage.devices
    let subtitle: LocalizedMessage
    var applying = false
    var inCall = false
    @ViewBuilder var content: (MacSoundPage) -> Content
    @ViewBuilder var footer: () -> Footer

    var body: some View {
        VStack(spacing: 0) {
            header
            ScrollView {
                VStack(alignment: .leading, spacing: 12) {
                    content(page)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 20).padding(.vertical, 16)
            }
            .id(page)
            .scrollBounceBehavior(.basedOnSize)
            footer()
        }
        .frame(width: 560, height: 536)
        .foregroundStyle(ChirpTheme.ink)
        .background(ChirpTheme.canvas)
        .toggleStyle(.switch)
        .presentationSizing(.fitted)
        .interactiveDismissDisabled(applying)
        .withPresentationPreferences()
    }

    private var header: some View {
        VStack(alignment: .leading, spacing: 6) {
            Text("声音与麦克风")
                .font(.system(size: 23, weight: .bold, design: .rounded))
                .accessibilityAddTraits(.isHeader)
            MessageText(subtitle).font(.callout).foregroundStyle(ChirpTheme.secondary)
                .frame(maxWidth: 345, alignment: .leading).fixedSize(horizontal: false, vertical: true)
                .help(inCall ? "关闭主窗口会自动静音，通话仍会继续。" : "仅在本机试听")
            HStack(spacing: 22) {
                tab(.devices, title: "设备与音量", symbol: "speaker.wave.2")
                tab(.processing, title: "声音处理", symbol: "waveform")
            }
            .accessibilityElement(children: .contain)
            .accessibilityLabel("声音设置分类")
            .padding(.top, 4)
        }
        .padding(.top, 19).padding(.horizontal, 26)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(alignment: .trailing) {
            GullArtwork(pose: page == .devices ? .music : .mixer, size: 116)
                .padding(.trailing, 54)
        }
        .background(LinearGradient(colors: [ChirpTheme.hero, ChirpTheme.accentSubtle, ChirpTheme.teal.fill],
                                   startPoint: .topLeading, endPoint: .bottomTrailing))
        .overlay(alignment: .topTrailing) {
            Button { dismiss() } label: {
                Image(systemName: "xmark").font(.system(size: 12, weight: .semibold))
                    .frame(width: 28, height: 28)
                    .background(ChirpTheme.surface.opacity(0.8), in: .circle)
                    .background { MacHoverHighlight(shape: Circle()) }
                    .contentShape(.circle)
            }
            .buttonStyle(.plain)
            .accessibilityLabel("关闭声音设置").help("关闭")
            .keyboardShortcut(.cancelAction).disabled(applying)
            .padding(14)
        }
    }

    private func tab(_ destination: MacSoundPage, title: LocalizedStringKey, symbol: String) -> some View {
        let selected = page == destination
        return Button { page = destination } label: {
            Label(title, systemImage: symbol).font(.body.weight(.semibold))
                .foregroundStyle(selected ? ChirpTheme.accent : ChirpTheme.secondary)
                .padding(.horizontal, 4).frame(height: 36)
                .background { MacHoverHighlight(shape: RoundedRectangle(cornerRadius: 8)) }
                .overlay(alignment: .bottom) {
                    if selected { Capsule().fill(ChirpTheme.accent).frame(height: 3) }
                }
                .contentShape(.rect)
        }
        .buttonStyle(.plain)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier(destination == .devices ? "audio-devices-tab" : "audio-processing-tab")
    }
}

struct MacSoundDevices<Input: View, Listening: View>: View {
    @ObservedObject var audio: CallAudioController
    let disabled: Bool
    @Binding var error: ClientFailure?
    @ViewBuilder var input: () -> Input
    @ViewBuilder var listening: () -> Listening

    var body: some View {
        if audio.devices.fellBackToDefault {
            MessageLabel("原设备已断开，已回退到系统默认设备", systemImage: "exclamationmark.triangle")
                .font(.callout).foregroundStyle(ChirpTheme.warning.foreground)
        }
        if audio.isChangingDevice { ProgressView("正在切换音频设备").controlSize(.small) }
        VStack(alignment: .leading, spacing: 10) {
            device(.microphone)
            input()
        }
        .soundPanel()
        VStack(alignment: .leading, spacing: 10) {
            device(.speaker)
            listening()
        }
        .soundPanel()
        Toggle(isOn: Binding(get: { audio.membershipSounds }, set: audio.setMembershipSounds)) {
            HStack(spacing: 12) {
                MacSettingsArt(pose: .chime, tint: ChirpTheme.warning.background, size: 44)
                VStack(alignment: .leading, spacing: 3) {
                    Text("成员进出提示").font(.body.weight(.semibold))
                    Text("有人加入或离开时播放语音。核验邀请和安全提醒单独播放。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
            }
        }
        .accessibilityIdentifier("room-membership-sounds")
        .soundPanel()
    }

    private enum Device { case microphone, speaker }

    @ViewBuilder private func device(_ kind: Device) -> some View {
        let mic = kind == .microphone
        let devices = audio.devices
        let name = mic ? devices.inputName : devices.outputName
        HStack(spacing: 12) {
            MacSettingsArt(pose: mic ? .microphone : .speaker,
                           tint: mic ? ChirpTheme.teal.fill : ChirpTheme.violet.fill, size: 48)
            VStack(alignment: .leading, spacing: 4) {
                Text(mic ? "麦克风" : "扬声器与耳机").font(.title3.weight(.semibold))
                if !name.isEmpty {
                    Text(verbatim: name).font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .lineLimit(1).truncationMode(.middle).help(Text(verbatim: name))
                        .accessibilityIdentifier(mic ? "audio-current-input" : "audio-current-output")
                }
            }
            Spacer(minLength: 0)
            Picker(mic ? "输入设备" : "输出设备", selection: Binding(
                get: { mic ? audio.devices.inputID : audio.devices.outputID },
                set: { select($0, kind: kind) }
            )) {
                MessageText("系统默认").tag("system")
                ForEach(mic ? devices.inputs : devices.outputs) { Text(verbatim: $0.name).tag($0.id) }
            }
            .labelsHidden().pickerStyle(.menu).controlSize(.large)
            .frame(width: 190)
            .disabled(disabled || audio.hasPendingWork || !audio.isAvailable)
            .accessibilityIdentifier(mic ? "audio-input-device" : "audio-output-device")
        }
        let percent = mic ? audio.inputPercent : audio.playbackPercent
        let slider = MacVolumeSlider(channel: mic ? .microphone : .playback, percent: percent,
                                    set: mic ? audio.setInputVolume : audio.setPlaybackVolume)
        HStack(spacing: 10) {
            Text(slider.label).font(.callout).frame(width: 86, alignment: .leading)
            slider
        }
        .disabled(!mic && (audio.testPhase == .stopping || audio.testPhase == .playing))
        if percent == 0 || percent > 100 {
            Group {
                if mic {
                    Text(percent == 0 ? "别人听不到你的声音。要停止采集，请将麦克风静音。" : "如果听到破音或底噪，请调低麦克风音量。")
                } else {
                    Text(percent == 0 ? "你将听不到通话、麦克风试听和提示音。" : "只放大通话和麦克风试听，提示音保持原音量。")
                }
            }
            .font(.callout).foregroundStyle(percent == 0 ? ChirpTheme.warning.foreground : ChirpTheme.secondary)
        }
    }

    private func select(_ id: String, kind: Device) {
        error = nil
        Task {
            do {
                switch kind {
                case .microphone: try await audio.selectInput(id)
                case .speaker: try await audio.selectOutput(id)
                }
            } catch is CancellationError { return }
            catch { self.error = .capture(error, fallback: .audioDeviceChangeFailed) }
        }
    }
}

struct MacVolumeSlider: View {
    enum Channel { case microphone, playback, member }
    let channel: Channel
    let percent: Int
    let set: @MainActor @Sendable (Double) -> Void

    var label: LocalizedStringKey {
        switch channel {
        case .microphone: "麦克风音量"
        case .playback: "播放音量"
        case .member: "本机收听音量"
        }
    }

    private var reset: LocalizedStringKey {
        switch channel {
        case .microphone: "恢复麦克风音量至 100%"
        case .playback: "恢复播放音量至 100%"
        case .member: "恢复 100%"
        }
    }

    private var identifier: String {
        switch channel {
        case .microphone: "microphone-volume"
        case .playback: "playback-volume"
        case .member: "member-playback-volume"
        }
    }

    var body: some View {
        let value = Text(Double(percent) / 100, format: .percent)
        HStack(spacing: 10) {
            // The controller rounds to the same 5% increments without 41 tick marks on screen.
            Slider(value: Binding(get: { Double(percent) }, set: set), in: MemberVolume.range) { Text(label) }
                .labelsHidden()
                .accessibilityValue(value)
                .onKeyPress(.leftArrow) { set(Double(percent) - MemberVolume.step); return .handled }
                .onKeyPress(.rightArrow) { set(Double(percent) + MemberVolume.step); return .handled }
                .accessibilityAdjustableAction { direction in
                    set(Double(percent) + (direction == .increment ? MemberVolume.step : -MemberVolume.step))
                }
                .accessibilityIdentifier(identifier)
            value.monospacedDigit().font(.callout.weight(.semibold))
                .foregroundStyle(ChirpTheme.accent).frame(width: 43, alignment: .trailing)
                .accessibilityIdentifier(channel == .member ? "member-volume-value" : identifier + "-value")
            Button { set(100) } label: {
                Image(systemName: "arrow.counterclockwise").font(.callout.weight(.semibold))
                    .frame(width: 24, height: 24).contentShape(.circle)
                    .background { MacHoverHighlight(shape: Circle()) }
            }
            .buttonStyle(.plain).disabled(percent == 100)
            .accessibilityLabel(reset).help(reset)
            .accessibilityIdentifier(channel == .member ? "member-volume-reset" : identifier + "-reset")
        }
    }
}

struct MacSoundPresets: View {
    @Binding var selection: AudioPreset
    let current: AudioPreset?
    let disabled: Bool
    let status: LocalizedMessage

    var body: some View {
        VStack(alignment: .leading, spacing: 8) {
            HStack {
                Text("音频预设").font(.title3.weight(.semibold)).accessibilityAddTraits(.isHeader)
                Spacer()
                Label("本机处理", systemImage: "lock.shield")
                    .font(.callout).foregroundStyle(ChirpTheme.teal.ink)
                    .messageHelp("所有预设都在本机处理音频后再加密发送。")
            }
            VStack(spacing: 3) {
                ForEach(AudioPreset.allCases) { preset in
                    option(preset)
                }
            }
            .disabled(disabled)
            .accessibilityElement(children: .contain)
            .accessibilityLabel("处理方式")
            .accessibilityIdentifier("audio-preset-picker")
            MessageLabel(status, systemImage: current == nil ? "clock" : "waveform")
                .font(.callout.weight(.medium)).foregroundStyle(ChirpTheme.accent)
                .accessibilityIdentifier("audio-preset-status")
        }
        .soundPanel()
    }

    private func summary(_ preset: AudioPreset) -> LocalizedStringKey {
        switch preset {
        case .apple: "在系统降噪的基础上，再用 RNNoise 过滤背景声。"
        case .appleOnly: "由系统消除回声、降低噪声并自动调节音量。"
        case .webRTC: "由 WebRTC 消除回声并调节音量，RNNoise 负责降噪。"
        }
    }

    private func option(_ preset: AudioPreset) -> some View {
        let selected = selection == preset
        let shape = RoundedRectangle(cornerRadius: 9, style: .continuous)
        return Button { selection = preset } label: {
            HStack(spacing: 10) {
                Image(systemName: selected ? "checkmark.circle.fill" : "circle")
                    .font(.system(size: 15)).foregroundStyle(selected ? ChirpTheme.accent : ChirpTheme.border)
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 3) {
                    MessageText(preset.title).font(.body.weight(.semibold))
                    Text(summary(preset)).font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                Spacer(minLength: 0)
                if current == preset && !selected {
                    Text("当前预设").font(.caption.weight(.medium)).foregroundStyle(ChirpTheme.secondary)
                }
            }
            .padding(.horizontal, 10).padding(.vertical, 7)
            .foregroundStyle(selected ? ChirpTheme.selectedForeground : ChirpTheme.ink)
            .background(selected ? ChirpTheme.accentSubtle : .clear, in: shape)
            .background { MacHoverHighlight(shape: shape) }
            .contentShape([.interaction, .focusEffect], shape)
        }
        .buttonStyle(.plain)
        .messageHelp(preset.explanation)
        .messageAccessibilityHint(preset.explanation)
        .accessibilityAddTraits(selected ? .isSelected : [])
        .accessibilityIdentifier("audio-preset-" + preset.rawValue)
    }
}

extension View {
    func soundPanel() -> some View {
        frame(maxWidth: .infinity, alignment: .leading)
            .padding(.horizontal, 16).padding(.vertical, 13)
            .macPanel(radius: 16)
    }
}
#endif
