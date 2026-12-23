import ChirpMLS
import Foundation

extension APIClient {
    #if os(macOS)
    // The server chooses the account from this tunnel. Never send an ID
    // supplied by the UI, and never reuse a normal sign-in challenge.
    func accountDeletionChallenge() async throws -> Data {
        let (status, reply) = try await request("/account/delete/challenge")
        if status == 404 { throw ClientFailure(.accountDeletionUnavailable) }
        guard status == 200 else { throw failure(status, reply) }
        return try reply.blob
    }

    func submitAccountDeletion(mac: Data) async throws {
        try Task.checkCancellation()
        let result: (Int, CBOR)
        do {
            result = try await request("/account/delete", .map(["mac": .bytes(mac)]), deadline: .now + .seconds(25))
        } catch {
            // The transaction might have committed before the connection ended.
            throw ClientFailure(.accountDeletionUncertain)
        }
        switch result {
        case (200, .null): return
        case (409, .text("LAST_ADMIN")): throw ClientFailure(.lastAdministrator)
        case (404, _): throw ClientFailure(.accountDeletionUnavailable)
        case (400..<500, _): throw failure(result.0, result.1)
        default: throw ClientFailure(.accountDeletionUncertain)
        }
    }
    #endif

    enum LoginMode {
        case signIn
        case resume(Data)
        case onlyIfIdle
    }

    // Only this response to a conditional login permits trying an idle-only
    // login. A similar error from discovery, /me or a status read must not.
    struct ForgottenLogin: ClientFailureProviding {
        let clientFailure = ClientFailure(.loginExpired, httpStatus: 409)
    }

    func authenticate(_ local: LocalDevice) async throws -> (name: String, admin: Bool) {
        try await finishLogin(local, challenge: loginChallenge(local))
    }

    // An approval or rejection can commit before a lost response is retried.
    func checkReceipt(_ receipt: CBOR, for local: LocalDevice) throws -> Enrollment.Receipt {
        try checkReceipt(receipt, for: LoginIdentity(local, core: native, pending: true))
    }

    private func checkReceipt(_ receipt: CBOR, for identity: LoginIdentity) throws -> Enrollment.Receipt {
        let fingerprint = identity.pin.fingerprint.hexString
        guard case .map(let fields) = receipt, fields.count == 6,
              identity.pending, let id = identity.request, try receipt.field("request").string == id,
              let name = try fields["name"]?.string, NicknameInput.value(name) == name,
              identity.name.map({ $0 == name }) ?? true,
              try receipt.field("account").blob == identity.pin.account,
              try receipt.field("kind").string == (identity.registering ? "register" : "recover"),
              try receipt.field("fingerprint").string == fingerprint,
              let state = try Enrollment.Receipt.State(rawValue: receipt.field("state").string)
        else { throw MLSError.rejected }
        return Enrollment.Receipt(id: id, fingerprint: fingerprint, state: state)
    }

    func applicationStatus(_ identity: LoginIdentity) async throws -> Enrollment.Receipt {
        guard identity.pending, let id = identity.request else { throw ClientFailure(.loginIncomplete) }
        let response: CBOR
        do { response = try await post("/request", ["request": .text(id)]) }
        catch let error as ClientFailure where error == ClientFailure(.notFound, httpStatus: 404) {
            // A later 404 from activation or login says nothing about submission.
            throw ClientFailure(.applicationNotReceived)
        }
        return try checkReceipt(response, for: identity)
    }

    func loginChallenge(_ local: LocalDevice, onReceipt: (Enrollment.Receipt) throws -> Void = { _ in }) async throws -> Data {
        try await networkClock.verify()
        let cert = try native.verify(local.bundle)
        let ids: [String: CBOR] = ["account": .bytes(local.bundle.account), "device": .bytes(cert.id)]
        if local.pendingRequest != nil {
            let receipt = try await applicationStatus(LoginIdentity(local, core: native, pending: true))
            try onReceipt(receipt)
            if receipt.rejected { throw ClientFailure(.registrationRejected) }
            guard receipt.approved else { throw ClientFailure(.registrationPending) }
        }
        if local.activating {
            // A previous activation might have committed before the reply was lost.
            // Only an independently successful fresh login may recover that state.
            try networkClock.requireReady()
            let (code, challenge) = try await request("/activate/challenge", .map(ids))
            if code == 200 {
                try networkClock.requireReady()
                let mac = try native.loginMAC(bundle: local.bundle, keys: local.keys, challenge: challenge.blob)
                try await post("/activate", ["mac": .bytes(mac), "backup_confirmed": .bool(true)])
            } else if code != 403 { throw failure(code, challenge) }
        }
        try networkClock.requireReady()
        return try await post("/login/challenge", ids).blob
    }

    func finishLogin(_ local: LocalDevice, challenge: Data, mode: LoginMode = .signIn) async throws -> (name: String, admin: Bool) {
        try networkClock.requireReady()
        let mac = try native.loginMAC(bundle: local.bundle, keys: local.keys, challenge: challenge)
        var fields: [String: CBOR] = ["mac": .bytes(mac)]
        switch mode {
        case .signIn: break
        case .resume(let previous): fields["previous"] = .bytes(previous)
        case .onlyIfIdle: fields["only_if_idle"] = .bool(true)
        }
        let reply: CBOR
        do { reply = try await post("/login", fields) }
        catch let error as ClientFailure {
            guard case .resume = mode, error == ForgottenLogin().clientFailure else { throw error }
            throw ForgottenLogin()
        }
        let marker = try reply.field("continuity").blob
        guard marker.count == 32 else { throw MLSError.rejected }
        if case .resume(let previous) = mode, marker != previous { throw MLSError.rejected }
        loginContinuity = marker
        return try await currentIdentity(local)
    }

    func currentIdentity(_ local: LocalDevice) async throws -> (name: String, admin: Bool) {
        let cert = try native.verify(local.bundle)
        let me = try await post("/me")
        guard try me.field("account").blob == local.bundle.account, try me.field("device").blob == cert.id else { throw MLSError.rejected }
        return try (me.field("name").string, me.field("is_admin").flag)
    }
}
