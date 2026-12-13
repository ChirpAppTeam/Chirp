package cn.youzifeile.chirp.data

import java.io.Closeable
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

internal inline fun <T> ByteArray.using(block: (ByteArray) -> T): T =
    try { block(this) } finally { fill(0) }

/** AES.GCM combined representation used by the Apple sync and candidate boxes. */
internal fun aesBox(key: ByteArray, aad: ByteArray, data: ByteArray, open: Boolean): ByteArray {
    verify(key.size == 32 && (!open || data.size >= 28))
    val nonce = if (open) data.copyOfRange(0, 12) else randomBytes(12)
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(if (open) Cipher.DECRYPT_MODE else Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(aad)
    return if (open) cipher.doFinal(data, 12, data.size - 12) else nonce + cipher.doFinal(data)
}

internal data class DeviceRef(val account: String, val root: String, val id: String, val fingerprint: String) {
    init {
        verify(entryIDPattern.matches(account) && entryIDPattern.matches(id) && digestPattern.matches(fingerprint) &&
            root.length == 5184 && root.all { it in "0123456789abcdef" })
    }
    fun code(site: Site) = site.code("verify", "account" to account.unhex().url64(), "device" to id.unhex().url64(),
        "fingerprint" to fingerprint.unhex(48).url64())
}

internal class DeviceBundle(val account: String, val root: String, val chain: List<ByteArray>) {
    init {
        verify(entryIDPattern.matches(account) && root.length == 5184 && chain.size <= 8 && chain.all { it.size in 1..32768 })
    }
    val row get() = listOf(account.unhex(), root.unhex(2592), chain)
    val wire get() = Cbor.encode(row)

    fun verifyWith(core: NativeCore, keys: DeviceKeys? = null): DeviceRef {
        val cert = Cbor.decode(core.call(Op.VERIFY_DEVICE, wire)).array(6)
        verify(cert[0].bytes(32).hex() == account && chain.isNotEmpty() &&
            sha384(chain.last()).contentEquals(cert[5].bytes(48)), "IDENTITY_CHANGED")
        if (keys != null) keys.publicKeys(core).forEachIndexed { i, key ->
            verify(key.contentEquals(cert[i + 2].bytes()), "IDENTITY_CHANGED")
        }
        return DeviceRef(account, root, cert[1].bytes(32).hex(), cert[5].bytes(48).hex())
    }

    fun issue(core: NativeCore, issuer: ByteArray, id: ByteArray, publicKeys: List<ByteArray>): DeviceBundle {
        verify(id.size == 32 && publicKeys.size == 3 && chain.size < 8, "CHAIN_LIMIT")
        val leaf = core.call(Op.ISSUE, wire, issuer, id, *publicKeys.toTypedArray())
        return DeviceBundle(account, root, chain + listOf(leaf)).also {
            verify(it.verifyWith(core).id == id.hex())
        }
    }

    companion object {
        fun read(value: Any?): DeviceBundle {
            val row = value.array(3)
            return DeviceBundle(row[0].bytes(32).hex(), row[1].bytes(2592).hex(), row[2].array().map { it.bytes() })
        }
    }
}

internal class DeviceKeys(private val raw: ByteArray) : Closeable {
    init {
        if (raw.size != 160) {
            raw.fill(0)
            invalid()
        }
    }
    private var erased = false
    @Synchronized private fun extract(start: Int, end: Int): ByteArray {
        verify(!erased, "IDENTITY_CLOSED")
        return raw.copyOfRange(start, end)
    }
    fun signing() = extract(0, 32)
    fun login() = extract(32, 96)
    fun peer() = extract(96, 160)
    fun copyBytes() = extract(0, raw.size)
    fun copy() = DeviceKeys(copyBytes())
    fun publicKeys(core: NativeCore) = listOf(
        signing().using { core.call(Op.SIGN_PUBLIC, it) },
        login().using { core.call(Op.KEM_PUBLIC, it) },
        peer().using { core.call(Op.KEM_PUBLIC, it) },
    )
    @Synchronized override fun close() { erased = true; raw.fill(0) }
}

internal data class ApplicationRecord(val id: String, val name: String?, val correcting: Boolean = false) {
    init { verify(entryIDPattern.matches(id) && (if (name == null) !correcting else validName(name))) }
    val registering get() = name != null
    val kind get() = if (registering) "register" else "recover"
    fun formRejected(error: ChirpException) =
        registering && error.status == 400 && error.code in setOf("RESERVED_NICKNAME", "INVALID")
    fun renamed(input: String): ApplicationRecord {
        val next = input.trim()
        verify(correcting && registering && next != name && validName(next), "INVALID_NAME")
        return copy(name = next, correcting = false)
    }
}

internal class LocalDevice private constructor(
    val keys: DeviceKeys, val sync: ByteArray, val bundle: DeviceBundle, val ref: DeviceRef,
    var application: ApplicationRecord?,
) : Closeable {
    val account get() = ref.account
    val id get() = ref.id
    val ids get() = fields("account" to account.unhex(), "device" to id.unhex())
    // The mutable form lives in the authenticated outer record. Its immutable request id and
    // purpose are additional authenticated data for the device envelope.
    // A task can close a draft while the vault seals it on an I/O thread. Take
    // the entire snapshot before erasing either secret, or refuse a closed key.
    @Synchronized fun encode() = keys.copyBytes().using { Cbor.encode(listOf(6, it, sync, bundle.row)) }
    @Synchronized override fun close() { keys.close(); sync.fill(0) }
    companion object {
        fun validated(core: NativeCore, keys: DeviceKeys, sync: ByteArray, bundle: DeviceBundle,
                      application: ApplicationRecord? = null): LocalDevice {
            try {
                verify(sync.size == 32)
                val ref = bundle.verifyWith(core, keys)
                return LocalDevice(keys, sync, bundle, ref, application)
            } catch (e: Throwable) {
                keys.close()
                sync.fill(0)
                throw e
            }
        }
        fun decode(core: NativeCore, bytes: ByteArray): LocalDevice {
            val row = Cbor.decode(bytes).array()
            try {
                verify(row.size == 4 && row[0].number() == 6L)
                return validated(core, DeviceKeys(row[1].bytes(160)), row[2].bytes(32), DeviceBundle.read(row[3]))
            } catch (e: Throwable) {
                // Parsing the bundle may fail before validated() takes ownership.
                (row.getOrNull(1) as? ByteArray)?.fill(0)
                (row.getOrNull(2) as? ByteArray)?.fill(0)
                throw e
            }
        }
    }
}

internal class Enrollment private constructor(val device: LocalDevice, val backup: ByteArray?) : Closeable {
    var checked = backup == null
        private set

    fun readBack(core: NativeCore, file: ByteArray, password: ByteArray) {
        checked = false
        verify(backup != null && MessageDigest.isEqual(backup, file), "BACKUP_MISMATCH")
        restore(core, file, password).using { raw ->
            val root = raw.copyOfRange(0, 32).using { core.call(Op.SIGN_PUBLIC, it).hex() }
            verify(root == device.bundle.root && raw.copyOfRange(64, 96).hex() == device.account &&
                raw.copyOfRange(32, 64).using { MessageDigest.isEqual(it, device.sync) }, "BACKUP_MISMATCH")
        }
        checked = true
    }

    override fun close() { device.close(); backup?.fill(0) }

    companion object {
        private fun restore(core: NativeCore, file: ByteArray, password: ByteArray): ByteArray {
            verify(file.size in 1..4096 && password.size in 16..1024, "BACKUP_INVALID")
            return try { core.call(Op.RESTORE, "chirpkey".utf8(), password, file).bytes(96) }
            catch (e: ChirpException) { if (e.code == "NATIVE_REJECTED") invalid("BACKUP_INVALID") else throw e }
        }

        private fun issue(core: NativeCore, raw: ByteArray, name: String?): LocalDevice {
            verify(raw.size == 96)
            val keys = DeviceKeys(core.call(Op.DEVICE_NEW))
            try {
                val bundle = raw.copyOfRange(0, 32).using { seed ->
                    val root = core.call(Op.SIGN_PUBLIC, seed)
                    DeviceBundle(raw.copyOfRange(64, 96).hex(), root.hex(), emptyList())
                        .issue(core, seed, randomBytes(), keys.publicKeys(core))
                }
                return LocalDevice.validated(core, keys, raw.copyOfRange(32, 64), bundle,
                    ApplicationRecord(randomBytes().hex(), name))
            } catch (e: Throwable) { keys.close(); throw e }
        }

        fun register(core: NativeCore, nickname: String, password: ByteArray): Enrollment {
            val name = nickname.trim()
            verify(validName(name), "INVALID_NAME")
            verify(password.size in 16..1024, "INVALID_PASSWORD")
            return core.call(Op.ACCOUNT_NEW).using { raw ->
                val backup = core.call(Op.BACKUP, "chirpkey".utf8(), password, raw)
                try { Enrollment(issue(core, raw, name), backup) }
                catch (e: Throwable) { backup.fill(0); throw e }
            }
        }
        fun recover(core: NativeCore, file: ByteArray, password: ByteArray) =
            restore(core, file, password).using { Enrollment(issue(core, it, null), null) }
    }
}
