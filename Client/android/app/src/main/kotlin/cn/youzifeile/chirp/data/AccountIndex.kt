package cn.youzifeile.chirp.data

internal data class IdentitySlot(
    val account: String,
    val device: String,
    val fingerprint: String,
    val application: ApplicationRecord?,
    val pending: Boolean,
    val name: String? = null,
) {
    fun matches(ref: DeviceRef) = ref.account == account && ref.id == device && ref.fingerprint == fingerprint
    fun sameIdentity(other: IdentitySlot) =
        account == other.account && device == other.device && fingerprint == other.fingerprint &&
            application == other.application && pending == other.pending
    val displayName: String
        get() = name?.takeIf { it.isNotBlank() }
            ?: application?.name?.takeIf { it.isNotBlank() }
            ?: shortAccountId(account)
}

internal data class AccountChoice(val id: String, val active: IdentitySlot?, val pending: IdentitySlot?) {
    init {
        verify(active != null || pending != null)
        if (active != null) verify(!active.pending && active.account == id)
        if (pending != null) verify(pending.pending && pending.account == id && pending.device != active?.device)
    }
}

internal data class PairingPickupSummary(
    val account: String,
    val device: String,
    val replacing: IdentitySlot?,
) {
    init {
        verify(entryIDPattern.matches(account) && entryIDPattern.matches(device))
        if (replacing != null) {
            verify(replacing.pending && replacing.account == account && replacing.application?.registering != true)
        }
    }
}

internal data class SavedAvatar(val revision: String, val png: ByteArray) {
    init {
        verify(digestPattern.matches(revision) && png.size in 1..MAX_AVATAR_BYTES)
    }
    override fun equals(other: Any?): Boolean =
        other is SavedAvatar && revision == other.revision && png.contentEquals(other.png)
    override fun hashCode(): Int = 31 * revision.hashCode() + png.contentHashCode()

    companion object {
        const val MAX_AVATAR_BYTES = 240 * 1024
    }
}

/**
 * Launch preference stored inside protected vault metadata. Identifies one exact
 * promoted device on a site. The UI never receives the continuity marker or a login proof.
 */
internal data class LaunchChoice(
    val siteKey: String,
    val account: String,
    val device: String,
    val fingerprint: String,
    val enabled: Boolean,
    val avatar: SavedAvatar? = null,
) {
    init {
        verify(digestPattern.matches(siteKey) && entryIDPattern.matches(account) &&
            entryIDPattern.matches(device) && digestPattern.matches(fingerprint))
    }

    fun matches(site: Site, slot: IdentitySlot): Boolean =
        !slot.pending && slot.application?.correcting != true &&
            siteKey == site.key && account == slot.account &&
            device == slot.device && fingerprint == slot.fingerprint

    fun matches(site: Site, ref: DeviceRef): Boolean =
        siteKey == site.key && account == ref.account &&
            device == ref.id && fingerprint == ref.fingerprint

    fun withProfile(revision: String?, png: ByteArray?): LaunchChoice {
        if (png != null) {
            if (revision == null || !digestPattern.matches(revision) || png.size !in 1..SavedAvatar.MAX_AVATAR_BYTES) {
                return if (avatar == null) this else copy(avatar = null)
            }
            return copy(avatar = SavedAvatar(revision, png.copyOf()))
        }
        return if (avatar != null && avatar.revision != revision) copy(avatar = null) else this
    }

    /** Validate cached avatar bytes against the exact site, account, device and image format. */
    fun validatedAvatar(site: Site, slot: IdentitySlot, isValidPng: (ByteArray) -> Boolean): ByteArray? {
        if (!matches(site, slot)) return null
        val saved = avatar ?: return null
        if (!digestPattern.matches(saved.revision) || saved.png.size !in 1..SavedAvatar.MAX_AVATAR_BYTES) return null
        return saved.png.takeIf(isValidPng)
    }
}

/**
 * The switch controls when to prompt. Both automatic and user-initiated sign-in
 * need the same marker to resume after a disconnect. Signing out clears it.
 */
internal class LaunchRecord private constructor(val choice: LaunchChoice, val previous: ByteArray?) : AutoCloseable {
    override fun close() { previous?.fill(0) }

    fun markerFor(saved: SavedLogin, ref: DeviceRef): ByteArray? {
        verify(choice.matches(saved.site, saved.slot) && choice.matches(saved.site, ref) &&
            choice.enabled == saved.autoSignIn, "IDENTITY_CHANGED")
        return previous?.copyOf()
    }

    companion object {
        fun encode(choice: LaunchChoice, continuity: ByteArray?): ByteArray = with(choice) {
            Cbor.encode(listOf(
                siteKey.unhex(48), account.unhex(), device.unhex(), fingerprint.unhex(48),
                enabled, avatar?.revision, avatar?.png, continuity?.bytes(32),
            ))
        }

        fun decode(data: ByteArray): LaunchRecord {
            val row = Cbor.decode(data).array(8)
            val revision = row[5]?.str()
            val png = row[6]?.bytes()
            val avatar = if (revision != null && png != null) runCatching { SavedAvatar(revision, png) }.getOrNull() else null
            val choice = LaunchChoice(row[0].bytes(48).hex(), row[1].bytes(32).hex(), row[2].bytes(32).hex(),
                row[3].bytes(48).hex(), row[4].bool(), avatar)
            return LaunchRecord(choice, row[7]?.bytes(32))
        }
    }
}

internal data class SavedLogin(
    val site: Site,
    val slot: IdentitySlot,
    val autoSignIn: Boolean,
    val avatarRevision: String? = null,
    val avatarPng: ByteArray? = null,
) {
    fun matches(site: Site, slot: IdentitySlot): Boolean =
        this.site == site && this.slot.sameIdentity(slot)

    override fun equals(other: Any?): Boolean = other is SavedLogin &&
        site == other.site && slot == other.slot && autoSignIn == other.autoSignIn &&
        avatarRevision == other.avatarRevision &&
        (avatarPng === other.avatarPng || (avatarPng != null && other.avatarPng != null && avatarPng.contentEquals(other.avatarPng)))

    override fun hashCode(): Int {
        var r = site.hashCode()
        r = 31 * r + slot.hashCode()
        r = 31 * r + autoSignIn.hashCode()
        r = 31 * r + (avatarRevision?.hashCode() ?: 0)
        r = 31 * r + (avatarPng?.contentHashCode() ?: 0)
        return r
    }
}

internal fun resolveSavedLogin(
    lastSite: Site?,
    sites: List<Site>,
    pinFloor: Long,
    index: AccountIndex?,
    launch: LaunchChoice?,
    isValidPng: (ByteArray) -> Boolean,
): SavedLogin? {
    if (lastSite == null || launch == null || pinFloor <= 0L || lastSite !in sites) return null
    if (index == null || index.attempt != null || index.pickup != null) return null
    val choice = index.choices.singleOrNull { it.id == launch.account } ?: return null
    val active = choice.active ?: return null
    if (choice.pending != null || index.selected != active.account || !launch.matches(lastSite, active)) return null
    val png = launch.validatedAvatar(lastSite, active, isValidPng)
    return SavedLogin(lastSite, active, launch.enabled, if (png != null) launch.avatar?.revision else null, png)
}

/**
 * Only an untouched cold launch may attempt the saved conditional sign-in once within a short window.
 * A protocol link, user interaction, or clock error permanently disarms it for this process.
 */
internal class LaunchLoginGate {
    private var armed = true
    private var openedAt: Long? = null

    val isArmed get() = armed

    fun disarm() { armed = false }

    fun onClock(invalid: Boolean) {
        if (invalid) disarm()
    }

    fun take(nowMs: Long, ready: Boolean): Boolean {
        if (!armed) return false
        val start = openedAt ?: nowMs.also { openedAt = it }
        val elapsed = nowMs - start
        if (elapsed < 0L || elapsed >= 10_000L) {
            disarm()
            return false
        }
        if (!ready) return false
        disarm()
        return true
    }

    companion object {
        /** Newly selected identities default to ON; re-selecting the saved identity preserves its opt-out. */
        fun defaultFor(site: Site, slot: IdentitySlot, saved: SavedLogin?): Boolean =
            saved == null || !saved.matches(site, slot) || saved.autoSignIn
    }
}

internal data class ReceiptKey(
    val siteKey: String,
    val account: String,
    val fingerprint: String,
    val request: String,
) {
    companion object {
        fun forSlot(site: Site, slot: IdentitySlot): ReceiptKey? {
            val request = slot.application?.id ?: return null
            return ReceiptKey(site.key, slot.account, slot.fingerprint, request)
        }
        fun forReceipt(site: Site, receipt: Receipt): ReceiptKey =
            ReceiptKey(site.key, receipt.account, receipt.fingerprint, receipt.id)
    }
}

/** The specific paired device the user chose, pinned across the system unlock prompt. */
internal class PairedLogin(
    val site: Site, private val previous: AccountChoice?, private val attempt: PairingAttempt, val slot: IdentitySlot,
) {
    fun check(currentSite: Site, index: AccountIndex) {
        val currentChoice = index.choices.singleOrNull { it.id == index.selected }
        val saved = attempt.savedIn(index.choices)
        verify(currentSite == site && index.attempt == attempt && index.pickup == null &&
            index.selected == previous?.id &&
            sameChoice(currentChoice, previous) &&
            saved != null && saved.sameIdentity(slot), "IDENTITY_CHANGED")
    }

    private fun sameChoice(a: AccountChoice?, b: AccountChoice?): Boolean {
        if (a == null || b == null) return a === b
        val sameActive = (a.active == null && b.active == null) ||
            (a.active != null && b.active != null && a.active.sameIdentity(b.active))
        val samePending = (a.pending == null && b.pending == null) ||
            (a.pending != null && b.pending != null && a.pending.sameIdentity(b.pending))
        return a.id == b.id && sameActive && samePending
    }
}

internal data class PairingAttempt(val account: String, val device: String) {
    companion object {
        fun checked(issuer: DeviceRef, child: String, history: History): PairingAttempt {
            verify(entryIDPattern.matches(child) && issuer.id != child, "IDENTITY_CHANGED")
            verify(!history.denies(issuer.id) && !history.denies(child), "IDENTITY_BLACKLISTED")
            return PairingAttempt(issuer.account, child)
        }
    }
    // A registration or recovery for the same account is never a pairing candidate.
    fun savedIn(choices: List<AccountChoice>): IdentitySlot? {
        val choice = choices.singleOrNull { it.id == account } ?: return null
        return listOfNotNull(choice.pending, choice.active).singleOrNull {
            it.application == null && it.device == device
        }
    }
}

internal class AccountIndex(
    val choices: List<AccountChoice>,
    persisted: String?,
    val attempt: PairingAttempt?,
    val pickup: PairingPickupSummary? = null,
) {
    init { verify(choices.distinctBy { it.id }.size == choices.size) }
    // A stale selection must not silently move an unlock to another account.
    val selected = choices.singleOrNull { it.id == persisted }?.id

    fun withoutReminder(expected: PairingAttempt, saved: IdentitySlot?): AccountIndex {
        val currentSaved = expected.savedIn(choices)
        val sameSaved = (currentSaved == null && saved == null) ||
            (currentSaved != null && saved != null && currentSaved.sameIdentity(saved))
        verify(pickup == null && attempt == expected && sameSaved, "IDENTITY_CHANGED")
        return AccountIndex(choices, selected, null, null)
    }

    fun recoverySlot(expected: DeviceRef): IdentitySlot? {
        if (selected != expected.account) return null
        val active = choices.singleOrNull { it.id == selected }?.active ?: return null
        // Promotion keeps the original request ID and purpose as authenticated data
        // for the sealed key. Only a pending slot submits that form on unlock.
        return active.takeIf { !it.pending && it.application?.correcting != true && it.matches(expected) }
    }

    fun activeForRecovery(expected: DeviceRef): IdentitySlot = recoverySlot(expected) ?: invalid("IDENTITY_CHANGED")
}

private fun shortAccountId(id: String): String =
    if (id.length < 18) id else "${id.take(8)}…${id.takeLast(8)}"
