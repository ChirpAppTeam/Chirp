package cn.youzifeile.chirp.data

import kotlinx.coroutines.channels.ReceiveChannel
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import okhttp3.OkHttpClient
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals

internal fun hexId(b: Int, size: Int = 32) = ByteArray(size) { b.toByte() }.hex()
internal val fixture = Site("https://fixture.test:443", hexId(9), hexId(1, 48))
internal val alice = DeviceRef(hexId(4), hexId(3, 2592), hexId(5), hexId(6, 48))
internal val bob = DeviceRef(hexId(7), hexId(8, 2592), hexId(9), hexId(10, 48))

internal fun vector(name: String) = checkNotNull(Site::class.java.getResourceAsStream("/$name")).use { it.readBytes() }

internal fun samples(name: String) = Json.parseToJsonElement(vector("$name.json").textUtf8()).jsonObject.mapValues {
    val bytes = it.value.jsonPrimitive.content.hexToByteArray()
    Cbor.decode(bytes).obj().also { obj -> assertArrayEquals(it.key, bytes, Cbor.encode(obj)) }
}

internal inline fun rejects(code: String = "INVALID_RESPONSE", action: () -> Unit) {
    val failure = try {
        action()
        throw AssertionError("Expected $code")
    } catch (e: ChirpException) { e }
    assertEquals(code, failure.code)
}

internal class MemoryRecords : Records {
    val values = mutableMapOf<String, ByteArray>()
    override suspend fun get(key: String) = values[key]?.copyOf()
    override suspend fun set(key: String, value: ByteArray?) {
        if (value == null) values.remove(key) else values[key] = value.copyOf()
    }
}

internal class TestGateway(
    override val generation: Long = 7,
    override val site: Site = fixture,
    private val invoke: suspend (String, ByteArray, String?) -> Reply = { path, _, _ -> error(path) },
) : Gateway {
    override val core: NativeCore get() = error("Native operations belong in the interop suite")
    override val outer: OkHttpClient get() = error("Unexpected external request")
    override val isOpen = true
    override val onlineExpiry = Long.MAX_VALUE
    override suspend fun statusTargets(own: DeviceRef) =
        readDirectory(invoke("/status/targets", Cbor.encode(fields()), null).checked().bytes().inputStream(), own)
    override suspend fun request(path: String, wire: ByteArray, intent: String?) = invoke(path, wire, intent)
    override suspend fun events(path: String, body: Fields, receive: suspend (Fields) -> Unit): Nothing = error(path)
    override suspend fun signal(room: String, entry: String, offer: ByteArray?, outgoing: ReceiveChannel<ByteArray>,
                                receive: (ByteArray) -> Unit): Unit = error(room)
}
