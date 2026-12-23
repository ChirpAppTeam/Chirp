#if os(macOS)
import SwiftUI

/// Freeze the target when the sheet opens. Changes to the live selection
/// must never redirect a confirmation to a different account or tunnel.
struct MacAccountDeletion: Identifiable {
    let id = UUID()
    let name: String
    let own: TrustedDevice
    let api: APIClient
}

struct MacAccountDeletionSheet: View {
    let name: String
    let server: String
    let account: String
    let submit: @MainActor () async throws -> Void

    @Environment(\.dismiss) private var dismiss
    @Environment(\.locale) private var locale
    @State private var acknowledged = false
    @State private var submitting = false
    @State private var failure: ClientFailure?

    var body: some View {
        VStack(spacing: 0) {
            ViewThatFits(in: .vertical) {
                review.fixedSize(horizontal: false, vertical: true)
                ScrollView { review }
            }
            HStack(spacing: 12) {
                if submitting { ProgressView().controlSize(.small) }
                Button("取消", role: .cancel) { dismiss() }
                    .keyboardShortcut(.cancelAction).disabled(submitting)
                Button("永久删除账号", role: .destructive, action: confirm)
                    .macAction(.danger)
                    .disabled(!acknowledged || submitting)
                    .accessibilityIdentifier("confirm-delete-account")
            }
            .macSheetFooter()
        }
        .foregroundStyle(ChirpTheme.ink)
        .frame(width: 470)
        .frame(maxHeight: 560)
        .presentationSizing(.fitted)
        .interactiveDismissDisabled(submitting)
    }

    private var review: some View {
        VStack(alignment: .leading, spacing: 16) {
            HStack(spacing: 16) {
                GullArtwork(pose: .deleteAccount, size: 80)
                VStack(alignment: .leading, spacing: 4) {
                    Text("删除这个账号？")
                        .font(.system(size: 23, weight: .bold, design: .rounded))
                        .accessibilityAddTraits(.isHeader)
                    Text(verbatim: name).font(.headline).lineLimit(2).truncationMode(.middle)
                    Text(verbatim: server).font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                    Text(verbatim: String(account.prefix(12)) + "…" + String(account.suffix(8)))
                        .font(.caption.monospaced()).foregroundStyle(ChirpTheme.secondary)
                        .help(Text(verbatim: account))
                }.privacySensitive()
            }
            Text("站点会删除你的账号、头像、设备登记、申请记录、同步数据和上传的附件。所有设备都会退出，其他站点的账号不受影响。")
                .fixedSize(horizontal: false, vertical: true)
            Text("为防止旧身份被重新使用，站点会保留账号编号、设备编号和公钥的摘要。")
                .font(.callout).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
            HStack(spacing: 12) {
                GullArtwork(pose: .backup, size: 54)
                VStack(alignment: .leading, spacing: 4) {
                    Text("请手动删除离线备份").font(.headline)
                    Text("请自行删除 .chirpkey、密码文件及云盘副本。已另存的文件和他人持有的副本会保留。")
                        .font(.callout).foregroundStyle(ChirpTheme.secondary)
                        .fixedSize(horizontal: false, vertical: true)
                }
            }
            .padding(12).frame(maxWidth: .infinity, alignment: .leading)
            .background(ChirpTheme.warning.background, in: RoundedRectangle(cornerRadius: 14))
            Toggle("我明白，即使有备份也无法恢复这个账号。", isOn: $acknowledged)
                .toggleStyle(.checkbox).disabled(submitting)
                .accessibilityIdentifier("acknowledge-delete-account")
            if let failure {
                Text(verbatim: failure.localized(in: locale))
                    .foregroundStyle(ChirpTheme.danger.foreground)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .lineSpacing(2)
        .padding(24)
        .frame(maxWidth: .infinity, alignment: .leading)
    }

    private func confirm() {
        guard acknowledged, !submitting else { return }
        failure = nil
        submitting = true
        Task {
            defer { submitting = false }
            do {
                try await submit()
                dismiss()
            } catch {
                acknowledged = false
                failure = .capture(error)
            }
        }
    }
}

extension View {
    func accountDeletionFeedback(_ app: ApplicationSession) -> some View {
        let shown = Binding(get: { app.accountDeletionNotice != nil }, set: {
            if !$0 { app.accountDeletionNotice = nil }
        })
        let title: LocalizedStringKey = app.accountDeletionNotice == .uncertain ? "无法确认删除结果" : "账号已删除"
        return alert(title, isPresented: shown, presenting: app.accountDeletionNotice) { _ in
            Button("好", role: .cancel) {}
        } message: { notice in
            switch notice {
            case .deleted:
                Text("这个站点的账号和本机身份已删除。请手动删除 .chirpkey、密码文件及云盘副本。")
            case .localCleanupIncomplete:
                Text("站点账号已删除，但本机清理未完成。请检查本机数据，并手动删除 .chirpkey、密码文件及云盘副本。")
            case .uncertain:
                Text("连接中断或回执异常。本机身份和备份已保留。请先向站点管理员核对账号状态。")
            }
        }
    }
}
#endif
