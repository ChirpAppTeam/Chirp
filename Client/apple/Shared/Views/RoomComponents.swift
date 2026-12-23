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

struct MemberVolumeLabel: View {
    let volume: MemberVolume
    @Environment(\.locale) private var locale

    var body: some View {
        HStack(spacing: 4) {
            Image(systemName: volume.isMuted ? "speaker.slash.fill" : "headphones")
            Text(volume.gain, format: .percent).monospacedDigit()
        }
        .foregroundStyle(volume.isMuted ? ChirpTheme.warning.foreground : ChirpTheme.accent)
        .accessibilityElement(children: .ignore)
        // The phone card uses its accessibility value for speaking activity.
        .messageAccessibilityLabel("本机收听音量 \(volume.gain.formatted(.percent.locale(locale)))")
    }
}

#if os(macOS)
struct MacRoomDetailLabelStyle: LabelStyle {
    var tint = ChirpTheme.icon

    func makeBody(configuration: Configuration) -> some View {
        HStack(spacing: 9) {
            configuration.icon.foregroundStyle(tint).frame(width: 18)
            configuration.title
        }
    }
}
#endif

struct MemberVolumeControls: View {
    let volume: MemberVolume
    let listening: Bool
    let setVolume: @MainActor @Sendable (Double) -> Void
    @Environment(\.locale) private var locale

    var body: some View {
        VStack(alignment: .leading, spacing: 12) {
            #if os(macOS)
            let slider = MacVolumeSlider(channel: .member, percent: volume.percent, set: setVolume)
            HStack(spacing: 6) {
                Label(slider.label, systemImage: "headphones")
                    .labelStyle(MacRoomDetailLabelStyle(tint: ChirpTheme.violet.ink))
                    .font(.headline)
                Spacer(minLength: 0)
                actions
            }
            slider
            #else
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
            PhoneGridLayout { actions }
            #endif
            MessageText(listening ? "只调整你在本机听到的声音，不影响麦克风。" : "全房收听已暂停。恢复收听后会使用这里的音量。")
                #if os(macOS)
                .font(.callout)
                #else
                .font(.footnote)
                #endif
                .foregroundStyle(ChirpTheme.secondary)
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
            MessageLabel(volume.isMuted ? "恢复声音（\(percent)）" : "本机静音",
                         systemImage: volume.isMuted ? "speaker.wave.2.fill" : "speaker.slash")
        }
        .macAction(.violet, compact: true)
        .accessibilityIdentifier("member-local-mute")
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
                        #if os(macOS)
                        .macAction(.violet, compact: true)
                        #else
                        .chirpBorderedButtons()
                        #endif
                        .accessibilityIdentifier("retry-member-audio")
                }
                Divider()
                DisclosureGroup {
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
                } label: {
                    #if os(macOS)
                    Label("本机语音接收", systemImage: "waveform")
                        .labelStyle(MacRoomDetailLabelStyle(tint: ChirpTheme.violet.ink))
                    #else
                    Text("本机语音接收")
                    #endif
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

#if os(iOS)
struct CallMuteButton: View {
    @ObservedObject var call: CallController

    var body: some View {
        if call.wantsMicrophone {
            Button(action: call.muteIfNeeded) {
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 5) {
                        Image(systemName: "mic.slash.fill")
                        Text(call.openingOnEntry ? "取消开麦" : "静音").font(.subheadline.weight(.semibold))
                    }.fixedSize()
                    Image(systemName: "mic.slash.fill")
                }
                .dynamicTypeSize(...DynamicTypeSize.xLarge)
                .foregroundStyle(ChirpTheme.accent)
                .frame(minWidth: 44, minHeight: 44).contentShape(.rect)
            }
            .disabled(!call.canToggleMicrophone)
            .messageHelp(call.openingOnEntry ? "取消开麦" : "关闭麦克风")
            .messageAccessibilityLabel(call.openingOnEntry ? "取消开麦" : "关闭麦克风")
        }
    }
}
#endif

private extension RoomIdentity {
    /// The fingerprint is already printed beside or below this title. Never
    /// present an old private label as the name of an unverified device.
    @ViewBuilder func peerTitle(alignment: HorizontalAlignment = .leading) -> some View {
        if isNewDevice {
            VStack(alignment: alignment, spacing: 2) {
                if let label, !label.isEmpty { Text(verbatim: label) }
                Text("新设备 · 未核验")
                    .font(.caption.weight(.semibold))
                    .foregroundStyle(ChirpTheme.warning.foreground)
            }
        } else if let label, !label.isEmpty {
            Text(verbatim: label)
        } else {
            Text("未核验设备")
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
        case let .pending(account):
            VStack(alignment: alignment, spacing: 4) {
                Text("正在确认房间身份")
                #if os(iOS)
                PhoneAccountPrefix(value: account.prefix(6).hexString, alignment: alignment).font(.caption.monospaced())
                #else
                MessageText("账号 \(account.prefix(6).hexString)").font(.caption.monospaced())
                #endif
            }
            .foregroundStyle(ChirpTheme.secondary)
        case .friend, .guest:
            let fingerprint = identity.fingerprint ?? Data()
            Button { showFingerprint = true } label: {
                ViewThatFits(in: .horizontal) {
                    if inlineFingerprint {
                        HStack(spacing: 8) { identityDetails(fingerprint) }
                            .fixedSize(horizontal: true, vertical: false)
                    }
                    VStack(alignment: alignment, spacing: 4) { identityDetails(fingerprint) }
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
            .phoneFingerprint(isPresented: $showFingerprint, identity: identity, fingerprint: fingerprint)
            #else
            .popover(isPresented: $showFingerprint) {
                fingerprintDetails(fingerprint)
                    .frame(width: 360, height: 232)
                    .background(ChirpTheme.raised)
                    .presentationCompactAdaptation(.popover)
            }
            #endif
        }
    }

    #if os(macOS)
    private func fingerprintDetails(_ fingerprint: Data) -> some View {
        ScrollView {
            VStack(alignment: .leading, spacing: 8) {
                identity.peerTitle().font(.headline)
                MacReferenceValue(title: "完整指纹", value: fingerprint.hexString)
            }
            .multilineTextAlignment(.leading)
            .padding()
        }
        .scrollBounceBehavior(.basedOnSize)
        .privacySensitive()
    }
    #endif

    @ViewBuilder private func identityDetails(_ fingerprint: Data) -> some View {
        identity.peerTitle(alignment: alignment)
        HStack(spacing: 4) {
            if case .guest = identity {
                Image(systemName: "exclamationmark.shield").accessibilityLabel("未核验")
                    .foregroundStyle(ChirpTheme.warning.foreground)
            }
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
    var showVerifiedBadge = false

    var body: some View {
        let colors = avatarColors
        Group {
            if let account = identity.avatarAccount(own: app?.device?.bundle.account),
               let image = app?.avatars.image(for: account) {
                AvatarPhoto(image: image)
            } else {
                switch identity {
                case .own:
                    if let name = app?.name, !name.isEmpty {
                        Text(verbatim: String(name.prefix(1)).uppercased())
                    } else { Image(systemName: "person.fill") }
                case .pending: Image(systemName: "person")
                case .guest(let name, _, _, _): Text(verbatim: String(name?.prefix(1) ?? "?").uppercased())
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
                if case .guest = identity {
                    Image(systemName: "exclamationmark.shield.fill")
                        .font(.system(size: size * 0.24, weight: .semibold))
                        .foregroundStyle(ChirpTheme.warning.foreground)
                        .frame(width: size * 0.42, height: size * 0.42)
                        .background(ChirpTheme.warning.background, in: .circle)
                        .overlay { Circle().stroke(ChirpTheme.surface, lineWidth: 2) }
                } else if showVerifiedBadge, case .friend = identity {
                    Image(systemName: "checkmark.shield.fill")
                        .font(.system(size: size * 0.24, weight: .semibold))
                        .foregroundStyle(ChirpTheme.success.foreground)
                        .frame(width: size * 0.42, height: size * 0.42)
                        .background(ChirpTheme.success.background, in: .circle)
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
        case let .friend(_, fingerprint, _), let .guest(_, fingerprint, _, _): ChirpTheme.avatarColors(for: fingerprint.hexString)
        }
    }
}

#if os(iOS)
private extension View {
    func phoneFingerprint(isPresented: Binding<Bool>, identity: RoomIdentity, fingerprint: Data) -> some View {
        preference(key: PhoneChatCover.self, value: isPresented.wrappedValue)
            .sheet(isPresented: isPresented) {
                NavigationStack {
                    ScrollView {
                        VStack(alignment: .leading, spacing: 16) {
                            HStack(spacing: 12) {
                                IdentityAvatar(identity: identity, size: 48)
                                identity.peerTitle().font(.title3.bold())
                            }
                            PhoneReferenceValue(title: "完整指纹", value: fingerprint.hexString)
                                .padding(16).phonePanel()
                        }
                        .frame(maxWidth: 540, alignment: .leading).padding(20).frame(maxWidth: .infinity)
                    }
                    .background(ChirpTheme.canvas).privacySensitive()
                    .navigationTitle("设备信息").navigationBarTitleDisplayMode(.inline)
                    .toolbar {
                        ToolbarItem(placement: .topBarLeading) { PhoneSheetMute() }
                        ToolbarItem(placement: .confirmationAction) {
                            Button("完成") { isPresented.wrappedValue = false }
                        }
                    }
                }
                .chirpSheet()
                .presentationDetents([.medium, .large])
                .presentationDragIndicator(.visible)
            }
    }
}

struct PhoneParticipantTile: View {
    let identity: RoomIdentity
    let speaking: Bool
    let audio: RoomAudioStatus?
    var audioDelayed = false
    var platform = ""
    var volume: MemberVolume?
    var duplicateName = false
    var details: (() -> Void)?
    @Environment(ApplicationSession.self) private var app: ApplicationSession?
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var showFingerprint = false

    private var resolvedPlatform: String {
        if !platform.isEmpty { return platform }
        return identity == .own ? "ios" : ""
    }

    var body: some View {
        if let fingerprint = identity.fingerprint {
            Button {
                if let details { details() } else { showFingerprint = true }
            } label: {
                tile(showsInfo: true) {
                    identity.peerTitle(alignment: .center).font(.system(.headline, design: .rounded))
                    if duplicateName || identity.label == nil {
                        PhoneIdentifierPrefix(value: fingerprint.prefix(6).hexString)
                            .font(.caption.monospaced())
                            .foregroundStyle(ChirpTheme.secondary)
                    } else if case .guest = identity, !identity.isNewDevice {
                        Text("未核验")
                            .font(.caption.weight(.medium))
                            .foregroundStyle(ChirpTheme.warning.foreground)
                    }
                }
            }
            .buttonStyle(ChirpInteractiveCardStyle(radius: 20))
            .accessibilityValue(speaking ? Text("正在说话") : Text(verbatim: ""))
            .messageAccessibilityHint("查看成员详情、调整音量或发起核验")
            .phoneFingerprint(isPresented: $showFingerprint, identity: identity, fingerprint: fingerprint)
        } else {
            tile(showsInfo: false) {
                if identity == .own {
                    if let name = app?.name, !name.isEmpty {
                        Text(verbatim: name).font(.system(.headline, design: .rounded))
                    } else {
                        Text("你").font(.system(.headline, design: .rounded))
                    }
                    Text("本机").font(.caption).foregroundStyle(ChirpTheme.secondary)
                } else {
                    RoomIdentityLabel(identity: identity, alignment: .center)
                        .font(.system(.headline, design: .rounded))
                }
            }
            .accessibilityElement(children: .combine)
            .accessibilityValue(speaking ? Text("正在说话") : Text(verbatim: ""))
        }
    }

    private func tile(showsInfo: Bool, @ViewBuilder details: () -> some View) -> some View {
        VStack(spacing: 10) {
            IdentityAvatar(identity: identity, size: 60, isSpeaking: speaking, showVerifiedBadge: true)
            VStack(spacing: 3, content: details)
                .fixedSize(horizontal: false, vertical: true)
                .frame(minHeight: 36)
            if audioDelayed { MemberAudioDelay() }
            Spacer(minLength: 0)
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 8) { audioStatus }.fixedSize()
                VStack(spacing: 6) { audioStatus }
            }
        }
        .foregroundStyle(ChirpTheme.ink)
        .multilineTextAlignment(.center)
        .padding(.horizontal, 12).padding(.top, 22).padding(.bottom, 16)
        .frame(maxWidth: .infinity, maxHeight: .infinity)
        .background(speaking ? ChirpTheme.hero : ChirpTheme.surface, in: .rect(cornerRadius: 20))
        .overlay {
            RoundedRectangle(cornerRadius: 20)
                .strokeBorder(speaking ? ChirpTheme.accent : contrast == .increased ? ChirpTheme.border : ChirpTheme.separator,
                              lineWidth: speaking ? 2 : 0.5)
                .allowsHitTesting(false)
        }
        .overlay(alignment: .topLeading) {
            PlatformBadge(platform: resolvedPlatform, compact: true, subtle: true)
                .padding(11)
        }
        .overlay(alignment: .topTrailing) {
            if showsInfo {
                Image(systemName: "info.circle")
                    .font(.system(size: 15, weight: .medium))
                    .foregroundStyle(ChirpTheme.secondary.opacity(0.72))
                    .padding(11)
                    .accessibilityHidden(true)
            }
        }
        .shadow(color: ChirpTheme.shadow.opacity(0.32), radius: 8, y: 3)
        .contentShape(.rect(cornerRadius: 20)).privacySensitive()
    }

    @ViewBuilder private var audioStatus: some View {
        HStack(spacing: 6) {
            MemberAudioIndicators(audio: audio)
            if speaking {
                Image(systemName: "waveform")
                    .font(.footnote.weight(.semibold))
                    .foregroundStyle(ChirpTheme.accent)
                    .symbolEffect(.variableColor.iterative, options: .repeating, isActive: !reduceMotion)
                    .accessibilityHidden(true)
            }
        }
        if let volume, volume.percent != 100 {
            MemberVolumeLabel(volume: volume).font(.caption.weight(.semibold))
                .padding(.horizontal, 7).padding(.vertical, 4)
                .background(volume.isMuted ? ChirpTheme.warning.background : ChirpTheme.accentSubtle, in: .capsule)
        }
    }
}
#endif
