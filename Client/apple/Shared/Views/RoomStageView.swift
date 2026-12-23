import Accessibility
import SwiftUI

private extension CallController {
    var microphoneDescription: LocalizedMessage {
        if openingOnEntry { return "正在准备开麦" }
        if isMuted { return "麦克风已静音" }
        return showsConnectionWarning ? "麦克风已开启，正在等待语音恢复" : "麦克风已开启"
    }
}

struct RoomStageView: View {
    @ObservedObject var call: CallController
    let title: String
    let app: ApplicationSession
    @Environment(\.dynamicTypeSize) private var typeSize
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @Environment(\.locale) private var locale
    @State private var waitingExpanded = false
    @State private var showingChat = false
    @State private var showingInfo = false
    private var hasNewMessages: Bool { call.chat.unreadCount > 0 }
    @State private var audioSettings = false
    @FocusState private var composing: Bool
    #if os(macOS)
    @State private var wideChat = true
    #else
    @Environment(\.verticalSizeClass) private var verticalSize
    @Environment(\.openURL) private var openURL
    @Environment(\.phoneChatVisible) private var visible
    @State private var chatCovered = false
    #endif

    @State private var panel: RoomDetail?
    @State private var next: RoomDetail.Next?

    private var resuming: Bool { app.pairing?.request != nil && app.pairingCollapsed }
    private var invited: Bool { !resuming && !call.verificationOptions(in: app).incoming.isEmpty }

    private func openSecurity() {
        composing = false
        if resuming { app.pairingCollapsed = false }
        else { panel = .security }
    }

    private func afterDismiss() {
        defer { next = nil }
        guard app.call === call else { return }
        switch next {
        case .start(let request): app.verify(request)
        case .decline(let request): app.verify(request, decline: true)
        case .resume: app.pairingCollapsed = false
        case .leave: call.leave()
        case nil: break
        }
    }

    private var waitingSummary: LocalizedMessage? {
        guard !call.requests.isEmpty else { return nil }
        return WaitingDisclosure.summary(count: call.requests.count)
    }

    var body: some View {
        GeometryReader { geometry in
            #if os(macOS)
            let wide = geometry.size.width >= (typeSize.isAccessibilitySize ? 920 : 660)
            let chatVisible = wide ? wideChat : showingChat
            #else
            // In landscape the two columns give both the roster and transcript
            // the full height. Let the editor use both columns above the keyboard.
            let split = geometry.size.width >= (typeSize.isAccessibilitySize ? 920 : 640)
            let wide = split && !(composing && verticalSize == .compact)
            let chatVisible = split || showingChat
            #endif
            layout(geometry, wide: wide, chatVisible: chatVisible)
                #if os(iOS)
                .environment(\.phoneChatVisible, visible && !audioSettings && !showingInfo && panel == nil && !chatCovered)
                .onPreferenceChange(PhoneChatCover.self) { chatCovered = $0 }
                .onChange(of: composing) { if composing { showingChat = true } }
                #endif
        }
        .onChange(of: waitingSummary, initial: true) { _, summary in
            guard let summary else { waitingExpanded = false; return }
            AccessibilityNotification.Announcement(summary.localized(in: locale)).post()
        }
        .background(ChirpTheme.canvas)
        #if os(iOS)
        .sensoryFeedback(.warning, trigger: call.security.level) { $0 == .verified && $1 == .limited }
        .navigationTitle(Text(verbatim: title))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .sheet(isPresented: $showingInfo) {
            PhoneCallInfo(call: call, title: title, server: app.api?.site.authority,
                          room: app.rooms.first { $0.id == call.chat.admission?.roomID })
        }
        #endif
        .sheet(item: $panel, onDismiss: afterDismiss) { detail in
            RoomSecurityPanel(app: app, call: call, detail: detail) {
                next = $0
                panel = nil
            }
            .chirpSheet()
        }
        .sheet(isPresented: $audioSettings) { AudioPresetSettingsView(call: call).chirpSheet() }
    }

    @ViewBuilder private func layout(_ geometry: GeometryProxy, wide: Bool, chatVisible: Bool) -> some View {
        #if os(macOS)
        VStack(spacing: 0) {
            header(height: geometry.size.height)
            waiting(height: geometry.size.height)
            if !wide {
                picker.labelsHidden().controlSize(.large)
                    .frame(maxWidth: .infinity)
                    .padding(.horizontal, 16).padding(.bottom, 12)
                    .background(ChirpTheme.surface)
            }
            Divider().overlay(ChirpTheme.separator)
            HStack(spacing: 0) {
                if wide || !showingChat {
                    VStack(spacing: 0) {
                        if wide {
                            MacCallSection(title: "成员 · \(call.members.count)", symbol: "person.2")
                        }
                        roster
                    }
                    .frame(maxWidth: .infinity)
                    .background(ChirpTheme.memberCanvas)
                }
                if wide && chatVisible { Divider().overlay(ChirpTheme.separator) }
                if chatVisible {
                    RoomChatPanel(call: call, showsTitle: wide, compact: false, draftFocused: $composing)
                        .frame(width: wide ? min(540, geometry.size.width * 0.5) : nil)
                }
            }.frame(maxHeight: .infinity)
            controls(compact: geometry.size.width < 580)
        }
        .navigationTitle("当前通话")
        .modifier(MacMuteCommand(call: call))
        .focusedSceneValue(\.chirpChatVisible, wide ? $wideChat : $showingChat)
        .toolbar {
            MacToolbarIconItem {
                Button { showingInfo.toggle() } label: {
                    MiniRotationRing(call: call, size: 22)
                }
                .accessibilityLabel("加密与换钥详情")
                .help("加密与换钥详情")
                .accessibilityIdentifier("room-info")
                .popover(isPresented: $showingInfo) { MacRotationPopover(call: call) }
            }
            if wide {
                ToolbarItem(placement: .primaryAction) {
                    Button { wideChat.toggle() } label: {
                        Label(LocalizedStringKey(hasNewMessages ? "聊天 · 有新消息" : "聊天"),
                              systemImage: wideChat ? "sidebar.right" : "bubble.left.and.bubble.right")
                            .labelStyle(.titleAndIcon)
                    }
                    .messageHelp(wideChat ? "隐藏聊天" : "显示聊天")
                    .accessibilityAddTraits(wideChat ? .isSelected : [])
                    .accessibilityIdentifier("toggle-room-chat")
                }
            }
        }
        #else
        let short = geometry.size.height < 420
        let tight = composing && chatVisible && !wide
        HStack(spacing: 0) {
            if wide {
                VStack(spacing: 0) {
                    header(height: geometry.size.height)
                    waiting(height: geometry.size.height)
                    roster
                    controls(compact: false)
                }
                Divider()
            }
            VStack(spacing: 0) {
                if !wide {
                    if !tight || call.showsConnectionWarning || call.error != nil || call.audioInterruption != nil || (!call.listening && !call.isMuted) {
                        header(height: geometry.size.height)
                    }
                    if !tight {
                        waiting(height: geometry.size.height)
                        picker
                    }
                }
                if chatVisible {
                    RoomChatPanel(call: call, showsTitle: wide && !short, compact: tight, draftFocused: $composing)
                } else {
                    roster
                }
                if !wide && !chatVisible { controls(compact: short) }
            }
            .frame(width: wide ? min(500, geometry.size.width * 0.46) : geometry.size.width)
            .frame(maxHeight: .infinity)
        }
        .toolbar {
            if composing {
                ToolbarItem(placement: .topBarTrailing) {
                    Button(action: openSecurity) {
                        MessageLabel(resuming ? "继续核验" : invited ? "查看邀请" : call.security.title,
                                     systemImage: invited ? "envelope.fill" : call.security.symbol)
                            .foregroundStyle(invited ? ChirpTheme.warning.foreground : call.security.tone.foreground)
                    }
                    .accessibilityIdentifier("chat-security")
                }
            }
            if !composing {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { showingInfo = true } label: {
                        MiniRotationRing(call: call, size: 22)
                    }
                    .accessibilityLabel("房间详情")
                    .accessibilityIdentifier("room-info")
                }
            }
            if tight, let summary = waitingSummary {
                ToolbarItem(placement: .topBarTrailing) {
                    Button {
                        composing = false
                        waitingExpanded = true
                    } label: {
                        HStack(spacing: 4) {
                            Image(systemName: "person.2")
                            Text(verbatim: call.requests.count.formatted()).monospacedDigit()
                        }
                    }
                    .messageAccessibilityLabel(summary)
                    .accessibilityIdentifier("chat-waiting")
                }
            }
            // Keep a way to mute a live microphone while the chat occupies
            // the screen, including when the keyboard is hidden.
            if !wide && chatVisible && (composing || call.wantsMicrophone) {
                ToolbarItem(placement: .topBarTrailing) {
                    if call.isMuted {
                        Image(systemName: "mic.slash.fill")
                            .foregroundStyle(ChirpTheme.secondary)
                            .accessibilityLabel("麦克风已静音")
                    } else {
                        CallMuteButton(call: call)
                            .accessibilityIdentifier("room-microphone")
                    }
                }
            }
        }
        #endif
    }

    @ViewBuilder private var picker: some View {
        #if os(iOS)
        // Both destinations and the unread count stay visible at large sizes.
        segmentedPicker
            .controlSize(.large)
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
            .accessibilityShowsLargeContentViewer()
            .padding(.horizontal, 16)
            .padding(.top, 8).padding(.bottom, 2)
        #else
        if typeSize.isAccessibilitySize {
            contentPicker.pickerStyle(.menu)
        } else {
            segmentedPicker
        }
        #endif
    }

    private var segmentedPicker: some View {
        contentPicker.pickerStyle(.segmented)
            #if os(iOS)
            .tint(ChirpTheme.accent)
            #endif
    }

    private var contentPicker: some View {
        Picker("房间内容", selection: $showingChat) {
            Text("成员 · \(call.members.count)").tag(false)
            #if os(iOS)
            if hasNewMessages {
                Text("聊天 · \(call.chat.unreadCount)").tag(true)
                    .messageAccessibilityLabel("\(call.chat.unreadCount) 条新消息")
            } else {
                Text("聊天").tag(true)
            }
            #else
            Text(LocalizedStringKey(hasNewMessages ? "聊天 · 有新消息" : "聊天")).tag(true)
            #endif
        }
        .accessibilityIdentifier("room-content-picker")
    }

    private func header(height: CGFloat) -> some View {
        // Keep recovery actions reachable with large text or a keyboard.
        ViewThatFits(in: .vertical) {
            heading.fixedSize(horizontal: false, vertical: true)
            ScrollView { heading }
        }
        .frame(maxHeight: height * 0.36, alignment: .top)
        .fixedSize(horizontal: false, vertical: true)
        #if os(macOS)
        .background(ChirpTheme.surface)
        #else
        .background(ChirpTheme.canvas)
        #endif
    }

    private var heading: some View {
        VStack(alignment: .leading, spacing: 0) {
            #if os(macOS)
            HStack(spacing: 0) {
                VStack(alignment: .leading, spacing: 7) {
                    roomTitle
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 10) { macBannerBadges }.fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 6) { macBannerBadges }
                    }
                }
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.horizontal, 20).padding(.vertical, 14)
            }
            .foregroundStyle(.white)
            .background {
                RoomArtwork(roomID: call.chat.admission?.roomID ?? title)
            }
            .background(ChirpTheme.sea)
            #endif
            VStack(alignment: .leading, spacing: 8) {
                #if os(iOS)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 14) { connectionStatus }.fixedSize(horizontal: true, vertical: false)
                    VStack(spacing: 5) { connectionStatus }
                }
                .font(.footnote.weight(.semibold))
                .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                .frame(maxWidth: .infinity)
                #endif
                RoomSecurityBar(security: call.security, invitation: invited, resume: resuming, open: openSecurity)
                if !call.isMuted && call.showsConnectionWarning {
                    Label("麦克风开关保持开启，语音恢复后才会发送。现在可以静音。", systemImage: "mic.fill")
                        .padding(8).chirpNotice(ChirpTheme.warning)
                } else if !call.listening && !call.isMuted {
                    Label("已暂停收听，麦克风仍开启。", systemImage: "mic.fill")
                        .padding(8).chirpNotice(ChirpTheme.warning)
                }
                if let interruption = call.audioInterruption {
                    MessageLabel(interruption.status, systemImage: "pause.circle")
                        .padding(8).chirpNotice(ChirpTheme.warning)
                    if call.canResumeAudio {
                        Button("恢复音频", action: call.resumeAudio).chirpPrimaryAction().controlSize(.large)
                    }
                }
                if let error = call.error {
                    ChirpFailureNotice(error, dismiss: call.dismissError)
                    #if os(iOS)
                    if error.code == ClientErrorCode.microphonePermissionRequired.rawValue {
                        Button {
                            if let url = URL(string: UIApplication.openSettingsURLString) { openURL(url) }
                        } label: {
                            Label("打开系统设置", systemImage: "gear").roomActionTarget()
                        }
                        .accessibilityIdentifier("room-microphone-settings")
                    }
                    #endif
                }
            }
            .font(.body)
            .frame(maxWidth: .infinity, alignment: .leading)
            #if os(iOS)
            .padding(.horizontal, 16).padding(.vertical, 8)
            #else
            .padding(.horizontal, 18).padding(.vertical, 10)
            #endif
        }
    }

    #if os(macOS)
    private var roomTitle: some View {
        Text(verbatim: title)
            .font(.system(size: 22, weight: .bold, design: .rounded))
            .foregroundStyle(.white)
            .lineLimit(1)
            .help(Text(verbatim: title))
            .accessibilityAddTraits(.isHeader)
    }

    @ViewBuilder private var macBannerBadges: some View {
        ZStack(alignment: .leading) {
            if call.isSwitchingKeys {
                HStack(spacing: 5) {
                    Image(systemName: "lock.shield.fill").font(.caption2.weight(.semibold))
                    MessageText("端到端加密已就绪").font(.caption.weight(.semibold))
                }.hidden()
            }
            HStack(spacing: 5) {
                Image(systemName: call.isConnected ? "lock.shield.fill" : "lock.rotation")
                    .font(.caption2.weight(.semibold))
                MessageText(call.status).font(.caption.weight(.semibold))
            }
        }
        .foregroundStyle(.white)
        .padding(.horizontal, 10).padding(.vertical, 4)
        .background(.white.opacity(0.16), in: .capsule)
        .overlay { Capsule().strokeBorder(.white.opacity(0.28), lineWidth: 0.75).allowsHitTesting(false) }

        if !call.showsConnectionWarning {
            HStack(spacing: 5) {
                Image(systemName: call.isMuted ? "mic.slash.fill" : "mic.fill")
                    .font(.caption2.weight(.semibold))
                MessageText(call.microphoneDescription).font(.caption.weight(.semibold))
            }
            .foregroundStyle(.white)
            .padding(.horizontal, 10).padding(.vertical, 4)
            .background((call.isMuted ? Color.white : ChirpTheme.accent).opacity(call.isMuted ? 0.16 : 0.72), in: .capsule)
            .overlay { Capsule().strokeBorder(.white.opacity(0.28), lineWidth: 0.75).allowsHitTesting(false) }
        }
    }
    #endif

    @ViewBuilder private func waiting(height: CGFloat) -> some View {
        if !call.requests.isEmpty {
            VStack(spacing: 0) {
                WaitingDisclosure(count: call.requests.count, expanded: $waitingExpanded)
                    #if os(iOS)
                    .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
                    .accessibilityShowsLargeContentViewer()
                    #endif
                if waitingExpanded {
                    MemberWaitingList(call: call, app: app)
                        #if os(iOS)
                        .frame(maxHeight: min(364, height * 0.48))
                        #else
                        .frame(maxHeight: min(300, height * 0.32))
                        #endif
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(.horizontal, 16)
            #if os(macOS)
            .padding(.bottom, 12)
            .background(ChirpTheme.surface)
            #endif
        }
    }

    @ViewBuilder private var connectionStatus: some View {
        ZStack(alignment: .leading) {
            if call.isSwitchingKeys {
                MessageLabel("端到端加密已就绪", systemImage: "lock.shield.fill").hidden()
            }
            MessageLabel(call.status, systemImage: call.isConnected ? "lock.shield.fill" : "lock.rotation")
                .foregroundStyle(call.isConnected ? ChirpTheme.success.foreground : ChirpTheme.info.foreground)
                .contentTransition(.opacity)
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: call.isSwitchingKeys)
        if !call.showsConnectionWarning {
            MessageLabel(call.microphoneDescription, systemImage: call.isMuted ? "mic.slash.fill" : "mic.fill")
                .foregroundStyle(call.isMuted ? ChirpTheme.secondary : ChirpTheme.accent)
        }
    }

    #if os(macOS)
    private var columns: [GridItem] {
        if typeSize.isAccessibilitySize { return [GridItem(.flexible())] }
        return [GridItem(.adaptive(minimum: 176, maximum: 236), spacing: 12)]
    }
    #endif

    private var duplicateNames: Set<String> {
        var counts: [String: Int] = [:]
        for member in call.members {
            if let label = member.identity.label, !label.isEmpty {
                counts[label, default: 0] += 1
            }
        }
        return Set(counts.filter { $0.value > 1 }.keys)
    }

    private var roster: some View {
        let duplicates = duplicateNames
        return ScrollView {
            #if os(macOS)
            LazyVGrid(columns: columns, spacing: 12) {
                ForEach(call.members) { member in participant(member, duplicateName: isDuplicate(member, in: duplicates)) }
            }
            .padding(16)
            #else
            PhoneGridLayout(columns: .adaptive(minimum: 152, limit: typeSize >= .xxLarge ? 1 : 3), spacing: 12) {
                ForEach(call.members) { member in participant(member, duplicateName: isDuplicate(member, in: duplicates)) }
            }
            .padding(.horizontal, 16).padding(.vertical, 14)
            #endif
        }
        .accessibilityLabel("成员 · \(call.members.count)")
        .overlay {
            if call.members.isEmpty { ProgressView("正在同步房间成员") }
        }
    }

    private func isDuplicate(_ member: CallMember, in duplicates: Set<String>) -> Bool {
        guard let label = member.identity.label else { return false }
        return duplicates.contains(label)
    }

    @ViewBuilder private func participant(_ member: CallMember, duplicateName: Bool) -> some View {
        let own = member.identity == .own
        let speaking = call.isConnected && member.isSpeaking && (!own || !call.isMuted)
        let volume = call.playback.volume(for: member)
        let delayed = call.audioDelayed(for: member)
        #if os(iOS)
        PhoneParticipantTile(identity: member.identity, speaking: speaking, audio: member.audio,
                             audioDelayed: delayed, platform: member.platform, volume: volume,
                             duplicateName: duplicateName) {
            panel = .member(member.id)
        }
        #else
        MacParticipantTile(identity: member.identity, ownName: app.name, speaking: speaking, audio: member.audio,
                           audioDelayed: delayed, platform: member.platform, volume: volume,
                           duplicateName: duplicateName) {
            panel = .member(member.id)
        }
        #endif
    }

    private func controls(compact: Bool) -> some View {
        RoomCallControls(call: call, audio: call.audio, attachments: call.attachments, compact: compact) { audioSettings = true }
            #if os(macOS)
            .padding(.horizontal, 16).padding(.vertical, compact ? 10 : 12)
            .frame(maxWidth: .infinity)
            .background(ChirpTheme.canvas)
            .overlay(alignment: .top) { Divider().overlay(ChirpTheme.separator.opacity(0.6)) }
            #else
            .padding(.horizontal, 14).padding(.top, 8).padding(.bottom, 10)
            .frame(maxWidth: .infinity)
            .background(ChirpTheme.canvas)
            #endif
    }
}

#if os(macOS)
private struct MacParticipantTile: View {
    let identity: RoomIdentity
    let ownName: String
    let speaking: Bool
    let audio: RoomAudioStatus?
    var audioDelayed = false
    var platform = ""
    var volume: MemberVolume?
    var duplicateName = false
    let openDetails: () -> Void
    @Environment(\.colorSchemeContrast) private var contrast
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var hovered = false

    private var resolvedPlatform: String {
        if !platform.isEmpty { return platform }
        return identity == .own ? "macos" : ""
    }

    var body: some View {
        VStack(spacing: 10) {
            IdentityAvatar(identity: identity, size: 60, isSpeaking: speaking, showVerifiedBadge: true)
            VStack(spacing: 3) {
                nameBlock
            }
            .fixedSize(horizontal: false, vertical: true)
            .frame(minHeight: 34)
            if audioDelayed { MemberAudioDelay() }
            Spacer(minLength: 0)
            HStack(spacing: 6) {
                MemberAudioIndicators(audio: audio)
                if speaking {
                    Image(systemName: "waveform")
                        .font(.subheadline.weight(.semibold))
                        .foregroundStyle(ChirpTheme.accent)
                        .symbolEffect(.variableColor.iterative, options: .repeating, isActive: !reduceMotion)
                        .accessibilityLabel("正在说话")
                }
                if let volume, volume.percent != 100 {
                    MemberVolumeLabel(volume: volume)
                        .font(.caption.weight(.semibold))
                        .padding(.horizontal, 7).padding(.vertical, 3)
                        .background(volume.isMuted ? ChirpTheme.warning.background : ChirpTheme.accentSubtle, in: .capsule)
                }
            }
        }
        .foregroundStyle(ChirpTheme.ink)
        .multilineTextAlignment(.center)
        .padding(.horizontal, 14).padding(.top, 22).padding(.bottom, 16)
        .frame(maxWidth: .infinity, minHeight: 168)
        .background(speaking ? ChirpTheme.accentSubtle : ChirpTheme.surface,
                    in: RoundedRectangle(cornerRadius: 18, style: .continuous))
        .contentShape(RoundedRectangle(cornerRadius: 18, style: .continuous))
        .overlay {
            RoundedRectangle(cornerRadius: 18, style: .continuous)
                .strokeBorder(speaking ? ChirpTheme.accent
                              : (hovered && volume != nil ? ChirpTheme.accent.opacity(0.45)
                                 : (contrast == .increased ? ChirpTheme.border : ChirpTheme.separator)),
                              lineWidth: speaking ? 2 : 0.75)
                .allowsHitTesting(false)
        }
        .overlay(alignment: .topLeading) {
            PlatformBadge(platform: resolvedPlatform, compact: true, subtle: true)
                .padding(11)
        }
        .overlay(alignment: .topTrailing) {
            if let volume {
                Button(action: openDetails) {
                    Image(systemName: "info.circle")
                        .font(.system(size: 15, weight: .medium))
                        .foregroundStyle(ChirpTheme.secondary.opacity(0.85))
                        .frame(width: 28, height: 28)
                        .contentShape(Circle())
                }
                .buttonStyle(.plain)
                .background { MacHoverHighlight(shape: Circle(), fill: ChirpTheme.hover) }
                .padding(6)
                .accessibilityLabel("成员详情")
                .accessibilityValue(Text(volume.gain, format: .percent))
                .accessibilityIdentifier("member-playback")
                .help("查看成员详情、调整音量或发起核验")
            }
        }
        .shadow(color: ChirpTheme.shadow.opacity(0.28), radius: 7, y: 2)
        .onHover { hovered = $0 }
        .onTapGesture { if volume != nil { openDetails() } }
        .privacySensitive()
        .contextMenu {
            if volume != nil {
                Button("成员详情", action: openDetails)
            }
        }
        .accessibilityElement(children: .contain)
    }

    @ViewBuilder private var nameBlock: some View {
        switch identity {
        case .own:
            Text(verbatim: ownName.isEmpty ? "你" : ownName)
                .font(.system(.body, design: .rounded, weight: .semibold))
                .lineLimit(2)
            Text("本机")
                .font(.caption)
                .foregroundStyle(ChirpTheme.secondary)
        case .pending(let account):
            Text("正在确认房间身份")
                .font(.callout.weight(.semibold))
                .foregroundStyle(ChirpTheme.secondary)
            Text(verbatim: String(account.prefix(6).hexString))
                .font(.caption.monospaced())
                .foregroundStyle(ChirpTheme.secondary)
        case .friend(let label, let fingerprint, _):
            Text(verbatim: label)
                .font(.system(.body, design: .rounded, weight: .semibold))
                .lineLimit(2)
            if duplicateName {
                Text(verbatim: String(fingerprint.prefix(6).hexString))
                    .font(.caption.monospaced())
                    .foregroundStyle(ChirpTheme.secondary)
            }
        case .guest(let name, let fingerprint, _, let isNew):
            if let name, !name.isEmpty {
                Text(verbatim: name)
                    .font(.system(.body, design: .rounded, weight: .semibold))
                    .lineLimit(2)
                Text(isNew ? "新设备 · 未核验" : "未核验")
                    .font(.caption.weight(.medium))
                    .foregroundStyle(ChirpTheme.warning.foreground)
                if duplicateName {
                    Text(verbatim: String(fingerprint.prefix(6).hexString))
                        .font(.caption.monospaced())
                        .foregroundStyle(ChirpTheme.secondary)
                }
            } else {
                Text("未核验设备")
                    .font(.system(.body, design: .rounded, weight: .semibold))
                Text(verbatim: String(fingerprint.prefix(6).hexString))
                    .font(.caption.monospaced())
                    .foregroundStyle(ChirpTheme.secondary)
            }
        }
    }
}
#endif

private struct RoomCallControls: View {
    @ObservedObject var call: CallController
    @ObservedObject var audio: CallAudioController
    @ObservedObject var attachments: RoomAttachmentController
    let compact: Bool
    let settings: () -> Void
    @State private var confirmLeave = false

    var body: some View {
        #if os(iOS)
        let layout = PhoneGridLayout(columns: .singleRow, spacing: 8)
        GlassEffectContainer(spacing: 10) {
            dockContent(layout)
        }
        .buttonStyle(CallDockGlassStyle(shape: controlShape))
        .frame(maxWidth: 440)
        .preference(key: PhoneChatCover.self, value: confirmLeave)
        #else
        dockContent(HStackLayout(spacing: 8))
            .buttonStyle(CallDockGlassStyle(shape: controlShape))
            .frame(maxWidth: 900)
        #endif
    }

    @ViewBuilder private func dockContent<L: Layout>(_ layout: L) -> some View {
        layout {
            Button { [wasMuted = !call.wantsMicrophone] in
                // A delayed tap on Mute must never reopen a microphone muted elsewhere.
                if !wasMuted { call.muteIfNeeded() }
                else if !call.wantsMicrophone { call.toggleMicrophone() }
            } label: {
                control(call.openingOnEntry ? "取消开麦" : (call.isMuted ? "开麦" : "静音"),
                        symbol: !call.wantsMicrophone ? "mic.fill" : "mic.slash.fill",
                        busy: call.isChangingMicrophone)
            }
            .buttonStyle(CallDockGlassStyle(shape: controlShape,
                                            tint: call.isMuted ? nil : ChirpTheme.accent,
                                            foreground: call.isMuted ? ChirpTheme.ink : ChirpTheme.onAccent))
            .disabled(!call.canToggleMicrophone)
            .messageAccessibilityLabel(call.openingOnEntry ? "取消开麦" : (call.isMuted ? "开启麦克风" : "关闭麦克风"))
            .messageAccessibilityValue(call.microphoneDescription)
            .messageHelp(call.openingOnEntry ? "取消开麦" : (call.isMuted ? "开启麦克风" : "关闭麦克风"))
            .accessibilityIdentifier("room-microphone")

            #if os(iOS)
            outputButton
            #else
            Button(action: call.toggleListening) {
                control(call.listening ? "暂停收听" : "恢复收听",
                        symbol: call.listening ? "speaker.slash.fill" : "speaker.wave.2.fill",
                        shortTitle: call.listening ? "暂停播放" : "继续播放")
            }
            .buttonStyle(CallDockGlassStyle(shape: controlShape,
                                            tint: call.listening ? nil : ChirpTheme.warning.background,
                                            foreground: call.listening ? ChirpTheme.ink : ChirpTheme.warning.foreground))
            .messageAccessibilityLabel(call.listening ? "暂停收听" : "恢复收听")
            .messageAccessibilityHint("收听开关只影响本机播放，麦克风静音状态保持不变。")
            .messageHelp("收听开关只影响本机播放，麦克风静音状态保持不变。")
            .accessibilityIdentifier("listen-to-call")
            #endif

            #if os(macOS)
            if let notice = audio.volumeNotice {
                Button(action: settings) {
                    control("音量为零", symbol: "exclamationmark.triangle.fill")
                }
                .buttonStyle(CallDockGlassStyle(shape: controlShape,
                                                tint: ChirpTheme.warning.background,
                                                foreground: ChirpTheme.warning.foreground))
                .accessibilityLabel("音频设置")
                .messageAccessibilityValue(notice)
                .accessibilityIdentifier("room-audio-settings")
                .messageHelp(notice)
            } else { settingsButton }
            #else
            settingsButton
            #endif

            #if os(macOS)
            if !compact { Spacer(minLength: 0) }
            #endif
            Button(role: .destructive) {
                if call.chat.messages.isEmpty && call.chat.draft.isEmpty && !attachments.isSending && attachments.unpublished.isEmpty {
                    call.leave()
                } else {
                    confirmLeave = true
                }
            } label: {
                control("离开", symbol: "phone.down.fill")
            }
            .buttonStyle(CallDockGlassStyle(shape: controlShape,
                                            tint: ChirpTheme.danger.background.opacity(0.92),
                                            foreground: ChirpTheme.danger.foreground))
            .accessibilityLabel("离开房间")
            .messageHelp("离开房间")
            .accessibilityIdentifier("leave-room")
            .chirpConfirmation("离开房间", isPresented: $confirmLeave) {
                Button("离开房间", role: .destructive) { call.leave() }
                Button("取消", role: .cancel) {}
            } message: {
                Text("离开会清空本机的聊天记录、草稿和附件缓存，并停止传输。已另存的文件会保留。")
            }
        }
    }

    #if os(iOS)
    private var outputButton: some View {
        let next = audio.devices.alternateBuiltInOutput
        let action: LocalizedMessage = switch next {
        case .speaker: "切到扬声器"
        case .receiver: "切到听筒"
        default: "输出设备"
        }
        let symbol = next == .speaker ? "speaker.wave.2.fill" : next == .receiver ? "iphone" : "airplayaudio"
        return Button {
            if let next { Task { await call.switchOutput(to: next) } }
            else { settings() }
        } label: {
            control(action, symbol: symbol, busy: audio.isChangingDevice, shortTitle: next == nil ? "输出" : nil)
        }
        .disabled(!audio.isAvailable || audio.hasPendingWork || call.isChangingAudioPreset || call.isChangingMicrophone)
        .messageAccessibilityLabel(action)
        .messageAccessibilityValue(audio.devices.outputTitle)
        .accessibilityIdentifier("room-audio-output")
        .contextMenu { Button("输出设备", action: settings) }
        .task { await audio.refresh() }
    }
    #endif

    private var controlShape: RoundedRectangle {
        #if os(macOS)
        RoundedRectangle(cornerRadius: 20, style: .continuous)
        #else
        RoundedRectangle(cornerRadius: 20, style: .continuous)
        #endif
    }

    private var settingsButton: some View {
        Button(action: settings) {
            control("音频设置", symbol: "slider.horizontal.3", shortTitle: "声音")
        }
        .accessibilityLabel("音频设置")
        .accessibilityIdentifier("room-audio-settings")
        .messageHelp("音频设置")
    }

    private func control(_ caption: LocalizedMessage, symbol: String, busy: Bool = false,
                         shortTitle: LocalizedMessage? = nil) -> some View {
        #if os(macOS)
        let layout = compact ? AnyLayout(VStackLayout(spacing: 4)) : AnyLayout(HStackLayout(spacing: 7))
        return layout {
            if busy { ProgressView().controlSize(.small) }
            else { Image(systemName: symbol) }
            MessageText(compact ? shortTitle ?? caption : caption)
                .font(compact ? .callout.weight(.medium) : .body.weight(.medium))
                .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
        }
        .font(.body.weight(.medium))
        .padding(.horizontal, compact ? 6 : 15).padding(.vertical, 5)
        .frame(minWidth: compact ? 44 : 100, maxWidth: compact ? .infinity : nil, minHeight: compact ? 50 : 38)
        #else
        let layout = compact ? AnyLayout(HStackLayout(spacing: 6)) : AnyLayout(VStackLayout(spacing: 5))
        return layout {
            Group {
                if busy { ProgressView().controlSize(.small) }
                else { Image(systemName: symbol) }
            }
            .font(.title3.weight(.semibold))
            .frame(height: 26)
            MessageText(shortTitle ?? caption).font(.footnote.weight(.semibold))
                .multilineTextAlignment(.center).fixedSize(horizontal: false, vertical: true)
        }
        .padding(.horizontal, 4).padding(.vertical, compact ? 4 : 9)
        .frame(maxWidth: .infinity, minHeight: compact ? 46 : 66, maxHeight: .infinity)
        .contentShape(.rect)
        .dynamicTypeSize(...DynamicTypeSize.xxLarge)
        .accessibilityShowsLargeContentViewer { MessageLabel(caption, systemImage: symbol) }
        #endif
    }
}

private struct CallDockGlassStyle<S: InsettableShape>: ButtonStyle {
    let shape: S
    var tint: Color? = nil
    var foreground: Color = ChirpTheme.ink
    @Environment(\.isEnabled) private var enabled
    @Environment(\.colorSchemeContrast) private var contrast
    @State private var hovered = false

    func makeBody(configuration: Configuration) -> some View {
        let highlight = enabled && (hovered || configuration.isPressed)
        #if os(macOS)
        let fill: Color = if let tint {
            tint.opacity(configuration.isPressed ? 0.82 : hovered ? 0.92 : 1)
        } else {
            configuration.isPressed ? ChirpTheme.selectedBackground : hovered ? ChirpTheme.hover : ChirpTheme.surface
        }
        configuration.label
            .foregroundStyle(enabled ? foreground : ChirpTheme.disabledForeground)
            .background(fill, in: shape)
            .overlay {
                shape.strokeBorder(highlight ? ChirpTheme.focusRing
                                   : contrast == .increased ? ChirpTheme.border : ChirpTheme.separator,
                                   lineWidth: highlight || contrast == .increased ? 1 : 0.75)
                    .allowsHitTesting(false)
            }
            .shadow(color: ChirpTheme.shadow.opacity(0.28), radius: 5, y: 1)
            .contentShape([.interaction, .focusEffect], shape)
            .onHover { hovered = $0 }
        #else
        let activeTint = tint ?? (highlight ? ChirpTheme.accent.opacity(configuration.isPressed ? 0.20 : 0.10) : nil)
        configuration.label
            .foregroundStyle(enabled ? foreground : ChirpTheme.disabledForeground)
            .glassEffect(.regular.tint(activeTint), in: shape)
            .overlay {
                shape.strokeBorder(contrast == .increased ? ChirpTheme.border : ChirpTheme.separator.opacity(0.55),
                                   lineWidth: contrast == .increased ? 1 : 0.6)
                    .allowsHitTesting(false)
            }
            .contentShape(shape)
            .onHover { hovered = $0 }
        #endif
    }
}
