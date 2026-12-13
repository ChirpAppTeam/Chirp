package cn.youzifeile.chirp.ui

import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupRecheckTest {
    @Test fun theSameScreenStillHasToReopenAndDecryptTheExactExport() = runBlocking {
        val site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val recheck = BackupRecheck()
        try {
            NativeCore(site).use { core ->
                val input = "一次性测试口令 · local sample".utf8()
                Enrollment.register(core, "云", input).use { enrollment ->
                    val device = enrollment.device
                    val form = SetupState(device.ref, checkNotNull(device.application), false, false, null)
                    recheck.bind(form, input)
                    input.fill(0)
                    val exported = form.copy(exported = true)
                    val other = exported.copy(request = form.request.copy(id = "eb".repeat(32)))
                    assertTrue(recheck.matches(exported))
                    for (invalid in listOf(form, other, exported.copy(checked = true))) {
                        assertThrows(ChirpException::class.java) { recheck.copyFor(invalid) }
                    }
                    val original = checkNotNull(enrollment.backup)
                    fixtureFile(".chirpkey") { document, uri ->
                        original.copyOf().using { changed ->
                            changed[0] = (changed[0].toInt() xor 1).toByte()
                            resolver.saveDocument(uri, changed)
                        }
                        resolver.readBackup(uri).using { file ->
                            recheck.copyFor(exported).using { pass ->
                                val rejected = assertThrows(ChirpException::class.java) { enrollment.readBack(core, file, pass) }
                                assertEquals("BACKUP_MISMATCH", rejected.code)
                            }
                        }
                        assertFalse(enrollment.checked)
                        // Re-export must replace the entire file, including stale trailing bytes.
                        document.appendBytes(ByteArray(4097))
                        resolver.saveDocument(uri, original)
                        assertEquals(original.size.toLong(), document.length())
                        resolver.readBackup(uri).using { file ->
                            recheck.copyFor(exported).using { pass -> enrollment.readBack(core, file, pass) }
                        }
                    }
                    assertTrue(enrollment.checked)
                    recheck.clear()
                    assertFalse(recheck.matches(exported))
                    recheck.close()
                    // A late registration callback must not restore a discarded credential.
                    recheck.bind(form, ByteArray(32))
                    assertFalse(recheck.matches(exported))
                }
            }
        } finally {
            recheck.close()
        }
    }
}
