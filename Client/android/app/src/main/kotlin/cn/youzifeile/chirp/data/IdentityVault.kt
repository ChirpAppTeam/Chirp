package cn.youzifeile.chirp.data

import android.app.KeyguardManager
import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyPermanentlyInvalidatedException
import android.security.keystore.KeyProperties
import android.util.AtomicFile
import java.io.File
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
    private val prefix = LocalStorage.KEY_PREFIX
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
        if (java.nio.file.Files.notExists(file.toPath())) return null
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

    // A late removal or verification belongs only to the exact active envelope.
    // Pending/recovered devices can read the shared floor before promotion.
    override suspend fun setLocalTrust(site: Site, owner: DeviceRef, value: ByteArray) = access {
        val user = load(site, path(site, owner.account)) ?: invalid("IDENTITY_CHANGED")
        verify(user.root == owner.root && user.active?.slot?.matches(owner) == true &&
            selected(site) == owner.account, "IDENTITY_CHANGED")
        write(diskKey(removalKey(site, owner)), value)
    }

    private fun loadSites(): List<Site> {
        val data = read(diskKey("sites")) ?: return emptyList()
        return Cbor.decode(data).array().map { item ->
            val row = item.array(3)
            Site(row[0].str(), row[1].bytes(32).hex(), row[2].bytes(48).hex())
        }
    }
    private fun writeSites(list: List<Site>) {
        val trimmed = list.distinctBy { it.key }.take(32)
        write(diskKey("sites"), if (trimmed.isEmpty()) null else Cbor.encode(trimmed.map {
            listOf(it.origin, it.sid.unhex(), it.pin.unhex(48))
        }))
    }
    suspend fun sites(): List<Site> = access { loadSites() }
    suspend fun lastSite(): Site? = access { loadSites().firstOrNull() }
    suspend fun selectSite(site: Site?) = access {
        if (site == null) writeSites(emptyList())
        else writeSites(listOf(site) + loadSites().filterNot { it.key == site.key })
    }

    private fun loadLaunch() = read(diskKey("launch"))?.using { LaunchRecord.decode(it) }

    private fun writeLaunch(choice: LaunchChoice, continuity: ByteArray?) {
        LaunchRecord.encode(choice, continuity).using { write(diskKey("launch"), it) }
    }

    suspend fun lastLogin(pins: Pins, isValidPng: (ByteArray) -> Boolean): SavedLogin? {
        val last = lastSite() ?: return null
        val floor = pins.floor(last)
        return access {
            val all = loadSites()
            if (all.firstOrNull() != last) return@access null
            val index = loadIndex(last)
            val choice = loadLaunch()?.use { it.choice }
            resolveSavedLogin(last, all, floor, index, choice, isValidPng)
        }
    }

    // Recheck the selection after the system prompt. Only return a marker for the unlocked device.
    suspend fun savedLoginMarker(saved: SavedLogin, device: LocalDevice): ByteArray? = access {
        verify(loadSites().firstOrNull() == saved.site && selected(saved.site) == device.account, "IDENTITY_CHANGED")
        val record = loadLaunch() ?: invalid("IDENTITY_CHANGED")
        record.use { it.markerFor(saved, device.ref) }
    }

    suspend fun setAutoSignIn(site: Site, ref: DeviceRef, enabled: Boolean) = access {
        val record = loadLaunch() ?: invalid("IDENTITY_CHANGED")
        record.use {
            verify(it.choice.matches(site, ref) && it.previous != null, "IDENTITY_CHANGED")
            writeLaunch(it.choice.copy(enabled = enabled), it.previous)
        }
    }

    // Signing out or ending a session clears continuity even if automatic sign-in was already off.
    suspend fun clearLaunchSession(site: Site) = access {
        val record = loadLaunch() ?: return@access
        record.use {
            val choice = it.choice
            if (choice.siteKey == site.key && (choice.enabled || it.previous != null)) {
                writeLaunch(choice.copy(enabled = false), null)
            }
        }
    }

    suspend fun updateSavedProfile(
        site: Site,
        ref: DeviceRef,
        name: String,
        avatarRevision: String?,
        avatarPng: ByteArray?,
    ): AccountIndex = access {
        val key = path(site, ref.account)
        val user = load(site, key) ?: invalid("IDENTITY_CHANGED")
        val active = user.active ?: invalid("IDENTITY_CHANGED")
        verify(user.root == ref.root && active.slot.matches(ref), "IDENTITY_CHANGED")
        if (active.slot.name != name) {
            write(key, user.copy(active = active.copy(slot = active.slot.copy(name = name))).encode())
        }
        loadLaunch()?.use { record ->
            val launch = record.choice
            if (launch.matches(site, ref)) {
                val updated = launch.withProfile(avatarRevision, avatarPng)
                if (updated != launch) writeLaunch(updated, record.previous)
            }
        }
        loadIndex(site)
    }

    private data class Envelope(val slot: IdentitySlot, val key: String, val data: ByteArray) {
        val row get() = listOf(slot.device.unhex(), slot.fingerprint.unhex(48),
            slot.application?.let { listOf(it.id, it.name, it.correcting) }, key.unhex(), data, slot.name)
    }
    private data class Account(val id: String, val root: String, val active: Envelope? = null, val pending: Envelope? = null) {
        val choice get() = AccountChoice(id, active?.slot, pending?.slot)
        fun encode() = if (active == null && pending == null) null
            else Cbor.encode(listOf(id.unhex(), root.unhex(2592), active?.row, pending?.row))
    }
    private data class PickupEnvelope(val summary: PairingPickupSummary, val key: String, val data: ByteArray)

    private fun path(site: Site, id: String) = "user-${site.key}-${sha384(id.unhex()).hex()}"
    private fun load(site: Site, key: String): Account? {
        val fields = Cbor.decode(read(key) ?: return null).array(4)
        val id = fields[0].bytes(32).hex()
        verify(path(site, id) == key)
        fun box(v: Any?, pending: Boolean): Envelope? {
            if (v == null) return null
            val row = v.array(6)
            val application = row[2]?.array(3)?.let { ApplicationRecord(it[0].str(), it[1]?.str(), it[2].bool()) }
            val name = row[5]?.str()
            val slot = IdentitySlot(id, row[0].bytes(32).hex(), row[1].bytes(48).hex(), application, pending, name)
            return Envelope(slot, row[3].bytes(32).hex(), row[4].bytes().also { verify(it.size >= 28) })
        }
        return Account(id, fields[1].bytes(2592).hex(), box(fields[2], false), box(fields[3], true))
    }

    private fun pickupAad(site: Site, summary: PairingPickupSummary) = Cbor.encode(listOf(
        6, "pickup", site.key.unhex(48), summary.account.unhex(), summary.device.unhex(),
        summary.replacing?.fingerprint?.unhex(48),
    ))
    private fun loadPickup(site: Site): PickupEnvelope? {
        val data = read(diskKey("pickup/${site.key}")) ?: return null
        val row = Cbor.decode(data).array(5)
        val account = row[0].bytes(32).hex()
        val device = row[1].bytes(32).hex()
        val replacing = row[2]?.array(3)?.let { r ->
            val application = r[2]?.array(3)?.let { ApplicationRecord(it[0].str(), it[1]?.str(), it[2].bool()) }
            IdentitySlot(account, r[0].bytes(32).hex(), r[1].bytes(48).hex(), application, pending = true)
        }
        val summary = PairingPickupSummary(account, device, replacing)
        return PickupEnvelope(summary, row[3].bytes(32).hex(), row[4].bytes().also { verify(it.size >= 28) })
    }
    private fun writePickup(site: Site, envelope: PickupEnvelope?) {
        write(diskKey("pickup/${site.key}"), envelope?.let { env ->
            val replacing = env.summary.replacing?.let { r ->
                listOf(r.device.unhex(), r.fingerprint.unhex(48), r.application?.let { listOf(it.id, it.name, it.correcting) })
            }
            Cbor.encode(listOf(env.summary.account.unhex(), env.summary.device.unhex(), replacing, env.key.unhex(), env.data))
        })
    }

    // One protected account root covers both active and staged credentials.
    // Check before a pairing proof and again under the same lock as stage().
    suspend fun checkIssuer(site: Site, bundle: DeviceBundle) = access {
        val known = load(site, path(site, bundle.account))
        verify(known == null || known.root == bundle.root, "IDENTITY_CHANGED")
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
        val pickup = loadPickup(site)?.summary
        return AccountIndex(choices, selected(site), attempt, pickup)
    }
    suspend fun selectPending(site: Site, pending: IdentitySlot) = access {
        val account = load(site, path(site, pending.account)) ?: invalid("IDENTITY_REQUIRED")
        verify(account.pending?.slot?.sameIdentity(pending) == true, "IDENTITY_CHANGED")
        write(diskKey("account/${site.key}"), pending.account.unhex())
    }
    // A reply from an old task must not select its own account or dismiss a
    // different device's reminder. Check and publish under the metadata lock.
    suspend fun recordLogin(
        site: Site,
        ref: DeviceRef,
        continuity: ByteArray,
        profileName: String? = null,
        avatarRevision: String? = null,
        rememberAutoSignIn: Boolean? = null,
    ): AccountIndex = access {
        val key = path(site, ref.account)
        val user = load(site, key) ?: invalid("IDENTITY_CHANGED")
        val activeBox = user.active ?: invalid("IDENTITY_CHANGED")
        verify(user.root == ref.root && activeBox.slot.matches(ref) && activeBox.slot.application?.correcting != true,
            "IDENTITY_CHANGED")
        write(diskKey("account/${site.key}"), ref.account.unhex())
        if (profileName != null && activeBox.slot.name != profileName) {
            write(key, user.copy(active = activeBox.copy(slot = activeBox.slot.copy(name = profileName))).encode())
        }
        val oldLaunch = loadLaunch()?.use { it.choice }
        val nextLaunch = if (oldLaunch != null && oldLaunch.matches(site, ref)) {
            oldLaunch.withProfile(avatarRevision, null).copy(enabled = rememberAutoSignIn ?: oldLaunch.enabled)
        } else {
            LaunchChoice(site.key, ref.account, ref.id, ref.fingerprint, enabled = rememberAutoSignIn ?: false, avatar = null)
        }
        writeLaunch(nextLaunch, continuity)
        val index = loadIndex(site)
        if (index.attempt?.savedIn(index.choices)?.sameIdentity(activeBox.slot) == true) {
            write(diskKey("attempt/${site.key}"), null)
            AccountIndex(index.choices, index.selected, null, index.pickup)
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

    private fun stageLocked(
        site: Site,
        device: LocalDevice,
        grant: WriteGrant,
        replacing: IdentitySlot?,
        selectAccount: Boolean,
    ): IdentitySlot {
        val key = path(site, device.account)
        val old = load(site, key) ?: Account(device.account, device.ref.root)
        verify(old.root == device.ref.root && old.active?.slot?.device != device.id, "IDENTITY_CHANGED")
        verify(!grant.stored && store.containsAlias(prefix + grant.alias), "VAULT_UNAVAILABLE")
        val sameReplacing = (old.pending == null && replacing == null) ||
            (old.pending != null && replacing != null && old.pending.slot.sameIdentity(replacing))
        verify(sameReplacing && replacing?.application?.registering != true, "PENDING_IDENTITY")
        val slot = IdentitySlot(device.account, device.id, device.ref.fingerprint, device.application, pending = true,
            name = device.application?.name ?: old.active?.slot?.name)
        val c = grant.cipher
        c.updateAAD(aad(site, slot))
        val box = Envelope(slot, grant.alias, c.iv + device.encode().using { c.doFinal(it) })
        // After rename the new key must survive even if a read-back or the selection update fails.
        grant.stored = true
        write(key, old.copy(pending = box).encode())
        old.pending?.let { removeKey(it.key) }
        if (selectAccount) write(diskKey("account/${site.key}"), slot.account.unhex())
        return slot
    }

    suspend fun stage(site: Site, device: LocalDevice, grant: WriteGrant, replacing: IdentitySlot? = null) = access {
        stageLocked(site, device, grant, replacing, selectAccount = true)
    }

    suspend fun savePickup(
        site: Site,
        pickup: PendingPickup,
        grant: WriteGrant,
        replacing: IdentitySlot?,
    ): PairingPickupSummary = access {
        val index = loadIndex(site)
        verify(index.pickup == null, "PICKUP_PENDING")
        verify(index.attempt == PairingAttempt(pickup.account, pickup.device), "IDENTITY_CHANGED")
        val old = load(site, path(site, pickup.account))
        verify(old == null || (old.root == pickup.issuer.root && old.active?.slot?.device != pickup.device), "IDENTITY_CHANGED")
        val sameReplacing = (old?.pending == null && replacing == null) ||
            (old?.pending != null && replacing != null && old.pending.slot.sameIdentity(replacing))
        verify(sameReplacing && replacing?.application?.registering != true, "REPLACEMENT_REQUIRED")
        verify(!grant.stored && store.containsAlias(prefix + grant.alias), "VAULT_UNAVAILABLE")
        val summary = PairingPickupSummary(pickup.account, pickup.device, replacing)
        val c = grant.cipher
        c.updateAAD(pickupAad(site, summary))
        val ciphertext = c.iv + pickup.encode().using { c.doFinal(it) }
        grant.stored = true
        writePickup(site, PickupEnvelope(summary, grant.alias, ciphertext))
        summary
    }

    suspend fun unlockPickup(
        core: NativeCore,
        expected: PairingPickupSummary,
        auth: Authenticate,
    ): PendingPickup {
        fun envelope(): PickupEnvelope {
            val env = loadPickup(core.site) ?: invalid("IDENTITY_REQUIRED")
            val index = loadIndex(core.site)
            verify(env.summary == expected && index.attempt == PairingAttempt(expected.account, expected.device),
                "IDENTITY_CHANGED")
            val old = load(core.site, path(core.site, expected.account))
            val sameReplacing = (old?.pending == null && expected.replacing == null) ||
                (old?.pending != null && expected.replacing != null && old.pending.slot.sameIdentity(expected.replacing))
            verify(sameReplacing && expected.replacing?.application?.registering != true, "REPLACEMENT_REQUIRED")
            return env
        }
        var result: PendingPickup? = null
        try {
            val (env, cipher) = access {
                val found = envelope()
                found to cipher(prefix + found.key, found.data.copyOf(12))
            }
            val c = cipher.approved(auth)
            return access {
                val current = envelope()
                verify(current.key == env.key, "IDENTITY_CHANGED")
                c.updateAAD(pickupAad(core.site, expected))
                val ticket = c.doFinal(env.data, 12, env.data.size - 12).using { PendingPickup.decode(it) }
                result = ticket
                verify(ticket.account == expected.account && ticket.device == expected.device, "IDENTITY_CHANGED")
                ticket
            }
        } catch (e: Throwable) {
            result?.close()
            throw e
        }
    }

    suspend fun stageFromPickup(
        site: Site,
        device: LocalDevice,
        grant: WriteGrant,
        expected: PairingPickupSummary,
    ): IdentitySlot = access {
        val env = loadPickup(site) ?: invalid("IDENTITY_CHANGED")
        val index = loadIndex(site)
        verify(env.summary == expected && index.attempt == PairingAttempt(expected.account, expected.device) &&
            device.account == expected.account && device.id == expected.device, "IDENTITY_CHANGED")
        val slot = stageLocked(site, device, grant, expected.replacing, selectAccount = false)
        writePickup(site, null)
        removeKey(env.key)
        slot
    }

    suspend fun discardPickup(site: Site, expected: PairingPickupSummary, auth: Authenticate): AccountIndex {
        val (env, cipher) = access {
            val found = loadPickup(site) ?: invalid("IDENTITY_CHANGED")
            val index = loadIndex(site)
            verify(found.summary == expected && index.attempt == PairingAttempt(expected.account, expected.device),
                "IDENTITY_CHANGED")
            found to cipher(prefix + found.key, found.data.copyOf(12))
        }
        val c = cipher.approved(auth)
        return access {
            val current = loadPickup(site) ?: invalid("IDENTITY_CHANGED")
            verify(current.key == env.key && current.summary == expected, "IDENTITY_CHANGED")
            c.updateAAD(pickupAad(site, expected))
            c.doFinal(current.data, 12, current.data.size - 12).fill(0)
            writePickup(site, null)
            removeKey(current.key)
            loadIndex(site)
        }
    }

    suspend fun unlock(
        core: NativeCore,
        slot: IdentitySlot,
        auth: Authenticate,
        requireSelected: Boolean = true,
    ): LocalDevice = unlock(core, slot, null, auth, requireSelected)

    suspend fun unlockPaired(core: NativeCore, login: PairedLogin, auth: Authenticate): LocalDevice =
        unlock(core, login.slot, login, auth, requireSelected = false)

    // A reminder may belong to another account. Opening it must leave the previous
    // selection intact until the exact device has signed in and its status was checked.
    suspend fun selectPaired(login: PairedLogin, signed: Authorized) = access {
        login.check(login.site, loadIndex(login.site))
        verify(login.slot.matches(signed.ref), "IDENTITY_CHANGED")
        write(diskKey("account/${login.site.key}"), login.slot.account.unhex())
    }

    private suspend fun unlock(
        core: NativeCore,
        slot: IdentitySlot,
        paired: PairedLogin?,
        auth: Authenticate,
        requireSelected: Boolean,
    ): LocalDevice {
        fun envelope(): Pair<Envelope, String> {
            if (paired == null) {
                if (requireSelected) verify(selected(core.site) == slot.account, "IDENTITY_CHANGED")
            } else {
                paired.check(core.site, loadIndex(core.site))
            }
            val user = load(core.site, path(core.site, slot.account)) ?: invalid("IDENTITY_REQUIRED")
            val box = (if (slot.pending) user.pending else user.active) ?: invalid("IDENTITY_REQUIRED")
            verify(box.slot.sameIdentity(slot), "IDENTITY_CHANGED")
            return box to user.root
        }
        var result: LocalDevice? = null
        try {
            val (box, cipher) = access {
                val (selected, _) = envelope()
                selected to cipher(prefix + selected.key, selected.data.copyOf(12))
            }
            val c = cipher.approved(auth)
            return access {
                val (current, root) = envelope()
                verify(current.key == box.key, "IDENTITY_CHANGED")
                c.updateAAD(aad(core.site, slot))
                val device = c.doFinal(box.data, 12, box.data.size - 12).using { LocalDevice.decode(core, it) }
                result = device
                verify(slot.matches(device.ref) && root == device.ref.root, "IDENTITY_CHANGED")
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
        val box = pending.copy(slot = pending.slot.copy(application = next, name = next.name))
        write(key, user.copy(pending = box).encode())
        device.application = next
    }

    suspend fun promote(site: Site, slot: IdentitySlot, signed: Authorized) = access {
        val key = path(site, slot.account)
        val user = load(site, key) ?: invalid("IDENTITY_REQUIRED")
        val box = user.pending ?: invalid("IDENTITY_CHANGED")
        verify(slot.application?.correcting != true &&
            box.slot.sameIdentity(slot) && slot.matches(signed.ref) && user.root == signed.ref.root, "IDENTITY_CHANGED")
        write(key, user.copy(active = box.copy(slot = box.slot.copy(pending = false)), pending = null).encode())
        write(diskKey("account/${site.key}"), slot.account.unhex())
        user.active?.let { removeKey(it.key) }
    }
    suspend fun forgetPending(site: Site, slot: IdentitySlot) = access {
        val key = path(site, slot.account)
        val user = load(site, key) ?: invalid("IDENTITY_REQUIRED")
        val pending = user.pending ?: invalid("IDENTITY_REQUIRED")
        verify(pending.slot.sameIdentity(slot), "IDENTITY_CHANGED")
        if (user.active == null) {
            val selection = diskKey("account/${site.key}")
            if (read(selection)?.bytes(32)?.hex() == slot.account) write(selection, null)
        }
        write(key, user.copy(pending = null).encode())
        removeKey(pending.key)
    }
    suspend fun rememberPairing(site: Site, value: PairingAttempt, replacing: IdentitySlot?) = access {
        val index = loadIndex(site)
        val currentReplacing = index.choices.find { it.id == value.account }?.pending
        val sameReplacing = (currentReplacing == null && replacing == null) ||
            (currentReplacing != null && replacing != null && currentReplacing.sameIdentity(replacing))
        verify(index.attempt == null && index.pickup == null && sameReplacing, "IDENTITY_CHANGED")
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
            files.erase { LocalStorage.clearKeys(store) }
        } finally { removeKey(name) }
    }
}
