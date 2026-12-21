package cn.youzifeile.chirp.ui

import android.net.Uri
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test

class BackupRecheckTest {
    @Test fun onlyTheSecondDistinctFileForTheCurrentDraftCanStartAutomaticReadBack() {
        val site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
        val recheck = BackupRecheck()
        try {
            NativeCore(site).use { core ->
                generateRecoveryPassword().using { password ->
                    Enrollment.register(core, "云", password).use { enrollment ->
                        val device = enrollment.device
                        val form = SetupState(device.ref, checkNotNull(device.application))
                        recheck.bind(form, password)
                        val key = SavedBackupFile(Uri.parse("content://example.org/key"), "key")
                        val pass = SavedBackupFile(Uri.parse("content://example.org/password"), "password")
                        val firstKey = form.copy(keyFile = key)
                        val firstPass = form.copy(passwordFile = pass)
                        assertFalse(recheck.canReadBackOnSave(firstKey))
                        assertFalse(recheck.canReadBackOnSave(firstPass))
                        val both = firstKey.copy(passwordFile = pass)
                        assertTrue(recheck.canReadBackOnSave(both))
                        assertTrue(recheck.canReadBackOnSave(firstPass.copy(keyFile = key)))
                        assertFalse(recheck.canReadBackOnSave(both.copy(passwordFile = key)))
                        assertFalse(recheck.canReadBackOnSave(both.copy(keyFile = key.copy(uri = null))))
                        assertFalse(recheck.canReadBackOnSave(both.copy(needsManualReadBack = true)))
                        assertFalse(recheck.canReadBackOnSave(both.copy(request = form.request.copy(id = "eb".repeat(32)))))
                        assertFalse(recheck.canReadBackOnSave(both.copy(checked = true)))
                        recheck.clear()
                        assertFalse(recheck.canReadBackOnSave(both))
                    }
                }
            }
        } finally {
            recheck.close()
        }
    }

    @Test fun registrationReadsBackBothSavedFilesAndHandlesMismatchAndLostTempPassword() = runBlocking {
        val site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        val recheck = BackupRecheck()
        try {
            NativeCore(site).use { core ->
                val generated = generateRecoveryPassword()
                assertTrue(isGeneratedPasswordBytes(generated))
                Enrollment.register(core, "云", generated).use { enrollment ->
                    val device = enrollment.device
                    val form = SetupState(device.ref, checkNotNull(device.application))
                    assertFalse(form.exported)
                    assertFalse(form.anySaved)
                    recheck.bind(form, generated)
                    generated.fill(0)
                    assertTrue(recheck.matches(form))
                    val other = form.copy(request = form.request.copy(id = "eb".repeat(32)))
                    assertThrows(ChirpException::class.java) { recheck.copyForPasswordExport(other) }
                    assertThrows(ChirpException::class.java) { recheck.copyForVerify(form) }

                    val original = checkNotNull(enrollment.backup)
                    fixtureFile(".chirpkey") { keyDoc, keyUri ->
                        fixtureFile(".txt") { passDoc, passUri ->
                            // Only saving one file keeps exported = false and blocks verify.
                            val onlyKey = form.copy(keyFile = SavedBackupFile(keyUri, "云_Android.chirpkey"))
                            assertTrue(onlyKey.anySaved)
                            assertFalse(onlyKey.exported)
                            assertThrows(ChirpException::class.java) { recheck.copyForVerify(onlyKey) }

                            val exported = onlyKey.copy(passwordFile = SavedBackupFile(passUri, "云_Android.txt"))
                            assertTrue(exported.exported)
                            for (invalid in listOf(form, other, exported.copy(checked = true))) {
                                assertThrows(ChirpException::class.java) { recheck.copyForVerify(invalid) }
                            }

                            // Save valid 20-byte plain-text password (no BOM, no trailing newline).
                            recheck.copyForPasswordExport(form).using { pass ->
                                resolver.saveDocument(passUri, pass)
                            }
                            assertEquals(GENERATED_PASSWORD_LENGTH.toLong(), passDoc.length())

                            // Corrupted .chirpkey must fail with BACKUP_MISMATCH.
                            original.copyOf().using { changed ->
                                changed[0] = (changed[0].toInt() xor 1).toByte()
                                resolver.saveDocument(keyUri, changed)
                            }
                            resolver.readPasswordFile(passUri).using { pass ->
                                resolver.readBackup(keyUri).using { file ->
                                    val rejected = assertThrows(ChirpException::class.java) {
                                        enrollment.readBack(core, file, pass)
                                    }
                                    assertEquals("BACKUP_MISMATCH", rejected.code)
                                }
                            }
                            assertFalse(enrollment.checked)

                            // Re-exporting .chirpkey must replace stale trailing bytes completely.
                            keyDoc.appendBytes(ByteArray(4097))
                            resolver.saveDocument(keyUri, original)
                            assertEquals(original.size.toLong(), keyDoc.length())

                            // Password file with newline or wrong content must be rejected.
                            val savedPass = resolver.readPasswordFile(passUri)
                            savedPass.using { validPass ->
                                (validPass + "\n".utf8()).using { withNewline ->
                                    resolver.saveDocument(passUri, withNewline)
                                }
                                val badNewline = assertThrows(ChirpException::class.java) {
                                    runBlocking { resolver.readPasswordFile(passUri) }
                                }
                                assertEquals("BACKUP_PASSWORD_MISMATCH", badNewline.code)

                                // Restore exact 20-byte password file.
                                resolver.saveDocument(passUri, validPass)
                            }

                            // Non-content URI (no provider read-back) reports DOCUMENT_UNAVAILABLE.
                            val badUri = assertThrows(ChirpException::class.java) {
                                runBlocking { resolver.readPasswordFile(Uri.parse("file:///nonexistent.txt")) }
                            }
                            assertEquals("DOCUMENT_UNAVAILABLE", badUri.code)

                            // Reading back both actual saved files verifies the exact identity.
                            resolver.readPasswordFile(passUri).using { pass ->
                                recheck.copyForVerify(exported).using { known ->
                                    assertArrayEquals(known, pass)
                                }
                                resolver.readBackup(keyUri).using { file ->
                                    enrollment.readBack(core, file, pass)
                                }
                            }
                            assertTrue(enrollment.checked)

                            // Activity recreation clears transient password; exporting password again
                            // fails with BACKUP_PASSWORD_LOST, while both saved files remain recoverable.
                            recheck.clear()
                            assertFalse(recheck.matches(exported))
                            val lost = assertThrows(ChirpException::class.java) { recheck.copyForPasswordExport(form) }
                            assertEquals("BACKUP_PASSWORD_LOST", lost.code)
                            resolver.readPasswordFile(passUri).using { pass ->
                                resolver.readBackup(keyUri).using { file ->
                                    Enrollment.recover(core, file, pass).use { recovered ->
                                        assertEquals(device.account, recovered.device.account)
                                    }
                                }
                            }

                            recheck.close()
                            // A late callback must not restore a closed recheck holder.
                            generateRecoveryPassword().using { late -> recheck.bind(form, late) }
                            assertFalse(recheck.matches(exported))
                        }
                    }
                }
            }
        } finally {
            recheck.close()
        }
    }

    @Test fun recoveryStillSupportsArbitrarySiteProtocolPassphrases() = runBlocking {
        val site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
        val resolver = InstrumentationRegistry.getInstrumentation().targetContext.contentResolver
        NativeCore(site).use { core ->
            // Non-generated passphrase with leading/trailing spaces and Unicode (16..1024 UTF-8 bytes).
            val legacy = "  一次性测试口令 · legacy passphrase 2026  ".utf8()
            assertFalse(isGeneratedPasswordBytes(legacy))
            Enrollment.register(core, "旧账号", legacy).use { created ->
                val backup = checkNotNull(created.backup)
                fixtureFile(".chirpkey") { _, uri ->
                    resolver.saveDocument(uri, backup)
                    resolver.readBackup(uri).using { file ->
                        Enrollment.recover(core, file, legacy).use { restored ->
                            assertEquals(created.device.account, restored.device.account)
                            assertTrue(restored.checked)
                        }
                    }
                }
            }
            legacy.fill(0)
        }
    }
}
