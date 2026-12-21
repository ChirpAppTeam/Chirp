package cn.youzifeile.chirp.data

import java.security.MessageDigest
import java.security.SecureRandom
import java.text.BreakIterator
import java.time.LocalDate
import java.util.Locale

internal const val GENERATED_PASSWORD_LENGTH = 20
// Matches Windows RegistrationBackup.cs: unambiguous ASCII letters and digits (55 symbols).
internal const val GENERATED_PASSWORD_ALPHABET =
    "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789"

private val recoveryPasswordRandom = SecureRandom()

internal fun generateRecoveryPassword(): ByteArray {
    val alphabet = GENERATED_PASSWORD_ALPHABET
    val out = ByteArray(GENERATED_PASSWORD_LENGTH)
    for (i in out.indices) {
        out[i] = alphabet[recoveryPasswordRandom.nextInt(alphabet.length)].code.toByte()
    }
    return out
}

internal fun isGeneratedPasswordBytes(bytes: ByteArray): Boolean {
    if (bytes.size != GENERATED_PASSWORD_LENGTH) return false
    for (b in bytes) {
        val code = b.toInt() and 0xFF
        if (code !in 0x20..0x7E || code.toChar() !in GENERATED_PASSWORD_ALPHABET) return false
    }
    return true
}

/** Keep the suggested document name portable, including on FAT-backed providers.
 * Limit the nickname by UTF-8 bytes without splitting a displayed character. */
private fun recoveryFileStem(nickname: String, date: LocalDate): String {
    val cleaned = buildString {
        for (c in nickname) append(if (c in "/\\:*?\"<>|" || c.isISOControl() || c.bidiControl() ||
            c in "\u2028\u2029") '_' else c)
    }.trim { it.isWhitespace() || it == '.' }
    val boundaries = BreakIterator.getCharacterInstance(Locale.ROOT).apply { setText(cleaned) }
    var end = boundaries.first()
    var left = 220
    while (left > 0) {
        val next = boundaries.next()
        if (next == BreakIterator.DONE) break
        val bytes = cleaned.substring(end, next).utf8Length(left)
        if (bytes < 0) break
        left -= bytes
        end = next
    }
    val stem = cleaned.take(end).ifEmpty { "Chirp" }
    return "${stem}_Android_$date"
}

internal fun recoveryFilename(nickname: String, date: LocalDate = LocalDate.now()): String =
    "${recoveryFileStem(nickname, date)}.chirpkey"

internal fun recoveryPasswordFilename(nickname: String, date: LocalDate = LocalDate.now()): String =
    "${recoveryFileStem(nickname, date)}.txt"

internal data class Receipt(
    val id: String, val account: String, val name: String, val fingerprint: String,
    val kind: String, val state: String,
) {
    fun matches(form: ApplicationRecord, device: DeviceRef): Boolean =
        id == form.id && kind == form.kind && account == device.account && fingerprint == device.fingerprint &&
            (form.name == null || name == form.name)

    fun matches(form: ApplicationRecord, slot: IdentitySlot): Boolean =
        id == form.id && kind == form.kind && account == slot.account && fingerprint == slot.fingerprint &&
            (form.correcting || form.name == null || name == form.name)

    companion object {
        fun parse(body: Any?): Receipt = body.obj().run {
            Receipt(id("request"), bin("account", 32).hex(), text("name"), text("fingerprint"),
                text("kind"), text("state")).also {
                verify(digestPattern.matches(it.fingerprint) && it.kind in setOf("register", "recover") &&
                    it.state in setOf("approved", "pending", "rejected"))
            }
        }
    }
}

/** Check an application's receipt on the server using only authenticated local slot metadata. */
internal suspend fun Gateway.checkApplication(slot: IdentitySlot): Receipt {
    val app = slot.application ?: invalid()
    verify(slot.pending, "IDENTITY_CHANGED")
    val body = try {
        post("/request", fields("request" to app.id))
    } catch (e: ChirpException) {
        if (e.status == 404 && e.code == "NOT_FOUND") invalid("APPLICATION_NOT_RECEIVED")
        throw e
    }
    return Receipt.parse(body).also { verify(it.matches(app, slot), "IDENTITY_CHANGED") }
}

internal suspend fun Gateway.application(device: LocalDevice, submit: Boolean): Receipt {
    val app = device.application ?: invalid()
    verify(!app.correcting, "INVALID_NAME")
    val body = if (submit) {
        val payload = fields("request" to app.id, "account" to device.account.unhex(),
            "root" to device.bundle.root.unhex(2592), "cert" to device.bundle.chain.last()).toMutableMap()
        app.name?.let { payload["name"] = it }
        post(if (app.registering) "/register" else "/recover", payload)
    } else try {
        post("/request", fields("request" to app.id))
    } catch (e: ChirpException) {
        if (e.status == 404 && e.code == "NOT_FOUND") invalid("APPLICATION_NOT_RECEIVED")
        throw e
    }
    return Receipt.parse(body).also { verify(it.matches(app, device.ref), "IDENTITY_CHANGED") }
}

internal class Login(val name: String, val admin: Boolean, val continuity: ByteArray)
internal sealed interface LoginMode {
    data object Manual : LoginMode
    data class Resume(val previous: ByteArray) : LoginMode
    data object OnlyIfIdle : LoginMode
}

// The user has just unlocked this device. Only an expired marker from /login permits
// another challenge, and the second attempt must still find the account unclaimed.
internal suspend fun resumeAfterUnlock(previous: ByteArray?, attempt: suspend (LoginMode) -> Login): Login {
    if (previous != null) {
        try { return attempt(LoginMode.Resume(previous)) }
        catch (e: ChirpException) { if (e.code != "REUNLOCK_IDLE") throw e }
    }
    return attempt(LoginMode.OnlyIfIdle)
}

internal class ConditionalLoginDenied : ChirpException("DENIED", 403)

internal data class CurrentIdentity(val name: String, val admin: Boolean)

/** Initial login and wake probes must validate exactly the same device and profile fields. */
internal suspend fun Gateway.currentIdentity(expected: DeviceRef): CurrentIdentity = post("/me").obj().run {
    verify(bin("account", 32).hex() == expected.account && bin("device", 32).hex() == expected.id,
        "IDENTITY_CHANGED")
    CurrentIdentity(text("name").also { verify(validName(it)) }, flag("is_admin"))
}

private suspend fun Gateway.submitLogin(mode: LoginMode, mac: ByteArray): ByteArray {
    val payload = fields("mac" to mac.bytes(48)).toMutableMap()
    when (mode) {
        LoginMode.Manual -> Unit
        is LoginMode.Resume -> payload["previous"] = mode.previous.bytes(32)
        LoginMode.OnlyIfIdle -> payload["only_if_idle"] = true
    }
    // Only the conditional /login response can authorize an idle-only retry.
    // The same code during discovery, challenge, /me or status cannot.
    val reply = try { post("/login", payload) }
    catch (e: ChirpException) {
        if (mode is LoginMode.Resume && e.status == 409 && e.code == "LOGIN_EXPIRED") invalid("REUNLOCK_IDLE")
        if (mode != LoginMode.Manual && e.status == 403 && e.code == "DENIED") throw ConditionalLoginDenied()
        throw e
    }
    return reply.obj().bin("continuity")
}

internal suspend fun Gateway.completeLogin(expected: DeviceRef, mode: LoginMode, mac: ByteArray): Login {
    val marker = mac.using { submitLogin(mode, it) }
    return try {
        verify(marker.size == 32)
        verify(mode !is LoginMode.Resume || MessageDigest.isEqual(marker, mode.previous), "IDENTITY_CHANGED")
        val me = currentIdentity(expected)
        Login(me.name, me.admin, marker)
    } catch (e: Throwable) { marker.fill(0); throw e }
}

internal suspend fun Gateway.login(device: LocalDevice, mode: LoginMode = LoginMode.Manual,
                                   clockCheck: () -> Unit, receipt: (Receipt) -> Unit = {}): Login {
    fun proof(challenge: Any?): ByteArray {
        clockCheck()
        return device.keys.login().using { core.call(Op.LOGIN, device.bundle.wire, it, challenge.bytes(1568)).bytes(48) }
    }
    clockCheck()
    val pending = device.application
    if (pending != null) {
        verify(mode == LoginMode.Manual)
        val response = application(device, submit = false)
        receipt(response)
        if (response.state != "approved") invalid(if (response.state == "pending") "APPLICATION_PENDING" else "APPLICATION_REJECTED")
        if (pending.registering) {
            clockCheck()
            val activation = request("/activate/challenge", Cbor.encode(device.ids))
            // Lost activation replies are recovered only by an independent login and signed status.
            if (activation.status == 200) proof(activation.body).using {
                post("/activate", fields("mac" to it, "backup_confirmed" to true))
            } else if (activation.status != 403) activation.checked()
        }
    }
    clockCheck()
    return completeLogin(device.ref, mode, proof(post("/login/challenge", device.ids)))
}
