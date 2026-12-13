import SwiftUI

struct NetworkClockNotice: View {
    let clock: NetworkClock
    @Environment(\.locale) private var locale

    var body: some View {
        if clock.status != .ready {
            VStack(alignment: .leading, spacing: 8) {
                MessageLabel(message, systemImage: "clock")
                    .fixedSize(horizontal: false, vertical: true)
                    .accessibilityIdentifier("network-clock-notice")
                if case .outOfSync = clock.status {
                    #if os(macOS)
                    Link(destination: URL(string: "x-apple.systempreferences:com.apple.Date-Time-Settings.extension")!) {
                        Text("打开日期与时间设置").underline()
                    }
                    .chirpPlainHover(padding: 4)
                    #else
                    MessageText("请在「设置 → 通用 → 日期与时间」中开启「自动设置」。")
                        .fixedSize(horizontal: false, vertical: true)
                    #endif
                }
                if clock.status != .checking {
                    Button { Task { await clock.check(manual: true) } } label: {
                        Text("重新校验")
                    }
                    #if os(iOS)
                    .phoneAction(.neutral, expand: true)
                    #else
                    .chirpBorderedButtons()
                    #endif
                    .disabled(!clock.canRetry)
                    .accessibilityIdentifier("retry-network-clock")
                }
            }
            .font(.callout)
            .frame(maxWidth: .infinity, alignment: .leading)
            .padding(14)
            .chirpNotice(clock.status == .checking ? ChirpTheme.info : ChirpTheme.warning)
        }
    }

    private var message: LocalizedMessage {
        switch clock.status {
        case .ready, .checking:
            return "正在核对时间，通过后即可登录或授权设备。"
        case .unavailable:
            return "无法核对网络时间，Chirp 会自动重试。请检查网络是否允许 NTP（UDP 123）。"
        case .outOfSync(let offset):
            let seconds = abs(offset).formatted(.number.precision(.fractionLength(1)).locale(locale))
            let limit = NetworkClock.tolerance.formatted(.number.locale(locale))
            return offset > 0 ? "本机时间比网络时间快约 \(seconds) 秒。请同步系统时间，偏差在 \(limit) 秒以内即可登录或授权设备。"
                : "本机时间比网络时间慢约 \(seconds) 秒。请同步系统时间，偏差在 \(limit) 秒以内即可登录或授权设备。"
        }
    }
}

#Preview("Network time") {
    @Previewable @State var offline = NetworkClock(query: { [] })
    @Previewable @State var ahead = NetworkClock(query: {
        [NetworkTimeSample(utc: Date().addingTimeInterval(-12), received: .now, roundTrip: .zero)]
    })
    VStack(spacing: 16) {
        NetworkClockNotice(clock: offline)
        NetworkClockNotice(clock: ahead)
    }
    .padding()
    .task {
        await offline.check()
        await ahead.check()
    }
}
