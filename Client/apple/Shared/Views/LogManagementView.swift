import SwiftUI
import UniformTypeIdentifiers

private struct ChirpLogExport: Transferable {
    static let contentType = UTType(exportedAs: "cn.youzifeile.chirp.log", conformingTo: .data)
    let data: Data
    let filename = ClientLog.exportFilename()

    static var transferRepresentation: some TransferRepresentation {
        DataRepresentation(exportedContentType: contentType) { $0.data }
    }
}

struct LogManagementView: View {
    var body: some View {
        ChirpForm {
            Section {
                HStack(spacing: 14) {
                    GullArtwork(pose: .journal, size: 60)
                    VStack(alignment: .leading, spacing: 4) {
                        Text("日志管理")
                            .font(.title3.weight(.bold))
                            .foregroundStyle(ChirpTheme.ink)
                        Text("仅记录本机操作与性能，保留最近 24 小时。")
                            .font(.callout)
                            .foregroundStyle(ChirpTheme.secondary)
                            .fixedSize(horizontal: false, vertical: true)
                    }
                    Spacer(minLength: 0)
                }
                .padding(.vertical, 6)
            }
            LogManagementSections()
        }
        .messageNavigationTitle("日志管理")
        #if os(iOS)
        .navigationBarTitleDisplayMode(.inline)
        #endif
        .onAppear { ClientLog.shared.record(.navigation, "logSettings") }
    }
}

struct LogManagementSections: View {
    @AppStorage(ClientLog.preference) private var enabled = false
    @State private var busy = false
    @State private var confirmingClear = false
    @State private var exporting = false
    @State private var document: ChirpLogExport?
    @State private var status: (text: LocalizedMessage, failed: Bool)?

    var body: some View {
        Group {
            Section {
                Toggle(isOn: Binding(get: { enabled }, set: { value in
                    status = nil
                    ClientLog.shared.setEnabled(value)
                })) {
                    MessageLabel("记录客户端日志", systemImage: "doc.text")
                        #if os(iOS)
                        .labelStyle(PhoneSectionIcon(colors: ChirpTheme.teal))
                        #else
                        .chirpSectionIcon()
                        #endif
                }
                .accessibilityIdentifier("log-recording")
            } footer: {
                MessageText("在本机记录所有账号的操作和通话性能，保留最近 24 小时。账号标识、消息、音频和密钥不会写入日志。").foregroundStyle(ChirpTheme.secondary)
            }
            Section {
                #if os(macOS)
                ViewThatFits(in: .horizontal) {
                    HStack(spacing: 12) { actions }.fixedSize()
                    VStack(alignment: .leading, spacing: 10) { actions }
                }
                .containerValue(\.macFormRole, .plain)
                #else
                actions
                #endif
                if busy { ProgressView("正在处理，请稍候…") }
                if let status {
                    MessageLabel(status.text, systemImage: status.failed ? "exclamationmark.circle" : "checkmark.circle")
                        .foregroundStyle(status.failed ? ChirpTheme.danger.foreground : ChirpTheme.success.foreground)
                        .accessibilityIdentifier("log-status")
                }
            } footer: {
                MessageText("导出的 .chirplog 文件可手动发送给支持人员。").foregroundStyle(ChirpTheme.secondary)
            }
            .fileExporter(isPresented: $exporting, item: document, contentTypes: [ChirpLogExport.contentType],
                          defaultFilename: document?.filename, onCompletion: finishExport) {
                document = nil
                ClientLog.shared.record(.settings, "exportLogs", outcome: .cancelled)
            }
        }
        .disabled(busy)
    }

    @ViewBuilder private var actions: some View {
        Button(action: prepareExport) {
            MessageLabel("导出日志", systemImage: "square.and.arrow.up")
                #if os(iOS)
                .labelStyle(PhoneSectionIcon(text: ChirpTheme.link))
                #endif
        }
            .controlSize(.large)
            #if os(macOS)
            .macSecondaryAction()
            #endif
            .accessibilityIdentifier("export-client-log")
        Button(role: .destructive) { confirmingClear = true } label: {
            MessageLabel("清除日志", systemImage: "trash")
                #if os(iOS)
                .phoneDestructiveLabel()
                #endif
        }
        #if os(macOS)
        .macDestructiveAction()
        #endif
        .accessibilityIdentifier("clear-client-log")
        .chirpConfirmation("清除本机记录的全部日志？", isPresented: $confirmingClear) {
            Button("清除日志", role: .destructive, action: clear)
            Button("取消", role: .cancel) {}
        } message: {
            Text("本机所有账号的日志都会被删除，已导出的文件会保留。")
        }
    }

    private func finishExport(_ result: Result<URL, Error>) {
        document = nil
        switch result {
        case .success:
            ClientLog.shared.record(.settings, "exportLogs", outcome: .succeeded)
            status = ("日志已导出", false)
        case .failure:
            ClientLog.shared.record(.settings, "exportLogs", outcome: .failed)
            status = ("日志导出失败，请重试。", true)
        }
    }

    private func prepareExport() {
        busy = true; status = nil
        Task {
            defer { busy = false }
            do {
                document = ChirpLogExport(data: try await ClientLog.shared.export())
                exporting = true
            } catch ChirpLogError.empty { status = ("暂无可导出的日志", true) }
            catch { status = ("日志导出失败，请重试。", true) }
        }
    }

    private func clear() {
        busy = true; status = nil
        Task {
            defer { busy = false }
            do { try await ClientLog.shared.clear(); document = nil; status = ("本机日志已清除", false) }
            catch { status = ("日志清除失败，请重试。", true) }
        }
    }
}
