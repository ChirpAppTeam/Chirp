import Foundation

/// The deterministic CBOR subset used by the gateway. COSE objects are opaque
/// byte strings and are always verified by Rust. Text-keyed maps use RFC 8949
/// core deterministic bytewise ordering, also used by Go's CoreDetEncOptions.
public enum CBOR: Equatable, Sendable {
    case uint(UInt64), bytes(Data), text(String), array([CBOR]), map([String: CBOR]), bool(Bool), null

    public var data: Data {
        var output = Data()
        func head(_ major: UInt8, _ n: UInt64) {
            if n < 24 { output.append(major << 5 | UInt8(n)); return }
            let (width, tag): (Int, UInt8) = n <= 255 ? (1, 24) : n <= 65535 ? (2, 25) : n <= UInt32.max ? (4, 26) : (8, 27)
            output.append(major << 5 | tag)
            output.append(n.bigEndianBytes.suffix(width))
        }
        func write(_ v: Self) {
            switch v {
            case .uint(let n): head(0, n)
            case .bytes(let b): head(2, UInt64(b.count)); output.append(b)
            case .text(let s): head(3, UInt64(s.utf8.count)); output.append(contentsOf: s.utf8)
            case .array(let a): head(4, UInt64(a.count)); for item in a { write(item) }
            case .map(let m):
                head(5, UInt64(m.count))
                let pairs = m.map { (Self.text($0.key).data, $0.value) }.sorted { $0.0.lexicographicallyPrecedes($1.0) }
                for (key, value) in pairs { output.append(key); write(value) }
            case .bool(let b): output.append(b ? 0xf5 : 0xf4)
            case .null: output.append(0xf6)
            }
        }
        write(self)
        return output
    }

    public static let limit = 256 * 1024 + 1024
    private enum Parse: Error { case incomplete }
    public static func decode(_ data: Data) throws -> Self {
        guard data.count <= limit, let (value, end) = try first(in: data), end == data.count else { throw MLSError.invalid }
        return value
    }
    /// Returns nil only for a truncated item that can still be completed.
    public static func first(in data: Data) throws -> (Self, Int)? {
        var index = data.startIndex, nodes = 0
        func take(_ n: Int) throws -> Data {
            guard index - data.startIndex <= limit - n else { throw MLSError.invalid }
            guard data.endIndex - index >= n else { throw Parse.incomplete }
            defer { index += n }
            return data[index..<index + n]
        }
        func read(_ depth: Int) throws -> Self {
            nodes += 1
            guard depth <= 16, nodes <= 65536 else { throw MLSError.invalid }
            let first = try take(1).first!, major = first >> 5, info = first & 31
            if major == 7 {
                switch first { case 0xf4: return .bool(false); case 0xf5: return .bool(true); case 0xf6: return .null; default: throw MLSError.invalid }
            }
            guard [0, 2, 3, 4, 5].contains(major), info <= 27 else { throw MLSError.invalid }
            var n = UInt64(info)
            if info >= 24 {
                let width = 1 << (info - 24)
                n = try take(width).reduce(0) { ($0 << 8) | UInt64($1) }
                guard n >= (width == 1 ? 24 : 1 << (width * 4)) else { throw MLSError.invalid }
            }
            if major == 0 { return .uint(n) }
            guard n <= UInt64(limit) else { throw MLSError.invalid }
            let count = Int(n)
            switch major {
            case 2: return .bytes(try take(count))
            case 3:
                guard let s = String(data: try take(count), encoding: .utf8) else { throw MLSError.invalid }
                return .text(s)
            case 4:
                guard count <= 32768 else { throw MLSError.invalid }
                var a = [Self]()
                for _ in 0..<count { a.append(try read(depth + 1)) }
                return .array(a)
            default:
                guard count <= 32 else { throw MLSError.invalid }
                var m = [String: Self](), previous = Data()
                for _ in 0..<count {
                    let start = index
                    guard case .text(let key) = try read(depth + 1), m[key] == nil else { throw MLSError.invalid }
                    let encoded = data[start..<index]
                    guard previous.lexicographicallyPrecedes(encoded) else { throw MLSError.invalid }
                    previous = encoded
                    m[key] = try read(depth + 1)
                }
                return .map(m)
            }
        }
        do { let value = try read(0); return (value, index - data.startIndex) }
        catch Parse.incomplete { return nil }
    }
    public func field(_ key: String) throws -> Self {
        guard case .map(let m) = self, let value = m[key] else { throw MLSError.invalid }
        return value
    }
    public var blob: Data { get throws { guard case .bytes(let b) = self else { throw MLSError.invalid }; return b } }
    public var string: String { get throws { guard case .text(let s) = self else { throw MLSError.invalid }; return s } }
    public var number: UInt64 { get throws { guard case .uint(let n) = self else { throw MLSError.invalid }; return n } }
    public var flag: Bool { get throws { guard case .bool(let b) = self else { throw MLSError.invalid }; return b } }
    public var items: [Self] { get throws { guard case .array(let a) = self else { throw MLSError.invalid }; return a } }
}
