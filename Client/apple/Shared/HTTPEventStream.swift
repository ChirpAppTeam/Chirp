import ChirpMLS
import Foundation

/// A DATA frame may contain part of an item, multiple items, or both.
struct HTTPEventStream {
    private var partial = Data()
    mutating func receive(_ fragment: Data, ended: Bool, deliver: (CBOR) throws -> Void) throws {
        var rest = fragment
        while !rest.isEmpty {
            let n = min(rest.count, CBOR.limit - partial.count)
            guard n > 0 else { throw MLSError.invalid }
            partial.append(rest.prefix(n)); rest = rest.dropFirst(n)
            while let (item, end) = try CBOR.first(in: partial) {
                try deliver(item)
                partial.removeFirst(end)
            }
        }
        if ended && !partial.isEmpty { throw MLSError.invalid }
    }
}
