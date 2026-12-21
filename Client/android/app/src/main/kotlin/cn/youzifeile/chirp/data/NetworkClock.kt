package cn.youzifeile.chirp.data

import android.content.Context
import android.net.ConnectivityManager
import android.net.DnsResolver
import android.net.Network
import android.os.Build
import android.os.CancellationSignal
import android.os.SystemClock
import java.io.IOException
import java.net.InetAddress
import java.net.InetSocketAddress
import java.nio.ByteBuffer
import java.nio.channels.DatagramChannel
import kotlin.coroutines.resume
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.asExecutor
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.firstOrNull
import kotlinx.coroutines.launch
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

internal enum class ClockStatus { Checking, Ready, OutOfSync, Unavailable }

internal data class ClockReading(
    val status: ClockStatus = ClockStatus.Checking,
    val offsetMillis: Long = 0,
    val canRetry: Boolean = false,
) {
    val ready get() = status == ClockStatus.Ready
}

internal data class NetworkTimeSample(val utcMillis: Long, val elapsedMillis: Long, val roundTripMillis: Long) {
    fun utcAt(elapsed: Long) = utcMillis + (elapsed - elapsedMillis)
}

// The task's main dispatcher owns the reference. Only elapsed time advances it, including during sleep.
internal class NetworkClock(
    private val wallMillis: () -> Long = System::currentTimeMillis,
    private val elapsedMillis: () -> Long = SystemClock::elapsedRealtime,
    private val query: suspend () -> NetworkTimeSample?,
) {
    private var reference: NetworkTimeSample? = null
    private var lastAttempt: Long? = null
    private var measuring = false
    private var lastAttemptSucceeded = false

    fun read(): ClockReading {
        val now = elapsedMillis()
        val canRetry = !measuring && due(now, MANUAL_RETRY_MS)
        reference?.let { sample ->
            if (now - sample.elapsedMillis < REFERENCE_LIFETIME_MS) {
                val offset = wallMillis() - sample.utcAt(now)
                return if (offset in -TOLERANCE_MS..TOLERANCE_MS) ClockReading(ClockStatus.Ready)
                else ClockReading(ClockStatus.OutOfSync, offset, canRetry)
            }
        }
        return if (measuring || lastAttempt == null) ClockReading()
        else ClockReading(ClockStatus.Unavailable, canRetry = canRetry)
    }

    private fun due(now: Long, interval: Long) = lastAttempt?.let { now - it >= interval } ?: true

    suspend fun check(manual: Boolean, publish: (ClockReading) -> Unit) {
        val now = elapsedMillis()
        val interval = if (manual) MANUAL_RETRY_MS else if (lastAttemptSucceeded) REFRESH_MS else RETRY_MS
        if (!measuring && due(now, interval)) {
            measuring = true
            val previousAttempt = lastAttempt
            lastAttempt = now
            try {
                publish(read())
                val sample = try { query() }
                catch (cancelled: CancellationException) {
                    // A suspended Activity did not complete a measurement. Retry on its next resume.
                    lastAttempt = previousAttempt
                    throw cancelled
                }
                catch (_: Exception) { null }
                lastAttemptSucceeded = sample != null
                if (sample != null) reference = sample
            } finally {
                measuring = false
            }
        }
        publish(read())
    }

    private companion object {
        // Match the clock tolerance used before native protocol operations.
        const val TOLERANCE_MS = 2_000L
        const val REFRESH_MS = 10 * 60_000L
        const val REFERENCE_LIFETIME_MS = 15 * 60_000L
        const val RETRY_MS = 60_000L
        const val MANUAL_RETRY_MS = 16_000L
    }
}

internal object NtpTime {
    private val servers = listOf("time.windows.com", "ntp.aliyun.com", "time.cloudflare.com")
    private const val TIMEOUT_MS = 4_000L

    suspend fun query(context: Context): NetworkTimeSample? = withContext(Dispatchers.IO) {
        val network = context.getSystemService(ConnectivityManager::class.java).activeNetwork
            ?: return@withContext null
        @Suppress("DEPRECATION")
        val resolver = if (Build.VERSION.SDK_INT >= 37) DnsResolver(context, null) else DnsResolver.getInstance()
        firstValid { host ->
            val address = resolver.resolve(network, host) ?: return@firstValid null
            runInterruptible { exchange(InetSocketAddress(address, 123), network, SystemClock::elapsedRealtime) }
        }
    }

    // One deadline covers DNS and UDP for all three sources. firstOrNull cancels the
    // remaining resolver callbacks and interruptible socket reads as soon as one succeeds.
    internal suspend fun firstValid(probe: suspend (String) -> NetworkTimeSample?): NetworkTimeSample? =
        withTimeoutOrNull(TIMEOUT_MS) {
            channelFlow {
                for (host in servers) launch {
                    val sample = try { probe(host) }
                    catch (_: IOException) { null }
                    catch (_: SecurityException) { null }
                    catch (_: IllegalArgumentException) { null } // Network lost during DNS.
                    if (sample != null) send(sample)
                }
            }.firstOrNull()
        }

    private suspend fun DnsResolver.resolve(network: Network, host: String): InetAddress? = suspendCancellableCoroutine { result ->
        val signal = CancellationSignal()
        result.invokeOnCancellation { signal.cancel() }
        query(network, host, DnsResolver.FLAG_EMPTY, Dispatchers.IO.asExecutor(), signal,
            object : DnsResolver.Callback<List<InetAddress>> {
                override fun onAnswer(answer: List<InetAddress>, rcode: Int) =
                    result.resume(if (rcode == 0) answer.firstOrNull() else null)
                override fun onError(error: DnsResolver.DnsException) = result.resume(null)
            })
    }

    internal fun exchange(address: InetSocketAddress, network: Network? = null, elapsedMillis: () -> Long): NetworkTimeSample? =
        DatagramChannel.open().use { socket ->
            network?.bindSocket(socket.socket())
            socket.connect(address)
            val nonce = randomBytes(8)
            val request = ByteArray(48)
            request[0] = 0x23 // NTPv4 client mode. The server echoes the transmit nonce as its origin.
            nonce.copyInto(request, 40)
            val response = ByteBuffer.allocate(512)
            val start = elapsedMillis()
            socket.write(ByteBuffer.wrap(request))
            socket.read(response)
            val end = elapsedMillis()
            val roundTrip = end - start
            response.flip()
            estimateUtc(response, nonce, roundTrip)?.let { NetworkTimeSample(it, end, roundTrip) }
        }

    internal fun estimateUtc(reply: ByteBuffer, nonce: ByteArray, roundTrip: Long): Long? {
        if (reply.limit() < 48 || nonce.size != 8 || roundTrip !in 0..TIMEOUT_MS) return null
        val header = reply.get(0).toInt() and 0xff
        if ((header and 7) != 4 || ((header ushr 3) and 7) !in 3..4 || header ushr 6 == 3 ||
            reply.get(1).toInt() !in 1..15 || nonce.indices.any { reply.get(24 + it) != nonce[it] }) return null
        val received = timestamp(reply, 32) ?: return null
        val sent = timestamp(reply, 40) ?: return null
        // Compare the exact 32.32 timestamps first. Rounding each to milliseconds
        // would accept a reversed server interval or an impossible transit time.
        if (sent < received) return null
        val processing = sent - received
        val roundTripUnits = roundTrip shl 32
        if (processing > (roundTripUnits / 1000).toULong()) return null
        val transitUnits = roundTripUnits - processing.toLong() * 1000
        val sentFraction = (sent and 0xffff_ffffuL).toLong()
        return (sent shr 32).toLong() * 1000 + ((sentFraction * 1000 + transitUnits / 2) ushr 32)
    }

    private fun timestamp(reply: ByteBuffer, offset: Int): ULong? {
        val bits = reply.getLong(offset).toULong()
        if (bits == 0uL) return null
        // Unfold the 2036 era rollover into 1970–2106 without consulting the clock being checked.
        return bits - (2_208_988_800uL shl 32)
    }
}
