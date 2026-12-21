package cn.youzifeile.chirp.data

internal data class SeenDevice(val account: String, val id: String, val fingerprint: String)
internal data class TrustUsage(
    val version: Long, val used: Int, val devices: List<SeenDevice>, val reclaimable: Int = 0,
) {
    // Measure all eligible records together. Siblings may share an account root.
    // This read-only estimate never becomes a pending deletion confirmation.
    fun measured(snapshot: TrustSnapshot, owner: DeviceRef): TrustUsage = if (devices.isEmpty()) this
        else copy(reclaimable = snapshot.preview(owner, this, devices).released)
}
internal class ForgetPreview(
    val version: Long, selected: List<SeenDevice>, val released: Int, val lostRoots: Set<String>,
) {
    val selected: List<SeenDevice> = java.util.Collections.unmodifiableList(selected.toList())
}

internal fun TrustSnapshot.usage(
    owner: DeviceRef, directory: Directory, removed: Map<String, String>, busy: Set<String>,
): TrustUsage {
    val devices = buildList {
        for ((account, row) in book.accounts) {
            if (account == owner.account) continue
            var checkedRoot: String? = null
            for ((id, device) in row.devices) {
                if (id == owner.id || device.state != TrustState.Seen || id in busy || id in removed ||
                    id in directory.blocked || id in directory.conflicts) continue
                val ref = directory.allowed[id]?.ref ?: continue
                if (ref.account != account || ref.id != id || ref.fingerprint != device.certHash) continue
                if (checkedRoot != ref.root) {
                    if (!book.matchesRoot(account, ref.root)) continue
                    checkedRoot = ref.root
                }
                add(SeenDevice(account, id, ref.fingerprint))
            }
        }
    }
    return TrustUsage(version, used, devices)
}

/** Only apply the exact reviewed rows. Never infer that all siblings were selected. */
internal fun TrustBook.forget(usage: TrustUsage, selection: List<SeenDevice>): TrustBook {
    val eligible = usage.devices.toHashSet()
    verify(selection.isNotEmpty() && selection.all { eligible.remove(it) }, "TRUST_CHANGED")
    val next = accounts.toMutableMap()
    for ((account, rows) in selection.groupBy { it.account }) {
        val old = accounts[account] ?: invalid("TRUST_CHANGED")
        val devices = old.devices.toMutableMap()
        for (row in rows) {
            val device = devices.remove(row.id)
            verify(device?.state == TrustState.Seen && device.certHash == row.fingerprint, "TRUST_CHANGED")
        }
        if (devices.isEmpty()) next.remove(account) else next[account] = old.copy(devices = devices)
    }
    return TrustBook(next)
}

internal fun TrustSnapshot.preview(owner: DeviceRef, usage: TrustUsage, selection: List<SeenDevice>): ForgetPreview {
    verify(version == usage.version, "TRUST_CHANGED")
    val selected = selection.toList()
    val next = book.forget(usage, selected)
    val remaining = next.encode(owner).using { it.size }
    return ForgetPreview(version, selected, used - remaining, book.accounts.keys - next.accounts.keys)
}
