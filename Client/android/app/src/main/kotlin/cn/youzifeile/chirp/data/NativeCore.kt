package cn.youzifeile.chirp.data

import java.io.Closeable
import java.util.concurrent.locks.ReentrantReadWriteLock
import kotlin.concurrent.read
import kotlin.concurrent.write

/** Mirrors ChirpMLSNative.h. Values 55, 56, 61 and 62 are retired. */
internal enum class Op(val id: Int) {
    ACCOUNT_NEW(1), DEVICE_NEW(2), SIGN_PUBLIC(3), KEM_PUBLIC(4), ISSUE(5), VERIFY_DEVICE(6),
    REVOKE(7), VERIFY_REVOKE(8), BACKUP(11), RESTORE(12),
    TLS_START(20), TLS_FEED(21), TLS_DRAIN(22), TLS_SEND(23), TLS_BINDING(24), LOGIN(25),
    TLS_CLOSE(26), VERIFY_STATUS(27), TLS_ONLINE_EXPIRY(28),
    SAS_START(30), SAS_REPLY(31), SAS_RECEIVE(32), SAS_CODE(33), SAS_CONFIRM(34), SAS_FINISH(35),
    SAS_CANCEL(36), CANDIDATE_START(37), CANDIDATE_REPLY(38),
    ROOM_ENTER(40), PAIR_START(41), PAIR_REPLY(42), PAIR_FINISH(43), REMOVE(44), ROOM_LEAVE(45), RETIRE(46),
    PREPARE(50), CONSENT(51), BUILD(52), ACTIVATE(53), DISCARD(54),
    CHAT_TEXT(57), CHAT_FILE(58), CHAT_OPEN(59), VERIFY_READY(60), ROUND_START(63),
    PERMIT_BEGIN(64), PERMIT_FINISH(65), AUTH_BEGIN(66), AUTH_FINISH(67), SWITCH_BEGIN(68), SUSPEND(69),
}

/** Native preparation may run concurrently with permits, chat and transport. Only free needs exclusion. */
internal class NativeCore(val site: Site) : Closeable {
    private val lifetime = ReentrantReadWriteLock()
    @Volatile private var failed = false
    private var pointer = try { create(site.sid.unhex(), site.origin.utf8()) }
        catch (_: IllegalArgumentException) { invalid("INVALID_CODE") }
    private external fun create(sid: ByteArray, origin: ByteArray): Long
    private external fun invokeNative(handle: Long, op: Int, args: Array<out ByteArray>): ByteArray?
    private external fun acquireVoice(handle: Long): Long
    private external fun destroy(handle: Long)

    fun call(operation: Op, vararg args: ByteArray): ByteArray = lifetime.read {
        verify(!failed && pointer != 0L, "NATIVE_CLOSED")
        verify(args.size <= 6 && args.all { it.size <= 256 * 1024 })
        try {
            invokeNative(pointer, operation.id, args) ?: invalid("NATIVE_REJECTED")
        } catch (_: IllegalStateException) {
            failed = true
            invalid("NATIVE_FAILURE")
        }
    }

    fun voiceHandle(): Long = lifetime.read {
        verify(!failed && pointer != 0L, "NATIVE_CLOSED")
        acquireVoice(pointer).also { verify(it != 0L, "NATIVE_FAILURE") }
    }

    override fun close() = lifetime.write {
        if (pointer != 0L) destroy(pointer)
        pointer = 0L
    }

    companion object {
        init { System.loadLibrary("chirp_mls") }
    }
}
