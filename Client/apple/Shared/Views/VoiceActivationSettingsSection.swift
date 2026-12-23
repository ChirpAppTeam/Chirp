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
        #if os(macOS)
        VStack(alignment: .leading, spacing: 10) {
            Toggle(isOn: Binding(get: { activation.settings.enabled }, set: activation.setEnabled)) {
                VStack(alignment: .leading, spacing: 4) {
                    HStack(spacing: 10) {
                        Text("语音激活").font(.title3.weight(.semibold))
                        if activation.settings.enabled {
                            let open = capturing && !muted && activation.reading.isProcessing && activation.reading.isOpen
                            MessageText(status).font(.callout.weight(.medium))
                                .foregroundStyle(open ? ChirpTheme.success.foreground : ChirpTheme.secondary)
                                .accessibilityIdentifier("voice-activation-status")
                        }
                    }
                    Text("声音超过阈值时才会激活。等待时麦克风仍在采集。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
                .frame(maxWidth: .infinity, alignment: .leading)
            }
            .accessibilityLabel("启用语音激活")
            .messageAccessibilityHint(status)
            .accessibilityIdentifier("voice-activation-enabled")
            if activation.settings.enabled {
                let value = Text(verbatim: "\(Int(activation.settings.thresholdDBFS)) dBFS")
                HStack(spacing: 10) {
                    Text("阈值").font(.callout).frame(width: 86, alignment: .leading)
                    // Match the meter's -80…0 dBFS scale while retaining the -10 dBFS upper limit.
                    Slider(value: Binding(get: { activation.settings.thresholdDBFS }, set: activation.setThreshold),
                           in: -80.0...0, enabledBounds: VoiceActivationSettings.thresholdRange) {
                        MessageText("激活阈值")
                    } onEditingChanged: { editing in
                        if !editing { ClientLog.shared.record(.audio, "changeActivationThreshold") }
                    }
                    .labelsHidden().accessibilityValue(value)
                    .accessibilityIdentifier("voice-activation-threshold")
                    value.font(.callout.monospacedDigit()).foregroundStyle(ChirpTheme.accent)
                        .frame(width: 77, alignment: .trailing)
                }
            }
            if !testing && (capturing || activation.settings.enabled) {
                VoiceInputMeter(activation: activation, capturing: capturing, identifier: "voice-activation-level")
            }
            if activation.settings.enabled {
                Text("声音较小时向左调，环境声容易触发时向右调。")
                    .font(.callout).foregroundStyle(ChirpTheme.secondary)
            }
        }
        .soundPanel()
        #else
        Section {
            Toggle(isOn: Binding(get: { activation.settings.enabled }, set: activation.setEnabled)) {
                MessageLabel("启用语音激活", systemImage: "waveform")
                    .labelStyle(PhoneSectionIcon(colors: ChirpTheme.teal))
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
                    .frame(minHeight: 44)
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
            Text("声音超过阈值时才会激活。等待时麦克风仍在采集，如需静音，请手动关闭麦克风。")
                .foregroundStyle(ChirpTheme.secondary)
        }
        #endif
    }
}

struct VoiceInputMeter: View {
    @ObservedObject var activation: VoiceActivationController
    let capturing: Bool
    let identifier: String
    #if os(macOS)
    var compact = false
    #endif

    var body: some View {
        let reading = activation.reading
        let hasInput = capturing && reading.isProcessing
        let value = hasInput ? "\(Int(reading.inputDBFS.rounded())) dBFS" : "—"
        Group {
            #if os(macOS)
            HStack(spacing: 10) {
                if !compact { Text("输入电平").frame(width: 86, alignment: .leading) }
                AudioInputLevelMeter(level: hasInput ? reading.level : 0,
                                     isOpen: hasInput && activation.settings.enabled && reading.isOpen,
                                     thresholdDBFS: activation.settings.enabled ? activation.settings.thresholdDBFS : nil)
                Text(verbatim: value).monospacedDigit().frame(width: compact ? 62 : 77, alignment: .trailing)
            }
            .font(.callout).foregroundStyle(ChirpTheme.secondary)
            #else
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
            .font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.ink)
            .padding(.vertical, 3)
            #endif
        }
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
                #if os(macOS)
                // Segments and a distinct tint keep the read-only meter separate from the volume slider.
                ZStack(alignment: .leading) {
                    Rectangle().fill(ChirpTheme.surfaceSubtle)
                    Rectangle()
                        .fill(thresholdDBFS != nil && !isOpen ? ChirpTheme.border : ChirpTheme.success.border)
                        .frame(width: max(0, geometry.size.width * level))
                }
                .frame(height: 9)
                .mask {
                    Canvas { context, size in
                        let count = max(1, Int(size.width / 8))
                        let pitch = size.width / CGFloat(count)
                        for index in 0..<count {
                            let bar = CGRect(x: CGFloat(index) * pitch, y: 0, width: max(1, pitch - 2), height: size.height)
                            context.fill(Path(roundedRect: bar, cornerRadius: 2), with: .color(.white))
                        }
                    }
                }
                #else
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
                #endif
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
