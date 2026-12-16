import Accessibility
import SwiftUI

private extension CallController {
    var microphoneDescription: LocalizedMessage {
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

    private var verification: RoomVerificationStatus? {
        call.verificationStatus(in: app)
    }

    private var waitingSummary: LocalizedMessage? {
        guard !call.requests.isEmpty else { return nil }
        return WaitingDisclosure.summary(count: call.requests.count, status: verification)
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
                .environment(\.phoneChatVisible, visible && !audioSettings && !showingInfo && !chatCovered)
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
        .sensoryFeedback(.warning, trigger: call.needsVerification) { !$0 && $1 }
        .navigationTitle(Text(verbatim: title))
        .navigationBarTitleDisplayMode(.inline)
        .toolbar(.hidden, for: .tabBar)
        .sheet(isPresented: $showingInfo) {
            PhoneCallInfo(call: call, title: title, server: app.api?.site.authority,
                          room: app.rooms.first { $0.id == call.chat.admission?.roomID })
        }
        #endif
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
            Divider().overlay(ChirpTheme.separator)
            controls(compact: geometry.size.width < 580)
        }
        .navigationTitle("当前通话")
        .modifier(MacMuteCommand(call: call))
        .focusedSceneValue(\.chirpChatVisible, wide ? $wideChat : $showingChat)
        .toolbar {
            MacToolbarIconItem {
                Button { showingInfo.toggle() } label: {
                    Label("加密与换钥详情", systemImage: "info.circle").fontWeight(.regular)
                }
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
            if !composing {
                ToolbarItem(placement: .topBarTrailing) {
                    Button { showingInfo = true } label: { Label("房间详情", systemImage: "info.circle") }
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
            if !wide && chatVisible && (composing || !call.isMuted) {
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
        VStack(alignment: .leading, spacing: 8) {
            #if os(macOS)
            HStack(spacing: 14) {
                Image(systemName: "waveform")
                    .font(.system(size: 22, weight: .medium))
                    .foregroundStyle(ChirpTheme.accent)
                    .frame(width: 46, height: 46)
                    .background(ChirpTheme.accentSubtle, in: .rect(cornerRadius: 14))
                    .accessibilityHidden(true)
                VStack(alignment: .leading, spacing: 6) {
                    roomTitle
                    ViewThatFits(in: .horizontal) {
                        HStack(spacing: 16) { connectionStatus }.fixedSize(horizontal: true, vertical: false)
                        VStack(alignment: .leading, spacing: 5) { connectionStatus }
                    }.font(.callout.weight(.medium))
                }
            }
            #else
            ViewThatFits(in: .horizontal) {
                HStack(spacing: 14) { connectionStatus }.fixedSize(horizontal: true, vertical: false)
                VStack(spacing: 5) { connectionStatus }
            }
            .font(.footnote.weight(.semibold))
            .dynamicTypeSize(...DynamicTypeSize.xxxLarge)
            .frame(maxWidth: .infinity)
            #endif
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
        .padding(.horizontal, 20).padding(.vertical, 14)
        #endif
    }

    #if os(macOS)
    private var roomTitle: some View {
        Text(verbatim: title)
            .font(.title.weight(.semibold))
            .foregroundStyle(ChirpTheme.ink)
            .lineLimit(2)
            .help(Text(verbatim: title))
            .accessibilityAddTraits(.isHeader)
    }
    #endif

    @ViewBuilder private func waiting(height: CGFloat) -> some View {
        if !call.requests.isEmpty {
            VStack(spacing: 0) {
                WaitingDisclosure(count: call.requests.count, status: verification, expanded: $waitingExpanded)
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
        return [GridItem(.adaptive(minimum: 284), spacing: 12)]
    }
    #endif

    private var roster: some View {
        ScrollView {
            #if os(macOS)
            LazyVGrid(columns: columns, spacing: 12) {
                ForEach(call.members) { member in participant(member) }
            }
            .padding([.horizontal, .bottom], 16).padding(.top, 8)
            #else
            PhoneGridLayout(columns: .adaptive(minimum: 152, limit: typeSize >= .xxLarge ? 1 : 3), spacing: 12) {
                ForEach(call.members) { member in participant(member) }
            }
            .padding(.horizontal, 16).padding(.vertical, 14)
            #endif
        }
        .accessibilityLabel("成员 · \(call.members.count)")
        .overlay {
            if call.members.isEmpty { ProgressView("正在同步房间成员") }
        }
    }

    @ViewBuilder private func participant(_ member: CallMember) -> some View {
        let own = member.identity == .own
        let speaking = call.isConnected && member.isSpeaking && (!own || !call.isMuted)
        let volume = call.playback.volume(for: member)
        let panel = MemberPlaybackPanel(call: call, entryID: member.id)
        let delayed = call.audioDelayed(for: member)
        #if os(iOS)
        PhoneParticipantTile(identity: member.identity, speaking: speaking, audio: member.audio,
                             audioDelayed: delayed, playback: volume.map { ($0, panel) })
        #else
        HStack(spacing: 12) {
            IdentityAvatar(identity: member.identity, size: 44, isSpeaking: speaking)
            VStack(alignment: .leading, spacing: 4) {
                RoomIdentityLabel(identity: member.identity, inlineFingerprint: true)
                    .font(.body.weight(.semibold))
                    .foregroundStyle(ChirpTheme.ink)
                if delayed { MemberAudioDelay() }
                HStack(spacing: 8) {
                    MemberAudioIndicators(audio: member.audio)
                    if speaking {
                        Image(systemName: "waveform").font(.title3).foregroundStyle(ChirpTheme.accent)
                            .accessibilityLabel("正在说话")
                    }
                }
            }
            Spacer(minLength: 0)
            if let volume, case let .friend(label, _, _) = member.identity {
                MacMemberVolumeButton(label: label, volume: volume, panel: panel)
            }
        }
        .padding(.horizontal, 14).padding(.vertical, 12)
        .frame(maxWidth: .infinity, minHeight: 72, alignment: .leading)
        .background(speaking ? ChirpTheme.accentSubtle : ChirpTheme.surface, in: .rect(cornerRadius: 14))
        .contentShape(.rect(cornerRadius: 14))
        .overlay {
            RoundedRectangle(cornerRadius: 14)
                .strokeBorder(speaking ? ChirpTheme.accent : ChirpTheme.separator,
                              lineWidth: speaking ? 2 : 0.5)
                .allowsHitTesting(false)
        }
        .privacySensitive()
        .accessibilityElement(children: .contain)
        #endif
    }

    private func controls(compact: Bool) -> some View {
        RoomCallControls(call: call, audio: call.audio, attachments: call.attachments, compact: compact) { audioSettings = true }
            #if os(macOS)
            .padding(.horizontal, 16).padding(.vertical, compact ? 10 : 14)
            #else
            .padding(.horizontal, 16).padding(.vertical, 10)
            .overlay(alignment: .top) { Divider().overlay(ChirpTheme.separator) }
            #endif
            .frame(maxWidth: .infinity)
            .background(ChirpTheme.raised)
    }
}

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
        #else
        let layout = HStackLayout(spacing: 8)
        #endif
        layout {
            Button { [wasMuted = call.isMuted] in
                // A delayed tap on Mute must never reopen a microphone muted elsewhere.
                if !wasMuted { call.muteIfNeeded() }
                else if call.isMuted { call.toggleMicrophone() }
            } label: {
                control(call.isMuted ? "开麦" : "静音", symbol: call.isMuted ? "mic.fill" : "mic.slash.fill",
                        busy: call.isChangingMicrophone)
            }
            .buttonStyle(ChirpButtonStyle(shape: controlShape, tone: call.isMuted ? .secondary : .primary))
            .disabled(!call.canToggleMicrophone)
            .messageAccessibilityLabel(call.isMuted ? "开启麦克风" : "关闭麦克风")
            .messageAccessibilityValue(call.microphoneDescription)
            .messageHelp(call.isMuted ? "开启麦克风" : "关闭麦克风")
            .accessibilityIdentifier("room-microphone")

            #if os(iOS)
            outputButton
            #else
            Button(action: call.toggleListening) {
                control(call.listening ? "暂停收听" : "恢复收听", symbol: call.listening ? "speaker.slash.fill" : "speaker.wave.2.fill",
                        shortTitle: call.listening ? "暂停播放" : "继续播放")
            }
            .messageAccessibilityLabel(call.listening ? "暂停收听" : "恢复收听")
            .messageAccessibilityHint("收听开关只影响本机播放，麦克风静音状态保持不变。")
            .messageHelp("收听开关只影响本机播放，麦克风静音状态保持不变。")
            .accessibilityIdentifier("listen-to-call")
            #endif

            Button(action: settings) {
                control("音频设置", symbol: "slider.horizontal.3", shortTitle: "声音")
            }
            .accessibilityLabel("音频设置")
            .accessibilityIdentifier("room-audio-settings")
            .messageHelp("音频设置")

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
            .buttonStyle(ChirpButtonStyle(shape: controlShape, tone: .quietDanger))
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
        .buttonStyle(ChirpButtonStyle(shape: controlShape, tone: .neutral))
        #if os(macOS)
        .frame(maxWidth: 900)
        #else
        .frame(maxWidth: 440)
        .preference(key: PhoneChatCover.self, value: confirmLeave)
        #endif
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
        RoundedRectangle(cornerRadius: 10, style: .continuous)
        #else
        RoundedRectangle(cornerRadius: 17)
        #endif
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
