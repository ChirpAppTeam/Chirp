package cn.youzifeile.chirp.data

import android.os.SystemClock
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withTimeout

/** Final step of the loopback fixture. Consumes the issuer's temporary device and signs both devices out. */
internal suspend fun verifyGatewayDevicePairing(
    http: ChirpHttp, clock: NetworkClock, issuer: GatewayIntegrationTest.User, friend: Friend,
) = withTimeout(25_000) {
    val parent = issuer.device.ref
    val site = issuer.api.site
    val pins = Pins(GatewayRecords())
    fun ready() = check(clock.read().ready)
    suspend fun authorize(request: DevicePairing) = DevicePairing.authorize(
        issuer.api, issuer.device, checkNotNull(request.qr), issuer.authority, SystemClock::elapsedRealtime,
    )

    ready()
    http.connect(site, pins.floor(site)).use { api ->
        pins.remember(site, api.generation)
        // Cancel after the QR was scanned but before either person confirms. Reuse both
        // live tunnels immediately so reconnecting cannot hide an occupied exchange.
        val cancelled = DevicePairing.request(api, SystemClock::elapsedRealtime) { check(it.root == parent.root) }.use { request ->
            authorize(request).use { approval ->
                check(approval.session == request.session)
                request.cancel()
                request.session to checkNotNull(request.newId)
            }
        }
        DevicePairing.request(api, SystemClock::elapsedRealtime) { check(it.root == parent.root) }.use { request ->
            check(request.session != cancelled.first && request.newId != cancelled.second)
            authorize(request).use { approval ->
                withIssuedDevice(issuer, request, approval, pins, ::ready) { child ->
                    val devices = issuer.api.devices(parent.account)
                    check(devices.size == 2)
                    devices.requireOwnDevice(parent)
                    devices.requireOwnDevice(child.ref)
                    val busy = runCatching { api.login(child, LoginMode.OnlyIfIdle, clockCheck = ::ready) }.exceptionOrNull()
                    check(busy is ChirpException && busy.status == 403 && busy.code == "DENIED")
                    check(issuer.api.currentIdentity(parent).name == issuer.name)
                    issuer.api.post("/logout")
                    verifyPairedLogin(api, child, pins, ::ready, issuer.name, friend)
                }
            }
        }
    }
}

private suspend fun withIssuedDevice(
    issuer: GatewayIntegrationTest.User, request: DevicePairing, approval: DevicePairing,
    pins: Pins, ready: () -> Unit, run: suspend (LocalDevice) -> Unit,
) = coroutineScope {
    check(approval.session == request.session)
    val comparing = async { approval.compare() }
    val code = request.compare()
    val parent = issuer.device.ref
    check(comparing.await() == code && request.peer == parent)
    val history = pins.history(issuer.api.site, parent.account)
    val attempt = PairingAttempt.checked(parent, checkNotNull(request.newId), history)
    var fingerprint: String? = null
    val issuing = async {
        approval.confirm(code, beforeTag = { ready() },
            // This synthetic device is already in memory. The production issuer closes it.
            unlockIssuer = { ready(); issuer.device },
            rememberIssued = { check(fingerprint == null); fingerprint = it },
            checkIssuer = ready)
    }
    val received = request.confirm(code, beforeTag = { ready() },
        unlockIssuer = { error("Candidate cannot issue") },
        rememberIssued = { error("Candidate cannot record issuance") })
    check(received is SasResult.Paired)
    received.child.use { child ->
        check(issuing.await() === SasResult.Issued)
        check(child.account == attempt.account && child.id == attempt.device)
        check(child.ref.fingerprint == fingerprint && child.application == null)
        // Exercise the child after the ephemeral SAS context and original candidate keys are gone.
        request.close()
        run(child)
    }
}

private suspend fun verifyPairedLogin(
    api: Gateway, child: LocalDevice, pins: Pins, ready: () -> Unit, name: String, friend: Friend,
) {
    val login = api.login(child, clockCheck = ready)
    val session = ActiveAccount(api, child, login, pins, SystemClock::elapsedRealtime) { _, _ ->
        error("Unexpected denial in the local fixture")
    }
    try {
        check(session.load().ref == child.ref)
        val signed = session.snapshot()
        check(!signed.admin && signed.me.name == name && signed.lobby.rooms.any { it.id == "friends" })
        // Only the sync key delivered to the new device can open the shared trust store.
        val known = checkNotNull(signed.friends.known(friend.ref))
        check(known.label == friend.label && signed.trusted(known))
        api.post("/logout")
    } finally {
        session.retire(retainDevice = false)
    }
}
