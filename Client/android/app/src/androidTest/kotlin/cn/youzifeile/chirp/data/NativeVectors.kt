package cn.youzifeile.chirp.data

/** Shared between the desktop JNI test and the packaged native-library instrumentation test. */
internal fun checkIdentityVector(bytes: ByteArray) {
    val fields = Cbor.decode(bytes).array(15)
    val site = Site("https://fixture.test:443", "09".repeat(32), "00".repeat(48))
    NativeCore(site).use { core ->
        val root = core.call(Op.SIGN_PUBLIC, ByteArray(32) { 3 }).hex()
        val first = DeviceBundle("04".repeat(32), root, listOf(fields[2].bytes()))
        val second = DeviceBundle(first.account, root, listOf(fields[2].bytes(), fields[3].bytes()))
        check(first.verifyWith(core).id == "05".repeat(32))
        check(second.verifyWith(core).id == "06".repeat(32))
        core.call(Op.VERIFY_REVOKE, first.wire, second.wire, fields[4].bytes())
        core.call(Op.RESTORE, "chirpkey".utf8(), "fixture password".utf8(), fields[9].bytes()).using {
            check(it.contentEquals(ByteArray(32) { 3 } + ByteArray(32) { 32 } + ByteArray(32) { 4 }))
        }
        val wrong = fields[3].bytes().copyOf().apply { this[lastIndex] = last().inc() }
        val result = runCatching {
            DeviceBundle(first.account, root, listOf(fields[2].bytes(), wrong)).verifyWith(core)
        }
        check(result.exceptionOrNull() is ChirpException)
    }
}
