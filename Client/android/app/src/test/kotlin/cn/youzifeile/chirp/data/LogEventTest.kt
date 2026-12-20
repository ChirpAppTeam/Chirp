package cn.youzifeile.chirp.data

import cn.youzifeile.chirp.media.formalRoom
import cn.youzifeile.chirp.media.chat
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

class LogEventTest {
    @Test fun onlyAnAdministrationChallengeCanSucceedWith428() {
        val results = mutableMapOf<LogEvent, LogOutcome?>()
        val observer = object : EventRecorder {
            override val generation = 1L
            override fun recordEvent(event: LogEvent, outcome: LogOutcome?, error: String?, duration: Long?,
                                     status: Int?, expected: Long) {
                assertEquals(428, status)
                results[event] = outcome
            }
        }
        observer.begin(LogEvent.administration)?.finish(status = 428)
        observer.begin(LogEvent.attachmentTicket)?.finish(status = 428)
        assertEquals(LogOutcome.succeeded, results[LogEvent.administration])
        assertEquals(LogOutcome.failed, results[LogEvent.attachmentTicket])
    }

    @Test fun diagnosticMetadataIsRestrictedToNumericBuildsAndThreeVersionComponents() {
        assertTrue(validDiagnosticVersion("2026.12.12", 1))
        assertTrue(validDiagnosticVersion("0.0.0", Int.MAX_VALUE))
        assertTrue(validDiagnosticVersion("999999.999999.999999", 1))
        for (bad in listOf("", "a.b.c", "2026.12", "1.01.0", "1000000.2.3", "1.2.3-dev", "1.2.3\n", "١.٢.٣")) {
            assertFalse(validDiagnosticVersion(bad, 1))
        }
        assertFalse(validDiagnosticVersion("0.0.1", 0))
        assertFalse(validDiagnosticVersion("1.2.3", -1))
    }

    @Test fun exportUsesOneUtcInstantAndTheSharedEventVocabulary() {
        assertEquals("Android_2026-12-31_235959Z.chirplog", logExportFilename(Instant.parse("2026-12-31T23:59:59.999Z")))
        assertEquals("Android_2027-01-01_000000Z.chirplog", logExportFilename(Instant.parse("2027-01-01T00:00:00Z")))
        val keys = LogEvent.entries.map { "${it.table}.${it.operation}" }
        assertEquals(keys.distinct().size, keys.size)
        for (name in listOf("network.connect", "account.login", "navigation.login", "navigation.attachmentCache",
            "chat.compose", "network.uploadChunk", "network.downloadChunk", "crypto.attachmentDecrypt")) {
            assertTrue(name, name in keys)
        }
        assertEquals(LogEvent.request, networkEvent("/private-input"))
        assertEquals(LogEvent.declareProfile, networkEvent("/session/profile"))
        assertEquals(LogEvent.administration, networkEvent("/admin/private-input"))
    }

    @Test fun draftEventsAreOnlyTransitionsAndHaveNoUserPayload() {
        val events = mutableListOf<LogEvent>()
        val previous = EventRecorder.current
        EventRecorder.current = object : EventRecorder {
            override val generation = 1L
            override fun recordEvent(event: LogEvent, outcome: LogOutcome?, error: String?, duration: Long?,
                                     status: Int?, expected: Long) {
                assertEquals(generation, expected)
                assertNull(outcome)
                assertNull(error)
                assertNull(duration)
                assertNull(status)
                events += event
            }
        }
        try {
            val roster = formalRoom()
            val chat = roster.chat()
            chat.edit("private", null)
            chat.edit("private text", null)
            chat.edit("", null)
            chat.edit("second attempt", roster.audience)
            val row = chat.start(roster.audience)
            chat.finish(row, false)
            chat.restore(row.id)
            chat.restore(row.id)
            assertEquals(listOf(LogEvent.compose, LogEvent.discardDraft, LogEvent.compose, LogEvent.restoreDraft), events)
        } finally { EventRecorder.current = previous }
    }
}
