package cn.youzifeile.chirp.data

internal data class IdentitySlot(
    val account: String, val device: String, val fingerprint: String, val application: ApplicationRecord?,
    val pending: Boolean,
) {
    fun matches(ref: DeviceRef) = ref.account == account && ref.id == device && ref.fingerprint == fingerprint
}

internal data class AccountChoice(val id: String, val active: IdentitySlot?, val pending: IdentitySlot?) {
    init {
        verify(active != null || pending != null)
        if (active != null) verify(!active.pending && active.account == id)
        if (pending != null) verify(pending.pending && pending.account == id && pending.device != active?.device)
    }
}

/** The specific paired device the user chose, pinned across the system unlock prompt. */
internal class PairedLogin(
    val site: Site, private val previous: AccountChoice?, val attempt: PairingAttempt, val slot: IdentitySlot,
) {
    fun check(currentSite: Site, index: AccountIndex) {
        verify(currentSite == site && index.attempt == attempt && index.selected == previous?.id &&
            index.choices.singleOrNull { it.id == index.selected } == previous &&
            attempt.savedIn(index.choices) == slot, "IDENTITY_CHANGED")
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

internal class AccountIndex(val choices: List<AccountChoice>, persisted: String?, val attempt: PairingAttempt?) {
    init { verify(choices.distinctBy { it.id }.size == choices.size) }
    // A stale selection must not silently move an unlock to another account.
    val selected = choices.singleOrNull { it.id == persisted }?.id

    fun withoutReminder(expected: PairingAttempt, saved: IdentitySlot?): AccountIndex {
        verify(attempt == expected && expected.savedIn(choices) == saved, "IDENTITY_CHANGED")
        return AccountIndex(choices, selected, null)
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
