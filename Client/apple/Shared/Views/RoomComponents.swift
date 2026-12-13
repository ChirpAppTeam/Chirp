import SwiftUI

struct MemberAudioIndicators: View {
    let audio: RoomAudioStatus?
    @ScaledMetric(relativeTo: .body) private var iconWidth: CGFloat = 26

    var body: some View {
        HStack(spacing: 8) {
            indicator(audio?.microphone, on: ("麦克风已开启", "mic.fill"), off: ("麦克风已静音", "mic.slash.fill"),
                      unknown: ("麦克风状态未知", "mic"))
            indicator(audio?.listening, on: ("收听已开启", "speaker.wave.2.fill"), off: ("已暂停收听", "speaker.slash.fill"),
                      unknown: ("收听状态未知", "speaker"))
        }
        .font(.body.weight(.medium))
    }

    private typealias Indicator = (title: LocalizedMessage, symbol: String)

    private func indicator(_ enabled: Bool?, on: Indicator, off: Indicator, unknown: Indicator) -> some View {
        let state = switch enabled {
        case true: on
        case false: off
        case nil: unknown
        }
        return HStack(spacing: 1) {
            Image(systemName: state.symbol)
            if enabled == nil { Image(systemName: "questionmark").imageScale(.small) }
        }
        .frame(minWidth: iconWidth)
        .foregroundStyle(enabled == true ? ChirpTheme.accent : ChirpTheme.secondary)
        .accessibilityElement(children: .ignore)
        .messageAccessibilityLabel(state.title)
        .messageHelp(state.title)
    }
}

struct MemberAudioDelay: View {
    var body: some View {
        Label("语音未就绪", systemImage: "speaker.badge.exclamationmark")
            .font(.caption.weight(.medium))
            .foregroundStyle(ChirpTheme.warning.foreground)
            .fixedSize(horizontal: false, vertical: true)
    }
}

private struct MemberVolumeLabel: View {
    let volume: MemberVolume
    @Environment(\.locale) private var locale

    var body: some View {
        HStack(spacing: 5) {
            Image(systemName: "headphones")
            Text(volume.gain, format: .percent).monospacedDigit()
        }
        .foregroundStyle(volume.isMuted ? ChirpTheme.warning.foreground : ChirpTheme.accent)
        .accessibilityElement(children: .ignore)
        // The phone card uses its accessibility value for speaking activity.
        .messageAccessibilityLabel("本机收听音量 \(volume.gain.formatted(.percent.locale(locale)))")
    }
}

struct MemberVolumeControls: View {
    let volume: MemberVolume
    let listening: Bool
    let setVolume: @MainActor @Sendable (Double) -> Void
    @Environment(\.locale) private var locale

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            HStack {
                Text("本机收听音量").font(.headline)
                Spacer()
                Text(volume.gain, format: .percent)
                    .font(.title3.weight(.semibold)).monospacedDigit()
                    .foregroundStyle(ChirpTheme.accent)
                    .accessibilityIdentifier("member-volume-value")
            }
            Slider(value: Binding(get: { Double(volume.percent) }, set: setVolume),
                   in: MemberVolume.range, step: MemberVolume.step) {
                Text("本机收听音量")
            } minimumValueLabel: {
                Text(0.0, format: .percent)
            } maximumValueLabel: {
                Text(2.0, format: .percent)
            }
            .labelsHidden()
            .dynamicTypeSize(...DynamicTypeSize.xxLarge)
            .accessibilityValue(Text(volume.gain, format: .percent))
            .accessibilityIdentifier("member-playback-volume")
            #if os(iOS)
            PhoneGridLayout { actions }
            #else
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 10) { actions }.fixedSize(horizontal: true, vertical: false)
                VStack(alignment: .leading, spacing: 10) { actions }
            }
            .chirpBorderedButtons()
            #endif
            MessageText(listening ? "只调整你在本机听到的声音，不影响麦克风。" : "全房收听已暂停。恢复收听后会使用这里的音量。")
                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
        }
    }

    @ViewBuilder private var actions: some View {
        let percent = (Double(volume.lastAudiblePercent) / 100).formatted(.percent.locale(locale))
        #if os(iOS)
        Button { setVolume(volume.muteTogglePercent) } label: {
            MessageLabel(volume.isMuted ? "恢复声音（\(percent)）" : "静音此成员",
                         systemImage: volume.isMuted ? "speaker.wave.2.fill" : "speaker.slash.fill")
        }
        .phoneAction(expand: true)
        .accessibilityIdentifier("member-local-mute")
        if volume.lastAudiblePercent != 100 {
            Button("恢复 100%") { setVolume(100) }
                .phoneAction(.neutral, expand: true)
                .accessibilityIdentifier("member-volume-reset")
        }
        #else
        Button { setVolume(volume.muteTogglePercent) } label: {
            MessageText(volume.isMuted ? "恢复声音（\(percent)）" : "本机静音").frame(minHeight: 32)
        }
        .accessibilityIdentifier("member-local-mute")
        Button { setVolume(100) } label: {
            Text("恢复 100%").frame(minHeight: 32)
        }
        .disabled(volume.percent == 100)
        .accessibilityIdentifier("member-volume-reset")
        #endif
    }
}

/// A presented sheet or popover must follow the live roster, including removal.
struct MemberPlaybackPanel: View {
    @ObservedObject var call: CallController
    let entryID: String

    var body: some View {
        if let member = call.members.first(where: { $0.id == entryID }),
           let volume = call.playback.volume(for: member) {
            VStack(alignment: .leading, spacing: 14) {
                MemberVolumeControls(volume: volume, listening: call.listening) {
                    call.setMemberVolume($0, for: entryID)
                }
                if call.audioDelayed(for: member) {
                    Button("重试接收语音") { call.retryAudio(for: entryID) }
                        .chirpBorderedButtons()
                        .accessibilityIdentifier("retry-member-audio")
                }
                Divider()
                DisclosureGroup("本机语音接收") {
                    TimelineView(.periodic(from: .now, by: 1)) { _ in
                        let tracks = call.receivedTracks(for: entryID)
                        let nowNS = clock_gettime_nsec_np(CLOCK_MONOTONIC_RAW)
                        VStack(alignment: .leading, spacing: 8) {
                            if tracks.isEmpty {
                                Text("暂无这位成员的接收样本。").foregroundStyle(ChirpTheme.secondary)
                            }
                            ForEach(Array(tracks.enumerated()), id: \.element.id) { index, track in
                                if tracks.count > 1 { Text("音轨 \(index + 1)").bold() }
                                MemberTrackDetails(track: track, nowNS: nowNS)
                            }
                        }
                        .font(.callout).padding(.top, 8)
                        .frame(maxWidth: .infinity, alignment: .leading)
                    }
                }
                #if os(macOS)
                .disclosureGroupStyle(MacFormDisclosureStyle())
                #else
                .frame(minHeight: 44)
                #endif
            }
            #if os(iOS)
            .padding(16).phonePanel()
            #endif
        }
    }
}

private struct MemberTrackDetails: View {
    let track: CallTrackDiagnostic
    let nowNS: UInt64
    @Environment(\.locale) private var locale

    var body: some View {
        LabeledContent("网络质量") { MessageText(track.quality.title) }
        LabeledContent("订阅状态") {
            MessageText(!track.subscribed ? "未订阅" : track.playable || track.muted ? "已订阅" : "已订阅，等待播放")
        }
        LabeledContent("最近通过验证的语音帧") {
            if let age = track.voiceAge(nowNS: nowNS) {
                let seconds = age.components.seconds.formatted(.number.locale(locale))
                MessageText("\(seconds) 秒前")
            } else { Text("暂无观测") }
        }
        LabeledContent("累计收包") {
            if let count = track.packetsReceived { Text(count, format: .number) }
            else { Text("暂无观测") }
        }
        LabeledContent("累计丢包") {
            if let count = track.packetsLost { Text(count, format: .number) }
            else { Text("暂无观测") }
        }
        LabeledContent("接收抖动") {
            if let jitter = track.jitterMS {
                let ms = jitter.formatted(.number.precision(.fractionLength(0...1)).locale(locale))
                MessageText("\(ms) 毫秒")
            } else { Text("暂无观测") }
        }
    }
}

#if os(macOS)
struct MacMemberVolumeButton: View {
    let label: String
    let volume: MemberVolume
    let panel: MemberPlaybackPanel
    @State private var showing = false

    var body: some View {
        Button { showing = true } label: {
            MemberVolumeLabel(volume: volume)
                .fixedSize()
        }
        .macAction(.neutral, compact: true)
        .messageHelp("调整本机收听音量或查看语音接收诊断")
        .messageAccessibilityLabel("调整 \(label) 的本机收听音量或查看语音接收诊断")
        .accessibilityValue(Text(volume.gain, format: .percent))
        .accessibilityIdentifier("member-playback")
        .popover(isPresented: $showing) {
            VStack(alignment: .leading, spacing: 16) {
                Text(verbatim: label).font(.headline)
                panel
            }
            .padding(20).frame(width: 340, alignment: .leading)
            .background(ChirpTheme.raised).privacySensitive()
        }
    }
}
#endif

struct CallMuteButton: View {
    @ObservedObject var call: CallController

    var body: some View {
        if !call.isMuted {
            Button(action: call.muteIfNeeded) {
                #if os(iOS)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 5) {
                        Image(systemName: "mic.slash.fill")
                        Text("静音").font(.subheadline.weight(.semibold))
                    }.fixedSize()
                    Image(systemName: "mic.slash.fill")
                }
                .dynamicTypeSize(...DynamicTypeSize.xLarge)
                .foregroundStyle(ChirpTheme.accent)
                .frame(minWidth: 44, minHeight: 44).contentShape(.rect)
                #else
                Label("静音", systemImage: "mic.slash.fill")
                #endif
            }
            .disabled(!call.canToggleMicrophone)
            #if os(macOS)
            .modifier(MacMuteCommand(call: call))
            #endif
            .help("关闭麦克风")
            .accessibilityLabel("关闭麦克风")
        }
    }
}

struct RoomIdentityLabel: View {
    let identity: RoomIdentity
    var alignment: HorizontalAlignment = .leading
    var inlineFingerprint = false
    @State private var showFingerprint = false

    var body: some View {
        switch identity {
        case .own:
            Text("你")
        case let .pending(account, needsVerification):
            VStack(alignment: alignment, spacing: 4) {
                if needsVerification {
                    Text("待核验设备").foregroundStyle(ChirpTheme.accent)
                } else { Text("正在确认房间身份") }
                #if os(iOS)
                PhoneAccountPrefix(value: account.prefix(6).hexString, alignment: alignment).font(.caption.monospaced())
                #else
                MessageText("账号 \(account.prefix(6).hexString)").font(.caption.monospaced())
                #endif
            }
            .foregroundStyle(ChirpTheme.secondary)
        case let .friend(label, fingerprint, _):
            Button { showFingerprint = true } label: {
                ViewThatFits(in: .horizontal) {
                    if inlineFingerprint {
                        HStack(spacing: 8) { identityDetails(label, fingerprint) }
                            .fixedSize(horizontal: true, vertical: false)
                    }
                    VStack(alignment: alignment, spacing: 4) { identityDetails(label, fingerprint) }
                }
                #if os(macOS)
                .frame(minHeight: inlineFingerprint ? 26 : 30)
                #else
                .frame(minHeight: 44)
                #endif
                .contentShape(.rect)
            }
            .buttonStyle(.plain)
            .chirpPlainHover(padding: 4)
            .accessibilityHint("完整指纹")
            .help("查看完整指纹")
            #if os(iOS)
            .phoneFingerprint(isPresented: $showFingerprint, identity: identity, label: label, fingerprint: fingerprint)
            #else
            .popover(isPresented: $showFingerprint) {
                fingerprintDetails(label, fingerprint)
                    .frame(width: 360, height: 232)
                    .background(ChirpTheme.raised)
                    .presentationCompactAdaptation(.popover)
            }
            #endif
        }
    }

    #if os(macOS)
    private func fingerprintDetails(_ label: String, _ fingerprint: Data) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                Text(verbatim: label).font(.headline)
                MacReferenceValue(title: "完整指纹", value: fingerprint.hexString)
            }
            .multilineTextAlignment(.leading)
            .padding()
        }
        .scrollBounceBehavior(.basedOnSize)
        .privacySensitive()
    }
    #endif

    @ViewBuilder private func identityDetails(_ label: String, _ fingerprint: Data) -> some View {
        Text(verbatim: label)
        HStack(spacing: 4) {
            #if os(iOS)
            PhoneIdentifierPrefix(value: fingerprint.prefix(6).hexString)
            #else
            Text(verbatim: fingerprint.prefix(6).hexString)
                .fixedSize(horizontal: false, vertical: true)
            #endif
            Image(systemName: "info.circle")
        }
        #if os(iOS)
        .font(.footnote.monospaced())
        #else
        .font(.callout.monospaced())
        #endif
        .foregroundStyle(ChirpTheme.secondary)
    }
}

struct IdentityAvatar: View {
    @Environment(ApplicationSession.self) private var app: ApplicationSession?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    let identity: RoomIdentity
    var size: CGFloat = 40
    var isSpeaking = false

    var body: some View {
        let colors = avatarColors
        Group {
            if let account = identity.avatarAccount(own: app?.device?.bundle.account),
               let image = app?.avatars.image(for: account) {
                Image(decorative: image, scale: 1).resizable().privacySensitive()
            } else {
                switch identity {
                case .own:
                    #if os(iOS)
                    if let name = app?.name, !name.isEmpty {
                        Text(verbatim: String(name.prefix(1)).uppercased())
                    } else { Image(systemName: "person.fill") }
                    #else
                    Image(systemName: "person.fill")
                    #endif
                case .pending: Image(systemName: "person")
                case .friend(let label, _, _): Text(verbatim: String(label.prefix(1)).uppercased())
                }
            }
        }
            .font(.system(size: size * 0.38, weight: .medium, design: .rounded))
            .foregroundStyle(colors.ink)
            .frame(width: size, height: size)
            .background(colors.fill, in: .circle)
            .clipShape(.circle)
            .overlay {
                Circle()
                    .strokeBorder(colors.ink.opacity(0.14), lineWidth: 0.75)
                    .allowsHitTesting(false)
            }
            .overlay(alignment: .bottomTrailing) {
                if identity.accountToVerify != nil {
                    Image(systemName: "exclamationmark.shield.fill")
                        .font(.system(size: size * 0.26, weight: .medium))
                        .foregroundStyle(ChirpTheme.warning.foreground)
                        .frame(width: size * 0.46, height: size * 0.46)
                        .background(ChirpTheme.warning.background, in: .circle)
                        .overlay { Circle().stroke(ChirpTheme.surface, lineWidth: 2) }
                }
            }
            .overlay {
                ZStack {
                    Circle()
                        .strokeBorder(isSpeaking ? ChirpTheme.speakingHalo : .clear, lineWidth: 5)
                        .padding(-6)
                    Circle()
                        .strokeBorder(ChirpTheme.accent.opacity(isSpeaking ? 1 : 0), lineWidth: 2)
                        .padding(-3.5)
                }
                .animation(reduceMotion ? nil : .easeOut(duration: 0.18), value: isSpeaking)
                .allowsHitTesting(false)
            }
            .accessibilityHidden(true)
    }

    private var avatarColors: (fill: Color, ink: Color) {
        #if os(iOS)
        if let account = identity.avatarAccount(own: app?.device?.bundle.account) {
            return ChirpTheme.avatarColors(for: account.hexString)
        }
        #endif
        return switch identity {
        case .own: ChirpTheme.avatarColors(for: "self")
        case .pending: (ChirpTheme.surfaceSubtle, ChirpTheme.secondary)
        case let .friend(_, fingerprint, _): ChirpTheme.avatarColors(for: fingerprint.hexString)
        }
    }
}

#if os(iOS)
private extension View {
    func phoneFingerprint(isPresented: Binding<Bool>, identity: RoomIdentity, label: String, fingerprint: Data,
                          playback: MemberPlaybackPanel? = nil) -> some View {
        preference(key: PhoneChatCover.self, value: isPresented.wrappedValue)
            .sheet(isPresented: isPresented) {
                NavigationStack {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 16) {
                            HStack(spacing: 12) {
                                IdentityAvatar(identity: identity, size: 48)
                                Text(verbatim: label).font(.title3.bold())
                            }
                            playback
                            PhoneReferenceValue(title: "完整指纹", value: fingerprint.hexString)
                                .padding(16).phonePanel()
                        }
                        .frame(maxWidth: 540, alignment: .leading).padding(20).frame(maxWidth: .infinity)
                    }
                    .background(ChirpTheme.canvas).privacySensitive()
                    .navigationTitle("好友设备").navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) { PhoneSheetMute() }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("完成") { isPresented.wrappedValue = false }
                        }
                    }
                }
                .chirpSheet()
                .presentationDetents([playback == nil ? .medium : .height(632), .large])
                .presentationDragIndicator(.visible)
            }
    }
}

struct PhoneParticipantTile: View {
    let identity: RoomIdentity
    let speaking: Bool
    let audio: RoomAudioStatus?
    var audioDelayed = false
    var playback: (volume: MemberVolume, panel: MemberPlaybackPanel)?
    @Environment(\.colorSchemeContrast) private var contrast
    @State private var showFingerprint = false

    var body: some View {
        if case let .friend(label, fingerprint, _) = identity {
            Button { showFingerprint = true } label: {
                tile {
                    Text(verbatim: label).font(.system(.headline, design: .rounded))
                    HStack(spacing: 4) {
                        PhoneIdentifierPrefix(value: fingerprint.prefix(6).hexString).font(.footnote)
                        Image(systemName: "info.circle").font(.footnote)
                    }
                    .foregroundStyle(ChirpTheme.secondary)
                }
            }
            .buttonStyle(ChirpInteractiveCardStyle(radius: 20))
            .accessibilityValue(speaking ? Text("正在说话") : Text(verbatim: ""))
            .messageAccessibilityHint(playback == nil ? "查看完整指纹" : "调整本机收听音量、查看语音接收诊断或核对完整指纹")
            .phoneFingerprint(isPresented: $showFingerprint, identity: identity, label: label, fingerprint: fingerprint,
                              playback: playback?.panel)
        } else {
            tile {
                RoomIdentityLabel(identity: identity, alignment: .center)
                    .font(.system(.headline, design: .rounded))
                if identity == .own {
                    Text("本机").font(.footnote).foregroundStyle(ChirpTheme.secondary)
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityValue(speaking ? Text("正在说话") : Text(verbatim: ""))
        }
    }

    private func tile(@ViewBuilder details: () -> some View) -> some View {
        VStack(spacing: 10) {
            IdentityAvatar(identity: identity, size: 60, isSpeaking: speaking)
                .overlay(alignment: .bottomTrailing) {
                    if speaking {
                        Image(systemName: "waveform").font(.footnote.bold()).foregroundStyle(ChirpTheme.onAccent)
                            .frame(width: 28, height: 28).background(ChirpTheme.accent, in: .circle)
                            .accessibilityHidden(true)
                    }
                }
            VStack(spacing: 4, content: details)
                .fixedSize(horizontal: false, vertical: true)
                .frame(minHeight: 44)
            if audioDelayed { MemberAudioDelay() }
            Spacer(minLength: 0)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { audioStatus }.fixedSize()
                VStack(spacing: 8) { audioStatus }
            }
        }
        .foregroundStyle(ChirpTheme.ink)
        .multilineTextAlignment(.center)
        .padding(.horizontal, 9).padding(.vertical, 18)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(speaking ? ChirpTheme.hero : ChirpTheme.surface, in: .rect(cornerRadius: 20))
        .overlay {
            RoundedRectangle(cornerRadius: 20)
                .strokeBorder(speaking ? ChirpTheme.accent : contrast == .increased ? ChirpTheme.border : ChirpTheme.separator,
                              lineWidth: speaking ? 2 : 0.5)
                .allowsHitTesting(false)
        }
        .contentShape(.rect(cornerRadius: 20)).privacySensitive()
    }

    @ViewBuilder private var audioStatus: some View {
        MemberAudioIndicators(audio: audio)
        if let volume = playback?.volume {
            MemberVolumeLabel(volume: volume).font(.footnote.weight(.semibold))
                .padding(.horizontal, 7).padding(.vertical, 5)
                .background(volume.isMuted ? ChirpTheme.warning.background : ChirpTheme.accentSubtle, in: .capsule)
        }
    }
}
#endif
