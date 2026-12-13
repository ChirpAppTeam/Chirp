package cn.youzifeile.chirp.data

import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

internal typealias Authenticate = suspend (Cipher) -> Cipher?

/** A crash must not make an old account usable without its trust records.
 * Keep the marker outside the records being erased until both stores are empty. */
internal class VaultFiles(root: File) {
    val directory = File(root, "chirp-6")
    private val erasing = File(root, "chirp-6-clearing").toPath()

    fun prepare() {
        verify(Files.notExists(erasing, NOFOLLOW_LINKS), "LOCAL_ACCOUNTS_CLEAR_FAILED")
        val path = directory.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
        verify(Files.isDirectory(path, NOFOLLOW_LINKS), "VAULT_UNAVAILABLE")
    }

    fun erase(clearKeys: () -> Unit) {
        if (Files.notExists(erasing, NOFOLLOW_LINKS)) Files.createFile(erasing)
        try {
            try {
                val path = directory.toPath()
                if (!Files.notExists(path, NOFOLLOW_LINKS)) {
                    // Walk without following links, including a linked root.
                    Files.walk(path).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                    }
                }
            } finally { clearKeys() }
            Files.delete(erasing)
        } catch (_: Exception) { invalid("LOCAL_ACCOUNTS_CLEAR_FAILED") }
    }
}

/**
 * One atomic record holds the two envelopes of an account. Replacing a lost device cannot
 * overwrite working credentials until both /login and the signed device status succeed.
 * Metadata and watermarks are readable without prompting. Every device envelope has a
 * separate per-operation key. Promoting the envelope never unwraps it.
 */
internal class IdentityVault(context: Context) : Records {
    private val files = VaultFiles(context.noBackupFilesDir)
    private val directory = files.directory
    private val lockScreen = context.getSystemService(KeyguardManager::class.java)
    private val lock = Mutex()
    private val prefix = "cn.youzifeile.chirp.v6."
    private val metadata = prefix + "records"
    private val store by lazy { KeyStore.getInstance("AndroidKeyStore").apply { load(null) } }

    private suspend fun <T> access(erasing: Boolean = false, block: suspend () -> T): T = withContext(Dispatchers.IO) {
        lock.withLock {
            try {
                if (!erasing) files.prepare()
                block()
            } catch (e: CancellationException) { throw e }
            catch (e: ChirpException) { throw e }
            catch (_: KeyPermanentlyInvalidatedException) { invalid("LOGIN_BIOMETRICS_CHANGED") }
            catch (_: Exception) { invalid("VAULT_UNAVAILABLE") }
        }
    }

    private fun generate(name: String, presence: Boolean): SecretKey {
        if (presence) verify(lockScreen?.isDeviceSecure == true, "SECURE_LOCK_REQUIRED")
        val spec = KeyGenParameterSpec.Builder(name, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
            .setBlockModes(KeyProperties.BLOCK_MODE_GCM)
            .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
            .setKeySize(256)
        if (presence) spec.setUserAuthenticationRequired(true).setUserAuthenticationParameters(
            0, KeyProperties.AUTH_DEVICE_CREDENTIAL or KeyProperties.AUTH_BIOMETRIC_STRONG,
        )
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").apply {
            init(spec.build())
        }.generateKey()
    }
    private fun cipher(name: String, iv: ByteArray? = null): Cipher {
        val key = store.getKey(name, null) as? SecretKey ?: if (name == metadata && iv == null &&
            directory.list()?.none { it.endsWith(".bin") } == true) generate(name, false) else invalid("VAULT_UNAVAILABLE")
        return Cipher.getInstance("AES/GCM/NoPadding").apply {
            if (iv == null) init(Cipher.ENCRYPT_MODE, key)
            else init(Cipher.DECRYPT_MODE, key, GCMParameterSpec(128, iv))
        }
    }
    private suspend fun Cipher.approved(auth: Authenticate): Cipher {
        verify(withContext(Dispatchers.Main.immediate) { auth(this@approved) } === this, "UNLOCK_CANCELLED")
        currentCoroutineContext().ensureActive()
        return this
    }
    private fun diskKey(name: String) = sha384(name.utf8()).hex()
    private fun read(id: String): ByteArray? {
        val file = File(directory, "$id.bin")
        if (!file.exists()) return null
        verify(file.length() in 28L..(Cbor.LIMIT + 28L), "VAULT_UNAVAILABLE")
        val data = AtomicFile(file).readFully()
        return cipher(metadata, data.copyOf(12)).apply { updateAAD(id.utf8()) }.doFinal(data, 12, data.size - 12)
    }
    private fun write(id: String, raw: ByteArray?) {
        val file = AtomicFile(File(directory, "$id.bin"))
        if (raw == null) {
            file.delete()
            verify(!file.baseFile.exists(), "VAULT_UNAVAILABLE")
            return
        }
        verify(raw.size <= Cbor.LIMIT, "VAULT_UNAVAILABLE")
        val c = cipher(metadata)
        c.updateAAD(id.utf8())
        val data = c.iv + c.doFinal(raw)
        val output = file.startWrite()
        try {
            output.write(data)
            output.fd.sync()
            file.finishWrite(output)
        } catch (e: Throwable) {
            file.failWrite(output)
            throw e
        }
        // AtomicFile may log a rename failure instead of throwing it.
        verify(file.readFully().contentEquals(data), "VAULT_UNAVAILABLE")
    }
    override suspend fun get(key: String) = access { read(diskKey(key)) }
    override suspend fun set(key: String, value: ByteArray?) = access { write(diskKey(key), value) }

    suspend fun lastSite() = get("site")?.let {
        val row = Cbor.decode(it).array(3)
        Site(row[0].str(), row[1].bytes(32).hex(), row[2].bytes(48).hex())
    }
    suspend fun selectSite(site: Site?) = set("site", site?.let { Cbor.encode(listOf(it.origin, it.sid.unhex(), it.pin.unhex(48))) })

    private data class Envelope(val slot: IdentitySlot, val key: String, val data: ByteArray) {
        val row get() = listOf(slot.device.unhex(), slot.fingerprint.unhex(48), slot.application?.let { listOf(it.id, it.name, it.correcting) },
            key.unhex(), data)
    }
    private data class Account(val id: String, val active: Envelope? = null, val pending: Envelope? = null) {
        val choice get() = AccountChoice(id, active?.slot, pending?.slot)
        fun encode() = if (active == null && pending == null) null
            else Cbor.encode(listOf(id.unhex(), active?.row, pending?.row))
    }
    private fun path(site: Site, id: String) = "user-${site.key}-${sha384(id.unhex()).hex()}"
    private fun load(site: Site, key: String): Account? {
        val fields = Cbor.decode(read(key) ?: return null).array(3)
        val id = fields[0].bytes(32).hex()
        verify(path(site, id) == key)
        fun box(v: Any?, pending: Boolean): Envelope? {
            if (v == null) return null
            val row = v.array(5)
            val application = row[2]?.array(3)?.let { ApplicationRecord(it[0].str(), it[1]?.str(), it[2].bool()) }
            val slot = IdentitySlot(id, row[0].bytes(32).hex(), row[1].bytes(48).hex(), application, pending)
            return Envelope(slot, row[3].bytes(32).hex(), row[4].bytes().also { verify(it.size >= 28) })
        }
        return Account(id, box(fields[1], false), box(fields[2], true))
    }
    // Read the choices, selection and pairing reminder under one lock. This only opens the
    // metadata record. No key requiring user presence is accessed to display the picker.
    suspend fun accountIndex(site: Site): AccountIndex = access { loadIndex(site) }
    private fun selected(site: Site) = read(diskKey("account/${site.key}"))?.bytes(32)?.hex()
    private fun loadIndex(site: Site): AccountIndex {
        val names = directory.list() ?: invalid("VAULT_UNAVAILABLE")
        val choices = names.filter { it.startsWith("user-${site.key}-") && it.endsWith(".bin") }.map {
            checkNotNull(load(site, it.removeSuffix(".bin"))).choice
        }.sortedBy { it.id }
        val attempt = read(diskKey("attempt/${site.key}"))?.let {
            val row = Cbor.decode(it).array(2)
            PairingAttempt(row[0].bytes(32).hex(), row[1].bytes(32).hex())
        }
        return AccountIndex(choices, selected(site), attempt)
    }
    suspend fun select(site: Site, id: String, pending: IdentitySlot? = null) = access {
        val account = load(site, path(site, id)) ?: invalid("IDENTITY_REQUIRED")
        if (pending != null) verify(account.pending?.slot == pending, "IDENTITY_CHANGED")
        write(diskKey("account/${site.key}"), id.unhex())
    }
    // A reply from an old task must not select its own account or dismiss a
    // different device's reminder. Check and publish under the metadata lock.
    suspend fun recordLogin(site: Site, ref: DeviceRef) = access {
        val index = loadIndex(site)
        val active = index.activeForRecovery(ref)
        write(diskKey("launch/${site.key}"), ref.account.unhex())
        if (index.attempt?.savedIn(index.choices) == active) {
            write(diskKey("attempt/${site.key}"), null)
            AccountIndex(index.choices, index.selected, null)
        } else index
    }
    private fun aad(site: Site, s: IdentitySlot) = Cbor.encode(listOf(6, site.key.unhex(48), s.account.unhex(),
        s.device.unhex(), s.fingerprint.unhex(48), s.application?.id, s.application?.kind))
    private fun removeKey(name: String) { runCatching { store.deleteEntry(prefix + name) } }

    internal class WriteGrant(val alias: String, val cipher: Cipher) {
        var stored = false
    }

    /** Authorize the one-shot wrapping operation before a pairing tag can release the issuer.
     * Do not hold the metadata mutex across the system prompt or a remote user decision. */
    suspend fun <T> withGrant(auth: Authenticate, block: suspend (WriteGrant) -> T): T {
        val alias = randomBytes().hex()
        var grant: WriteGrant? = null
        try {
            val created = access {
                generate(prefix + alias, true)
                cipher(prefix + alias)
            }
            val authorized = WriteGrant(alias, created.approved(auth))
            grant = authorized
            return block(authorized)
        } finally {
            if (grant?.stored != true) withContext(kotlinx.coroutines.NonCancellable + Dispatchers.IO) {
                lock.withLock { removeKey(alias) }
            }
        }
    }

    suspend fun stage(site: Site, device: LocalDevice, grant: WriteGrant, replacing: IdentitySlot? = null) = access {
        val key = path(site, device.account)
        val old = load(site, key) ?: Account(device.account)
        verify(!grant.stored && store.containsAlias(prefix + grant.alias), "VAULT_UNAVAILABLE")
        verify(old.pending?.slot == replacing && replacing?.application?.registering != true, "PENDING_IDENTITY")
        val slot = IdentitySlot(device.account, device.id, device.ref.fingerprint, device.application, pending = true)
        val c = grant.cipher
        c.updateAAD(aad(site, slot))
        val box = Envelope(slot, grant.alias, c.iv + device.encode().using { c.doFinal(it) })
        // After rename the new key must survive even if a read-back or the selection update fails.
        grant.stored = true
        write(key, old.copy(pending = box).encode())
        old.pending?.let { removeKey(it.key) }
        write(diskKey("account/${site.key}"), slot.account.unhex())
        slot
    }

    suspend fun unlock(core: NativeCore, slot: IdentitySlot, auth: Authenticate): LocalDevice =
        unlock(core, slot, null, auth)

    suspend fun unlockPaired(core: NativeCore, login: PairedLogin, auth: Authenticate): LocalDevice =
        unlock(core, login.slot, login, auth)

    // A reminder may belong to another account. Opening it must leave the previous
    // selection intact until the exact device has signed in and its status was checked.
    suspend fun selectPaired(login: PairedLogin, signed: Authorized) = access {
        login.check(login.site, loadIndex(login.site))
        verify(login.slot.matches(signed.ref), "IDENTITY_CHANGED")
        write(diskKey("account/${login.site.key}"), login.slot.account.unhex())
    }

    private suspend fun unlock(core: NativeCore, slot: IdentitySlot, paired: PairedLogin?, auth: Authenticate): LocalDevice {
        fun envelope(): Envelope {
            if (paired == null) verify(selected(core.site) == slot.account, "IDENTITY_CHANGED")
            else paired.check(core.site, loadIndex(core.site))
            val user = load(core.site, path(core.site, slot.account)) ?: invalid("IDENTITY_REQUIRED")
            val box = (if (slot.pending) user.pending else user.active) ?: invalid("IDENTITY_REQUIRED")
            verify(box.slot == slot, "IDENTITY_CHANGED")
            return box
        }
        var result: LocalDevice? = null
        try {
            val (box, cipher) = access {
                val selected = envelope()
                selected to cipher(prefix + selected.key, selected.data.copyOf(12))
            }
            val c = cipher.approved(auth)
            return access {
                verify(envelope().key == box.key, "IDENTITY_CHANGED")
                c.updateAAD(aad(core.site, slot))
                val device = c.doFinal(box.data, 12, box.data.size - 12).using { LocalDevice.decode(core, it) }
                result = device
                verify(slot.matches(device.ref), "IDENTITY_CHANGED")
                if (slot.pending) device.application = slot.application
                device
            }
        } catch (e: Throwable) { result?.close(); throw e }
    }
    suspend fun reviseForm(site: Site, device: LocalDevice, next: ApplicationRecord) = access {
        val key = path(site, device.account)
        val user = load(site, key) ?: invalid("IDENTITY_REQUIRED")
        val pending = user.pending ?: invalid("IDENTITY_CHANGED")
        val old = device.application ?: invalid("IDENTITY_CHANGED")
        verify(pending.slot.matches(device.ref) && pending.slot.application == old && old.registering &&
            old.id == next.id && next.registering && old.correcting != next.correcting &&
            (if (next.correcting) old.name == next.name else old.name != next.name), "IDENTITY_CHANGED")
        val box = pending.copy(slot = pending.slot.copy(application = next))
        write(key, user.copy(pending = box).encode())
        device.application = next
    }

    suspend fun promote(site: Site, slot: IdentitySlot, signed: Authorized) = access {
        val key = path(site, slot.account)
        val user = load(site, key) ?: invalid("IDENTITY_REQUIRED")
        val box = user.pending ?: invalid("IDENTITY_CHANGED")
        verify(selected(site) == slot.account && slot.application?.correcting != true &&
            box.slot == slot && slot.matches(signed.ref), "IDENTITY_CHANGED")
        write(key, Account(user.id, box.copy(slot = slot.copy(pending = false))).encode())
        user.active?.let { removeKey(it.key) }
    }
    suspend fun forgetPending(site: Site, slot: IdentitySlot) = access {
        val key = path(site, slot.account)
        val user = load(site, key) ?: invalid("IDENTITY_REQUIRED")
        val pending = user.pending ?: invalid("IDENTITY_REQUIRED")
        verify(pending.slot == slot, "IDENTITY_CHANGED")
        if (user.active == null) {
            val selection = diskKey("account/${site.key}")
            if (read(selection)?.bytes(32)?.hex() == slot.account) write(selection, null)
        }
        write(key, user.copy(pending = null).encode())
        removeKey(pending.key)
    }
    suspend fun rememberPairing(site: Site, value: PairingAttempt, replacing: IdentitySlot?) = access {
        val index = loadIndex(site)
        verify(index.attempt == null && index.choices.find { it.id == value.account }?.pending == replacing,
            "IDENTITY_CHANGED")
        write(diskKey("attempt/${site.key}"), Cbor.encode(listOf(value.account.unhex(), value.device.unhex())))
    }

    // Clear exactly the reminder the user reviewed, without touching the account, device key or selection.
    suspend fun dismissPairing(site: Site, expected: PairingAttempt, saved: IdentitySlot?) = access {
        val index = loadIndex(site).withoutReminder(expected, saved)
        write(diskKey("attempt/${site.key}"), null)
        index
    }

    private fun issuedKey(site: Site, id: String) = diskKey("review/${site.key}/$id")
    private fun reviewList(key: String) = read(key)?.let { data ->
        Cbor.decode(data).array().map { it.bytes(48).hex() }
    }.orEmpty()
    suspend fun issued(site: Site, id: String) = access { reviewList(issuedKey(site, id)) }
    suspend fun review(site: Site, id: String, fingerprint: String, keep: Boolean) = access {
        val key = issuedKey(site, id)
        val updated = reviewList(key) - fingerprint + if (keep) listOf(fingerprint) else emptyList()
        write(key, if (updated.isEmpty()) null else Cbor.encode(updated.map { it.unhex(48) }))
        updated
    }
    suspend fun clearAll(auth: Authenticate) = access(erasing = true) {
        val name = randomBytes().hex()
        generate(prefix + name, true)
        try {
            cipher(prefix + name).approved(auth).doFinal(randomBytes())
            currentCoroutineContext().ensureActive()
            files.erase {
                fun aliases() = store.aliases().toList().filter { it.startsWith(prefix) }
                // One failing alias should not prevent the others from being removed.
                for (alias in aliases()) {
                    try { store.deleteEntry(alias) } catch (_: Exception) { /* verify the final list below */ }
                }
                verify(aliases().isEmpty(), "LOCAL_ACCOUNTS_CLEAR_FAILED")
            }
        } finally { removeKey(name) }
    }
}
