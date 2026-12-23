import SwiftUI

struct AttachmentCacheSettingsView: View {
    private let cache: AttachmentCache
    init(cache: AttachmentCache = .shared) { self.cache = cache }
    @State private var bytes: Int64?
    @State private var busy = false
    @State private var confirmingClear = false
    @State private var didClear = false
    @State private var error: ClientFailure?

    var body: some View {
        ChirpForm {
            Section {
                VStack(alignment: .leading, spacing: 14) {
                    HStack(spacing: 14) {
                        GullArtwork(pose: .folder, size: 64)
                        VStack(alignment: .leading, spacing: 4) {
                            Text("附件缓存占用")
                                .font(.subheadline.weight(.medium))
                                .foregroundStyle(ChirpTheme.secondary)
                            if let bytes {
                                Text(bytes, format: .byteCount(style: .file, spellsOutZero: false))
                                    .font(.system(.largeTitle, design: .rounded, weight: .bold))
                                    .monospacedDigit()
                                    .foregroundStyle(ChirpTheme.ink)
                            } else {
                                ProgressView()
                            }
                        }
                        Spacer(minLength: 0)
                    }
                    if let bytes {
                        let limit: Int64 = 512 * 1024 * 1024
                        let fraction = min(1.0, max(0.0, Double(bytes) / Double(limit)))
                        VStack(alignment: .leading, spacing: 6) {
                            ProgressView(value: fraction)
                                .tint(fraction >= 0.85 ? ChirpTheme.warning.foreground : ChirpTheme.accent)
                            HStack {
                                Text("临时缓存上限 512 MB")
                                Spacer(minLength: 0)
                                Text(fraction, format: .percent.precision(.fractionLength(0)))
                                    .monospacedDigit()
                            }
                            .font(.caption)
                            .foregroundStyle(ChirpTheme.secondary)
                        }
                    }
                }
                .padding(.vertical, 8)
                .accessibilityElement(children: .combine)
            } footer: {
                #if os(iOS)
                MessageText("离开房间时会清空缓存。如果应用意外退出，缓存会在下次打开时清空。")
                    .foregroundStyle(ChirpTheme.secondary)
                #else
                MessageText("离房时自动清理附件缓存；如果应用意外退出，下次启动时也会自动清理。").foregroundStyle(ChirpTheme.secondary)
                #endif
            }
            Section {
                Label("清理会停止传输，当前聊天中的附件将无法再打开。另存的文件会保留。", systemImage: "info.circle")
                    .foregroundStyle(ChirpTheme.secondary).fixedSize(horizontal: false, vertical: true)
                    #if os(macOS)
                    .lineSpacing(3).padding(.vertical, 4)
                    #else
                    .font(.callout).padding(.vertical, 6)
                    #endif
                Button(role: .destructive) { confirmingClear = true } label: {
                    #if os(macOS)
                    MessageLabel(busy ? "正在清理附件" : "清空全部附件缓存", systemImage: "trash")
                    #else
                    MessageLabel("清空全部附件缓存", systemImage: "trash")
                        .phoneDestructiveLabel()
                    #endif
                }
                #if os(macOS)
                .macDestructiveAction()
                #endif
                .disabled(busy || bytes == nil)
                .accessibilityIdentifier("clear-attachment-cache")
                .chirpConfirmation("清空所有房间的附件缓存？", isPresented: $confirmingClear) {
                    Button("清空全部附件缓存", role: .destructive, action: clear)
                    Button("取消", role: .cancel) {}
                } message: {
                    Text("这会取消传输，当前聊天中的附件也将无法打开。语音、文字消息和另存的文件会保留。")
                }
                #if os(iOS)
                if busy { ProgressView("正在清理附件") }
                #endif
                if didClear {
                    MessageLabel("附件缓存已清空", systemImage: "checkmark.circle").foregroundStyle(ChirpTheme.success.foreground)
                        .accessibilityIdentifier("attachment-cache-cleared")
                }
                if let error { ChirpFailureNotice(error) }
            }
        }
        .messageNavigationTitle("附件缓存")
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .task {
            ClientLog.shared.record(.navigation, "attachmentCache")
            await measure()
        }
    }

    private func measure() async {
        bytes = await Task.detached(priority: .utility) { [cache] in cache.size() }.value
    }

    private func clear() {
        // Even an empty disk cache can have transfers in progress.
        guard !busy else { return }
        busy = true
        didClear = false
        error = nil
        Task {
            do {
                try await Task.detached(priority: .utility) { [cache] in try cache.clearAll() }.value
                ClientLog.shared.record(.settings, "clearAttachmentCache", outcome: .succeeded)
                didClear = true
            } catch {
                ClientLog.shared.record(.settings, "clearAttachmentCache", outcome: .failed, failure: ClientFailure(.attachmentCacheFailed))
                self.error = ClientFailure(.attachmentCacheFailed)
            }
            // Leases are revoked even when deleting a file fails.
            NotificationCenter.default.post(name: AttachmentCache.didClear, object: nil)
            await measure()
            busy = false
        }
    }
}

#Preview("附件缓存") {
    NavigationStack {
        AttachmentCacheSettingsView(cache: AttachmentCache(directory: FileManager.default.temporaryDirectory.appendingPathComponent(UUID().uuidString)))
    }
}
