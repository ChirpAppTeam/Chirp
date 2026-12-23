import Foundation

/// Load the same files distributed with the app. Keep the package notices in
/// their original resource bundles so the reader and shipped copies agree.
enum LicenseNotices: String, CaseIterable, Sendable {
    case core = "ThirdPartyNotices"
    case media = "MediaNotices"
    case audio = "RNNoise-LICENSE"
    case swift = "SwiftNotices"

    var title: String {
        switch self {
        case .core: "ChirpMLS · Rust"
        case .media: "LiveKit · WebRTC"
        case .audio: "RNNoise"
        case .swift: "SwiftNIO · Swift"
        }
    }

    var url: URL? {
        let package: String? = switch self {
        case .core: "ChirpMLS_ChirpMLS"
        case .audio: "ChirpAudio_ChirpAudio"
        case .media, .swift: nil
        }
        let bundle: Bundle?
        if let package {
            bundle = Bundle.main.url(forResource: package, withExtension: "bundle").flatMap(Bundle.init(url:))
        } else {
            bundle = AppLocalization.resourceBundle
        }
        return bundle?.url(forResource: rawValue, withExtension: "txt")
    }

    /// Prefer whole lines and never cut a grapheme or drop text. Large Rust
    /// notices should not need a single text layout for the entire document.
    static func pages(_ text: String, size: Int = 3200) -> [String] {
        var start = text.startIndex
        var result = [String]()
        while start < text.endIndex {
            guard let end = text.index(start, offsetBy: max(1, size), limitedBy: text.endIndex), end < text.endIndex else {
                result.append(String(text[start...]))
                break
            }
            let middle = text.index(start, offsetBy: max(1, size) / 2)
            let line = text[middle..<end].lastIndex(where: \.isNewline)
            let next = line.map { text.index(after: $0) } ?? end
            result.append(String(text[start..<next]))
            start = next
        }
        return result
    }
}
