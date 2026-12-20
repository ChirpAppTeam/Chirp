package cn.youzifeile.chirp.data

import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.EOFException
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

internal object DirectoryVector {
    val json = Json.parseToJsonElement(vector("room-security-v1/directory.json").textUtf8()).jsonObject
    val items = json.getValue("items_hex").jsonArray.map { it.jsonPrimitive.content.hexToByteArray() }
    val wire = items.reduce(ByteArray::plus)
    val own = DeviceRef(hexId(0xa1), hexId(0x72, 2592), hexId(33), hexId(1, 48))
}

class DirectoryTest {
    private val own = DirectoryVector.own
    private val wire = DirectoryVector.wire
    private val first = Cbor.decode(DirectoryVector.items[0]).obj()
    private val second = Cbor.decode(DirectoryVector.items[1]).obj()
    private val end = Cbor.decode(DirectoryVector.items[2]).obj()
    private val early = own.copy(id = hexId(1))
    private val one = end + fields("index" to 1, "devices" to 32)
    private val other = second + fields("account" to hexId(0xb1).unhex(), "offset" to 0)
    private val two = end + fields("accounts" to 2)
    private fun seq(vararg rows: Fields) = rows.map { Cbor.encode(it) }.reduce(ByteArray::plus)

    @Test fun sharedVectorIsOneAccountEvenWithOneByteReads() {
        val json = DirectoryVector.json
        assertEquals(listOf(3812, 2758, 80), json.getValue("item_bytes").jsonArray.map { it.jsonPrimitive.int })
        assertEquals(6650, json.getValue("total_bytes").jsonPrimitive.int)
        assertEquals(6650, wire.size)
        assertArrayEquals(wire, seq(first, second, end))
        val input = object : ByteArrayInputStream(wire) {
            override fun read(buf: ByteArray, off: Int, len: Int) = super.read(buf, off, minOf(1, len))
        }
        val account = readDirectory(input, own).single()
        assertEquals(own.account, account.account)
        assertEquals(own.root, account.root)
        assertEquals((1..33).map { hexId(it) }, account.devices)
        val bad = mapOf(
            "append_00" to (wire + 0), "drop_end" to seq(first, second),
            "truncate_end" to wire.copyOf(wire.size - 1), "swap_parts" to seq(second, first, end),
            "part_33_devices" to seq(first + fields("devices" to first.items("devices") + own.id.unhex())),
        )
        val expected = json.getValue("negative").jsonObject
        assertEquals(expected.keys, bad.keys)
        for ((name, data) in bad) rejects(expected.getValue(name).jsonPrimitive.content) {
            readDirectory(data.inputStream(), own)
        }
    }

    @Test fun strictShapeOrderingIdentityAndEnd() {
        val ids = first.items("devices")
        val oneDevice = one + fields("devices" to 1)
        for (bad in listOf(
            byteArrayOf(), seq(end + fields("index" to 0, "accounts" to 0, "devices" to 0)),
            Cbor.encode(listOf(first)), seq(first, end), seq(first - "index", one), seq(first - "offset", one),
            seq(first + fields("other" to 0), one), seq(first + fields("kind" to "accounts"), one),
            seq(first + fields("offset" to "0"), one), seq(first + fields("index" to false), one),
            byteArrayOf(0xb8.toByte(), 7) + wire.copyOfRange(1, wire.size), byteArrayOf(0xc1.toByte()) + wire,
            seq(first, second + fields("index" to 0), end), seq(first, second + fields("snapshot" to ByteArray(32)), end),
            seq(first + fields("snapshot" to ByteArray(31)), one), seq(first + fields("account" to ByteArray(31)), one),
            seq(first + fields("account" to ByteArray(32)), one), seq(first + fields("root" to ByteArray(48)), one),
            seq(first + fields("devices" to ids.takeLast(1)), oneDevice),
            seq(first, second + fields("devices" to listOf(ByteArray(31))), end),
            seq(first, second + fields("devices" to emptyList<Any>()), end + fields("devices" to 32)),
            seq(first, second + fields("root" to ByteArray(2592)), end),
            seq(first, second + fields("offset" to 31), end),
            seq(first + fields("devices" to ids.take(1)), second + fields("offset" to 1), end + fields("devices" to 2)),
            seq(first, other + fields("account" to ByteArray(32)), two),
            seq(first, other + fields("devices" to ids.take(1)), two),
            seq(first, second + fields("devices" to ids.takeLast(1)), end),
            seq(first, second + fields("devices" to listOf(ByteArray(32))), end),
            seq(first + fields("devices" to ids.reversed()), one),
            seq(first, one + fields("snapshot" to ByteArray(32))), seq(first, one + fields("index" to 2)),
            seq(first, one + fields("kind" to "done")), seq(first, one + fields("devices" to 1)),
            seq(first, one + fields("accounts" to 2)), seq(first, one + fields("extra" to 1)),
            seq(first, one - "devices"), seq(first, one, one), seq(first) + byteArrayOf(0x5a, 0),
            wire + 0x5a.toByte(),
        )) rejects("DIRECTORY_INVALID") { readDirectory(bad.inputStream(), early) }
        rejects("IDENTITY_CHANGED") { readDirectory(wire.inputStream(), own.copy(root = alice.root)) }
        rejects("DIRECTORY_LIMIT") { readDirectory(Cbor.encode(listOf(first, second)).inputStream(), own) }
    }

    @Test fun chargePartialHeadersAndRefuseOversizeBeforeAllocation() {
        val short = Cbor.Budget(4096, 10, 32, "DIRECTORY_LIMIT")
        assertThrows(EOFException::class.java) { Cbor.read(byteArrayOf(0x5a, 0).inputStream(), short) }
        assertEquals(8, short.remaining)
        for (bad in listOf("5a7fffffff", "5bffffffffffffffff", "9a7fffffff", "9821", "590ffe")) {
            rejects("DIRECTORY_LIMIT") { readDirectory(bad.hexToByteArray().inputStream(), own) }
        }
        val full = Cbor.encode(ByteArray(4093))
        assertEquals(4096, full.size)
        val budget = Cbor.Budget(4096, 8 * 1024 * 1024, 32, "DIRECTORY_LIMIT")
        repeat(2048) { assertEquals(4093, Cbor.read(full.inputStream(), budget).bytes().size) }
        assertEquals(0, budget.remaining)
        rejects("DIRECTORY_LIMIT") { Cbor.read(byteArrayOf(0).inputStream(), budget) }
        assertEquals(257 * 1024, Cbor.LIMIT)
        for ((key, count) in listOf("index" to 2305, "accounts" to 2049, "devices" to 8193)) {
            rejects("DIRECTORY_LIMIT") { readDirectory(seq(first, one + fields(key to count)).inputStream(), early) }
        }
    }

    @Test fun actualCountBoundariesAndSinglePacketCliff() {
        fun id(i: Int) = ByteArray(24) + i.toLong().be()
        val me = own.copy(account = id(0).hex(), id = id(0).hex())
        fun parse(accounts: Int, devices: Int): List<StatusAccount> {
            val out = ByteArrayOutputStream()
            var index = 0
            repeat(accounts) { i ->
                for (offset in 0 until devices step 32) {
                    val group = (offset until minOf(devices, offset + 32)).map { id(i * devices + it) }
                    out.write(seq(first + fields("account" to id(i), "index" to index++, "offset" to offset, "devices" to group)))
                }
            }
            out.write(seq(end + fields("index" to index, "devices" to accounts * devices, "accounts" to accounts)))
            if (accounts >= 97) assertTrue(out.size() > Cbor.LIMIT)
            return readDirectory(out.toByteArray().inputStream(), me)
        }
        for (accounts in listOf(97, 98, 100)) assertEquals(accounts, parse(accounts, 1).size)
        val maximum = parse(2048, 4)
        assertEquals(2048, maximum.size)
        assertEquals(8192, maximum.sumOf { it.devices.size })
        rejects("DIRECTORY_LIMIT") { parse(2049, 1) }
        rejects("DIRECTORY_LIMIT") { parse(1, 8193) }
    }

    @Test fun partialOrDisappearingTargetsNeverReachAChallengeOrHistory() = runTest {
        val records = MemoryRecords()
        val pins = Pins(records)
        pins.remember(fixture, 7)
        var reply = wire
        val api = TestGateway { path, _, _ ->
            assertEquals("/status/targets", path)
            Reply(200, reply)
        }
        val authority = Authority(api, pins, { 0 })
        for (bad in listOf(seq(first), wire + 0, wire.copyOf(wire.size - 1))) {
            reply = bad
            rejects("DIRECTORY_INVALID") { authority.inspect(own, null) { error("unexpected sync") } }
        }
        reply = wire
        val missing = bob.copy(id = hexId(34))
        val peer = Authorized(missing, DeviceBundle(bob.account, bob.root, emptyList()))
        val old = Directory(mapOf(missing.id to peer), 1234, 5678)
        for (previous in listOf(old, old.restrict(setOf(bob.account), emptySet()))) {
            rejects("DIRECTORY_INVALID") { authority.inspect(own, previous) { error("unexpected sync") } }
            assertEquals(1234L, previous.until)
            assertEquals(5678L, previous.wallUntilMs)
        }
        assertEquals(History(), pins.history(fixture, own.account))
        assertEquals(1, records.values.size)
    }
}
