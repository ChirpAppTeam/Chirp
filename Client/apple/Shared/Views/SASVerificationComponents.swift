import SwiftUI

struct SASDecimalGroups: View {
    let decimals: [String]
    @ScaledMetric(relativeTo: .title) private var digitSize: CGFloat = 28

    var body: some View {
        ViewThatFits(in: .horizontal) {
            HStack(spacing: 8) { groups(inRow: true) }
            VStack(spacing: 12) { groups(inRow: false) }
        }
        .environment(\.layoutDirection, .leftToRight)
        .accessibilityIdentifier("sas-decimal-groups")
    }

    private func groups(inRow: Bool) -> some View {
        ForEach(Array(decimals.enumerated()), id: \.offset) { index, value in
            VStack(spacing: 6) {
                MessageText("第 \(index + 1) 组").font(.caption).foregroundStyle(ChirpTheme.secondary)
                Text(verbatim: value).font(.system(size: digitSize, weight: .semibold, design: .monospaced))
                    .foregroundStyle(ChirpTheme.accent).textSelection(.enabled)
                    .lineLimit(1).minimumScaleFactor(0.65)
                    // Stack the groups before reducing the size of a security code.
                    .fixedSize(horizontal: inRow, vertical: true)
            }
            .frame(maxWidth: .infinity)
            .padding(.vertical, 12)
            .padding(.horizontal, 8)
            .background(ChirpTheme.hero, in: .rect(cornerRadius: 14, style: .continuous))
            .overlay {
                RoundedRectangle(cornerRadius: 14, style: .continuous)
                    .strokeBorder(ChirpTheme.separator, lineWidth: 0.75)
                    .allowsHitTesting(false)
            }
            .accessibilityElement(children: .ignore)
            .messageAccessibilityLabel("第 \(index + 1) 组安全码")
            .accessibilityValue(Text(verbatim: value.map(String.init).joined(separator: " ")))
        }
    }
}
