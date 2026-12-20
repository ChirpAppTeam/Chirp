package cn.youzifeile.chirp.data

import java.io.EOFException
import java.io.InputStream

internal const val DIRECTORY_BYTES = 8 * 1024 * 1024
private const val ITEM_BYTES = 4096
private const val PART_DEVICES = 32
private const val MAX_ACCOUNTS = 2048
private const val MAX_DEVICES = 8192
private const val MAX_PARTS = 2304

internal class StatusAccount(val account: String, val root: String, val devices: List<String>)

/** One finite snapshot. Only EOF after the matching end item can release the targets. */
internal fun readDirectory(
    input: InputStream, own: DeviceRef, contentLength: Long? = null, checkActive: () -> Unit = {},
): List<StatusAccount> {
    val budget = Cbor.Budget(ITEM_BYTES, DIRECTORY_BYTES, PART_DEVICES, "DIRECTORY_LIMIT")
    val targets = mutableListOf<StatusAccount>()
    val seen = mutableSetOf<String>()
    var devices = mutableListOf<String>()
    var snapshot: ByteArray? = null
    var parts = 0
    var self = false
    try {
        while (true) {
            checkActive()
            val item = Cbor.read(input, budget).obj()
            val token = item.bin("snapshot", 32)
            if (snapshot == null) snapshot = token
            verify(snapshot.contentEquals(token))
            val index = item.long("index")
            verify(index <= MAX_PARTS, "DIRECTORY_LIMIT")
            when (item.text("kind")) {
                "end" -> {
                    val accounts = item.long("accounts")
                    val count = item.long("devices")
                    verify(accounts <= MAX_ACCOUNTS && count <= MAX_DEVICES, "DIRECTORY_LIMIT")
                    verify(item.size == 5 && self && index == parts.toLong() &&
                        accounts == targets.size.toLong() && count == seen.size.toLong())
                    // Probe exactly one byte. A reset or timeout here is still a transport failure.
                    if (input.read() != -1) invalid(if (budget.remaining == 0) "DIRECTORY_LIMIT" else "DIRECTORY_INVALID")
                    verify(contentLength == null || contentLength == (DIRECTORY_BYTES - budget.remaining).toLong())
                    checkActive()
                    return targets
                }
                "account" -> verify(item.size == 7)
                else -> invalid()
            }
            val ids = item.items("devices")
            verify(parts < MAX_PARTS && seen.size + ids.size <= MAX_DEVICES, "DIRECTORY_LIMIT")
            verify(index == parts.toLong() && ids.isNotEmpty())
            val account = item.bin("account", 32).hex()
            val root = item.bin("root", 2592).hex()
            val last = targets.lastOrNull()
            // Fixed-length lowercase hex preserves the unsigned byte ordering.
            if (last == null || last.account < account) {
                verify(targets.size < MAX_ACCOUNTS, "DIRECTORY_LIMIT")
                devices = mutableListOf()
                targets.add(StatusAccount(account, root, devices))
            } else {
                verify(account == last.account && last.root == root && devices.size % PART_DEVICES == 0)
            }
            verify(item.long("offset") == devices.size.toLong())
            for (raw in ids) {
                val id = raw.bytes(32).hex()
                verify(seen.add(id) && (devices.isEmpty() || devices.last() < id))
                if (id == own.id) {
                    verify(account == own.account)
                    verify(root == own.root, "IDENTITY_CHANGED")
                    self = true
                }
                devices.add(id)
            }
            parts++
        }
    } catch (_: EOFException) {
        invalid("DIRECTORY_INVALID")
    } catch (e: ChirpException) {
        if (e.code == "INVALID_RESPONSE") invalid("DIRECTORY_INVALID")
        throw e
    }
}
