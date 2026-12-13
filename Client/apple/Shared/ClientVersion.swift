import Foundation

/// Only validated numeric bundle metadata may enter a diagnostic export.
struct ClientVersion: Sendable {
    #if os(iOS)
    static let platform = "iOS"
    #else
    static let platform = "macOS"
    #endif

    let version: String
    let build: Int

    init?(bundle: Bundle = .main) {
        guard let version = bundle.object(forInfoDictionaryKey: "CFBundleShortVersionString") as? String,
              let build = bundle.object(forInfoDictionaryKey: "CFBundleVersion") as? String else { return nil }
        self.init(version: version, build: build)
    }

    init?(version: String, build: String) {
        let pattern = #"^(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})\.(0|[1-9][0-9]{0,5})$"#
        guard version.range(of: pattern, options: .regularExpression) == (version.startIndex..<version.endIndex),
              let number = Int(build), (1...Int(Int32.max)).contains(number), String(number) == build else { return nil }
        self.version = version
        self.build = number
    }
}
