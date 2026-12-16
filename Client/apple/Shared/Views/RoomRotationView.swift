import SwiftUI

struct RoomRotationPanel: View {
    @ObservedObject var call: CallController

    var body: some View {
        // Read the live session on every tick, including after sleep or leave.
        TimelineView(.periodic(from: .now, by: 1)) { _ in
            RoomRotationDetails(status: call.rotationStatus)
        }
        .privacySensitive()
    }
}

struct RoomRotationDetails: View {
    let status: RoomRotationStatus
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    private var seconds: Int? {
        switch status {
        case .current(_, let seconds): seconds
        case .updating(_, let seconds): seconds
        default: nil
        }
    }

    private var progress: LocalizedMessage? {
        guard case .current(let info, _) = status else { return nil }
        return info.progress
    }

    var body: some View {
        VStack(alignment: .leading, spacing: 0) {
            switch status {
            case .verifying:
                notice("等待核验", symbol: "hourglass",
                       detail: "所有设备完成核验并建立安全连接后，这里会显示换钥明细。")
            case .establishing:
                notice("正在连接", symbol: "key",
                       detail: "正在为当前成员建立安全连接，新密钥尚未启用。")
            case .unavailable:
                notice("暂未同步", symbol: "clock",
                       detail: "暂时无法同步换钥明细。请在通话页查看连接状态。")
            case .current(let info, _), .updating(let info, _):
                // Both states share one SwiftUI subtree. Never replace the
                // timeline with a short notice between two permit samples.
                banner("本机当前密钥", symbol: "key.fill", title: "第 \(info.number) 轮",
                       style: .largeTitle, previous: seconds == nil)
                    .contentTransition(.opacity)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: seconds == nil)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: info.number)
                RotationTimeline(info: info, seconds: seconds, progress: progress)
                    .padding(20)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: info.rotating)
                    .animation(reduceMotion ? nil : .easeInOut(duration: 0.24), value: info.number)
            }
            coverage
        }
        .foregroundStyle(ChirpTheme.ink)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(ChirpTheme.surface, in: Rectangle())
        .fixedSize(horizontal: false, vertical: true)
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("room-rotation-details")
    }

    private func banner(_ label: LocalizedMessage, symbol: String, title: LocalizedMessage,
                        style: Font.TextStyle, previous: Bool = false) -> some View {
        HStack(spacing: 0) {
            VStack(alignment: .leading, spacing: 7) {
                ZStack(alignment: .leading) {
                    MessageLabel(label, systemImage: symbol)
                        .opacity(previous ? 0 : 1).accessibilityHidden(previous)
                    if previous { MessageLabel("上次确认的密钥", systemImage: symbol) }
                }
                .font(.subheadline.weight(.medium)).foregroundStyle(ChirpTheme.selectedForeground)
                MessageText(title)
                    .font(.system(style, design: .rounded, weight: .bold))
                    .monospacedDigit()
                    .contentTransition(.numericText())
            }
            .padding(.leading, 20).padding(.vertical, 20)
            .frame(maxWidth: .infinity, alignment: .leading)
            Color.clear.frame(maxWidth: .infinity)
        }
        .background { TidePanorama(placement: .rotation) }
        .background(ChirpTheme.hero, in: Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityAddTraits(.isHeader)
    }

    private func notice(_ title: LocalizedMessage, symbol: String, detail: LocalizedMessage) -> some View {
        VStack(alignment: .leading, spacing: 0) {
            banner("加密与换钥", symbol: symbol, title: title, style: .title2)
            MessageText(detail).font(.callout).foregroundStyle(ChirpTheme.secondary)
                .padding(20)
        }
    }

    private var coverage: some View {
        HStack(spacing: 12) {
            Image(systemName: "lock.shield")
                .font(.title2).foregroundStyle(ChirpTheme.accent)
                .frame(width: 36).accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 4) {
                HStack(alignment: .firstTextBaseline, spacing: 0) {
                    Text("端到端加密范围").font(.subheadline.weight(.semibold))
                    Spacer(minLength: 8)
                    Text(verbatim: "Chirp V6 · MLS")
                        .font(.caption.weight(.medium)).foregroundStyle(ChirpTheme.secondary)
                }
                Text("语音、文字和附件内容").font(.footnote).foregroundStyle(ChirpTheme.secondary)
                Text("语音通过组内认证。发言提示不能单独证明说话人的身份。").font(.footnote).foregroundStyle(ChirpTheme.secondary)
                    .fixedSize(horizontal: false, vertical: true)
            }
        }
        .padding(.horizontal, 20).padding(.vertical, 15)
        .frame(maxWidth: .infinity, alignment: .leading)
        .background(ChirpTheme.roomDetailCanvas, in: Rectangle())
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("room-encryption-coverage")
    }
}

private struct RotationTimeline: View {
    let info: RoomRotation
    let seconds: Int?
    let progress: LocalizedMessage?
    @Environment(\.accessibilityReduceMotion) private var reduceMotion

    var body: some View {
        VStack(spacing: 0) {
            event(symbol: "arrow.triangle.2.circlepath", upcoming: true) {
                next
                if info.rotating { reports }
            }
            if info.number > 1 {
                event(symbol: "key") {
                    history("上次换钥", detail: info.reason.title, date: info.switched)
                        .accessibilityIdentifier("room-last-rotation")
                }
            }
            event(symbol: "link", last: true) {
                history("建立安全连接", detail: info.number == 1 ? info.reason.title : "成员变化后重新计轮",
                        date: info.established)
            }
        }
    }

    private func event(symbol: String, upcoming: Bool = false, last: Bool = false,
                       @ViewBuilder content: () -> some View) -> some View {
        HStack(alignment: .top, spacing: 12) {
            Image(systemName: symbol)
                .font(.body.weight(.medium))
                .foregroundStyle(upcoming ? ChirpTheme.accent : ChirpTheme.icon)
                .frame(width: 36, height: 36)
                .background(upcoming ? ChirpTheme.accentSubtle : ChirpTheme.surfaceSubtle, in: Circle())
                .overlay {
                    if upcoming {
                        Circle().trim(from: 0, to: CGFloat(seconds ?? 0) / CGFloat(info.intervalSeconds))
                            .stroke(ChirpTheme.accent, style: StrokeStyle(lineWidth: 2.5, lineCap: .round))
                            .rotationEffect(.degrees(-90))
                            .animation(reduceMotion ? nil : .easeInOut(duration: 0.3), value: seconds)
                    }
                }
                .accessibilityHidden(true)
            VStack(alignment: .leading, spacing: 14, content: content)
                .frame(maxWidth: .infinity, alignment: .leading)
                .padding(.bottom, last ? 0 : 22)
        }
        .background(alignment: .topLeading) {
            if !last {
                Rectangle().fill(ChirpTheme.separator)
                    .frame(width: 1).padding(.leading, 17.5).padding(.top, 41).padding(.bottom, 5)
            }
        }
    }

    private var next: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) {
                schedule.fixedSize()
                Spacer(minLength: 0)
                estimate.fixedSize()
            }
            VStack(alignment: .leading, spacing: 6) {
                schedule
                estimate
            }
        }
        .accessibilityElement(children: .combine)
        .accessibilityIdentifier("room-next-rotation")
    }

    private var schedule: some View {
        VStack(alignment: .leading, spacing: 4) {
            Text("下次换钥").font(.headline)
            MessageText("服务器计划每 \(String(info.intervalSeconds)) 秒一次")
                .font(.footnote).foregroundStyle(ChirpTheme.secondary)
        }
    }

    private var estimate: some View {
        // Reserve both widths so the last tick can't flip ViewThatFits
        // between a row and a column.
        let countdownFont = Font.system(.title3, design: .rounded, weight: .semibold)
        return ZStack(alignment: .trailing) {
            MessageText("约 \(String(info.intervalSeconds)) 秒后").font(countdownFont).hidden()
            Text("等待切换").font(.headline).hidden()
            Text("正在换钥").font(.headline).hidden()
            if let seconds, seconds > 0 {
                MessageText("约 \(String(seconds)) 秒后").font(countdownFont)
                    .contentTransition(.numericText(countsDown: true))
            } else {
                MessageText(seconds == nil ? "正在换钥" : "等待切换").font(.headline)
            }
        }
        .animation(reduceMotion ? nil : .easeInOut(duration: 0.2), value: seconds)
        .monospacedDigit().foregroundStyle(ChirpTheme.accent)
    }

    private var reports: some View {
        // A change of verification phase can precede the next sample. Keep
        // both rows in place without claiming any stale ready/accepted counts.
        VStack(alignment: .leading, spacing: 10) {
            ZStack(alignment: .leading) {
                if let detail = info.progress { MessageText(detail).hidden() }
                MessageText(progress ?? "正在同步换钥进度")
            }
            .font(.subheadline.weight(.semibold))
            Grid(alignment: .leading, horizontalSpacing: 8, verticalSpacing: 10) {
                report("就绪报告", count: progress == nil ? nil : info.ready)
                report("密钥确认", count: progress == nil ? nil : info.accepted)
            }
            Text("仅统计服务器收到的报告，设备可能尚未切换。")
                .font(.caption).foregroundStyle(ChirpTheme.secondary)
        }
        .accessibilityElement(children: .contain)
        .accessibilityIdentifier("room-rotation-progress")
    }

    private func report(_ title: LocalizedMessage, count number: Int?) -> some View {
        GridRow {
            MessageText(title).foregroundStyle(ChirpTheme.secondary)
                .fixedSize(horizontal: false, vertical: true)
                .layoutPriority(1)
                .accessibilityHidden(true)
            HStack(spacing: info.targetCount > 5 ? 2 : 4) {
                ForEach(0..<info.targetCount, id: \.self) { index in
                    Capsule().fill(index < (number ?? 0) ? ChirpTheme.accent : ChirpTheme.separator)
                        .frame(height: 6)
                }
            }
            .accessibilityHidden(true)
            ZStack(alignment: .trailing) {
                Text(verbatim: "\(info.targetCount) / \(info.targetCount)").hidden()
                if let number {
                    Text(verbatim: "\(number) / \(info.targetCount)")
                        .messageAccessibilityLabel(title)
                        .messageAccessibilityValue("已提交 \(number) 台，共 \(String(info.targetCount)) 台设备")
                } else {
                    Text(verbatim: "—").accessibilityHidden(true)
                }
            }
            .monospacedDigit().fixedSize()
            .gridColumnAlignment(.trailing)
        }
        .font(.subheadline)
    }

    private func history(_ title: LocalizedMessage, detail: LocalizedMessage, date: Date) -> some View {
        let heading = MessageText(title).font(.body.weight(.medium))
        let subtitle = MessageText(detail).font(.footnote).foregroundStyle(ChirpTheme.secondary)
        return ViewThatFits(in: .horizontal) {
            HStack(alignment: .top, spacing: 8) {
                VStack(alignment: .leading, spacing: 4) {
                    heading.fixedSize()
                    // Let the note wrap before moving the timestamp to a new row.
                    subtitle.frame(idealWidth: 0, maxWidth: .infinity, alignment: .leading)
                }
                VStack(alignment: .trailing, spacing: 4) {
                    Text(date, format: .dateTime.hour().minute().second())
                        .font(.system(.body, design: .rounded, weight: .medium))
                    Text(date, format: .dateTime.year().month(.twoDigits).day(.twoDigits))
                        .font(.footnote).foregroundStyle(ChirpTheme.secondary)
                }.fixedSize()
            }
            VStack(alignment: .leading, spacing: 4) {
                heading
                subtitle
                Text(date, format: .dateTime.year().month().day().hour().minute().second()).font(.callout)
            }
        }
        .monospacedDigit()
        .accessibilityElement(children: .combine)
    }
}

#if os(macOS)
struct MacRotationPopover: View {
    let call: CallController
    @Environment(\.accessibilityReduceMotion) private var reduceMotion
    @State private var height: CGFloat?

    var body: some View {
        ScrollView {
            RoomRotationPanel(call: call)
                .onGeometryChange(for: CGFloat.self) { ceil($0.size.height) } action: { next in
                    withAnimation(height == nil || reduceMotion ? nil : .easeInOut(duration: 0.24)) { height = next }
                }
        }
        .scrollBounceBehavior(.basedOnSize)
        .frame(width: 384, height: min(height ?? 340, 540))
        .background(ChirpTheme.surface)
    }
}
#endif
