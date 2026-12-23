import SwiftUI

struct VoiceActivationSettingsSection: View {
    @ObservedObject var activation: VoiceActivationController
    let capturing: Bool
    let muted: Bool
    var testing = false

    private var status: LocalizedMessage {
        if muted { return "麦克风已静音" }
        if !capturing || !activation.reading.isProcessing { return "等待麦克风输入" }
        if !activation.settings.enabled { return "语音激活已关闭" }
        return activation.reading.isOpen ? "已激活" : "等待声音超过阈值"
    }

    var body: some View {
        Section {
            Toggle(isOn: Binding(get: { activation.settings.enabled }, set: activation.setEnabled)) {
                #if os(iOS)
                MessageLabel("启用语音激活", systemImage: "waveform")
                    .labelStyle(PhoneSectionIcon(colors: ChirpTheme.teal))
                #else
                MessageText("启用语音激活")
                #endif
            }
            .accessibilityIdentifier("voice-activation-enabled")
            if activation.settings.enabled {
                VStack(spacing: 8) {
                    LabeledContent("激活阈值") {
                        Text(verbatim: "\(Int(activation.settings.thresholdDBFS)) dBFS").monospacedDigit()
                            .foregroundStyle(ChirpTheme.secondary)
                    }
                    Slider(value: Binding(get: { activation.settings.thresholdDBFS }, set: activation.setThreshold),
                           in: VoiceActivationSettings.thresholdRange, step: 1) {
                        MessageText("激活阈值")
                    } onEditingChanged: { editing in
                        if !editing { ClientLog.shared.record(.audio, "changeActivationThreshold") }
                    }
                    .labelsHidden()
                    #if os(iOS)
                    .frame(minHeight: 44)
                    #endif
                    .accessibilityValue(Text(verbatim: "\(Int(activation.settings.thresholdDBFS)) dBFS"))
                    .accessibilityIdentifier("voice-activation-threshold")
                    HStack {
                        MessageText("更灵敏")
                        Spacer()
                        MessageText("更不易触发")
                    }
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
                }
                Text("轻声说话时声音断续，就向左调。环境声容易触发时，向右调。调整会立即生效并保存在本机。")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
            }
            if !testing {
                VoiceInputMeter(activation: activation, capturing: capturing, identifier: "voice-activation-level")
            }
            if !testing || activation.settings.enabled {
                let active = !muted && capturing && activation.settings.enabled
                    && activation.reading.isProcessing && activation.reading.isOpen
                MessageLabel(status, systemImage: muted ? "mic.slash.fill" : active ? "waveform" : "mic")
                    .font(.callout.weight(.medium))
                    .foregroundStyle(active ? ChirpTheme.success.foreground : ChirpTheme.secondary)
                    .accessibilityIdentifier("voice-activation-status")
            }
        } footer: {
            #if os(iOS)
            Text("声音超过阈值时才会激活。等待时麦克风仍在采集，如需静音，请手动关闭麦克风。")
                .foregroundStyle(ChirpTheme.secondary)
            #else
            Text("开启后，声音超过阈值才会激活。等待时麦克风仍在采集。通话中要确保对方听不到声音，请手动静音。").foregroundStyle(ChirpTheme.secondary)
            #endif
        }
    }
}

struct VoiceInputMeter: View {
    @ObservedObject var activation: VoiceActivationController
    let capturing: Bool
    let identifier: String

    var body: some View {
        let reading = activation.reading
        let hasInput = capturing && reading.isProcessing
        let value = hasInput ? "\(Int(reading.inputDBFS.rounded())) dBFS" : "—"
        VStack(spacing: 8) {
            HStack(spacing: 8) {
                Text("输入音量")
                Spacer(minLength: 0)
                if hasInput && activation.settings.enabled {
                    ChirpStatusPill(reading.isOpen ? "已激活" : "未触发",
                                    tone: reading.isOpen ? ChirpTheme.success : .init(foreground: ChirpTheme.secondary, background: ChirpTheme.surfaceSubtle, border: ChirpTheme.separator))
                }
                Text(verbatim: value).monospacedDigit().foregroundStyle(ChirpTheme.secondary)
            }
            AudioInputLevelMeter(level: hasInput ? reading.level : 0,
                                 isOpen: hasInput && activation.settings.enabled && reading.isOpen,
                                 thresholdDBFS: activation.settings.enabled ? activation.settings.thresholdDBFS : nil)
        }
        #if os(iOS)
        .font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.ink)
        .padding(.vertical, 3)
        #endif
        .accessibilityElement(children: .ignore)
        .accessibilityLabel("输入音量")
        .accessibilityValue(Text(verbatim: value))
        .accessibilityIdentifier(identifier)
    }
}

/// Both settings meters use the same sampled reading, scale and animation.
struct AudioInputLevelMeter: View {
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let level: Double
    var isOpen = false
    var thresholdDBFS: Double?

    private var fillStyle: Color {
        if thresholdDBFS != nil && !isOpen {
            return ChirpTheme.border
        }
        return ChirpTheme.accent
    }

    var body: some View {
        GeometryReader { geometry in
            ZStack(alignment: .leading) {
                Capsule()
                    .fill(ChirpTheme.surfaceSubtle)
                    .overlay {
                        Capsule()
                            .strokeBorder(ChirpTheme.separator, lineWidth: 0.5)
                            .allowsHitTesting(false)
                    }
                    .frame(height: 10)
                Capsule()
                    .fill(fillStyle)
                    .frame(width: max(0, geometry.size.width * level), height: 10)
                if let thresholdDBFS {
                    Capsule()
                        .fill(ChirpTheme.ink)
                        .frame(width: 2.5, height: 14)
                        .background { Capsule().inset(by: -1.5).fill(ChirpTheme.surface) }
                        .offset(x: max(0, (geometry.size.width - 2.5) * (thresholdDBFS + 80) / 80))
                }
            }
            .frame(maxHeight: .infinity)
        }
        .frame(height: 14)
        .animation(reduceMotion ? nil : .linear(duration: 0.1), value: level)
    }
}
