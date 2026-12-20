package cn.youzifeile.chirp.data

import android.content.Context
import android.content.ContextWrapper
import android.database.DatabaseUtils
import android.database.sqlite.SQLiteDatabase
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.BuildConfig
import java.io.ByteArrayOutputStream
import java.io.File
import java.util.UUID
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test

class ClientLogTest {
    private val context = InstrumentationRegistry.getInstrumentation().targetContext
    private val id = UUID.randomUUID().toString()
    private val directory = File(context.noBackupFilesDir, "test-$id")
    private val prefs = context.getSharedPreferences("test-$id", Context.MODE_PRIVATE)
    private val start = 500_000L * ChirpLogStore.HOUR + 30_000
    private val time = AtomicLong(start)
    private lateinit var log: ClientLog

    private fun open() = ClientLog(ChirpLogStore(directory), prefs, setOf("CLIENT_NETWORK_FAILURE"), time::get).also { it.start() }
    @Before fun setup() { log = open() }
    @After fun tearDown() {
        runBlocking { log.clear() }
        log.close()
        check(!directory.exists() || directory.delete())
        context.deleteSharedPreferences("test-$id")
    }

    private suspend fun <T> export(check: (SQLiteDatabase, File) -> T): T {
        val name = requireNotNull(log.prepareExport())
        val file = File.createTempFile("support-", ".chirplog", context.cacheDir)
        try {
            log.finishExport(name) { file.outputStream() }
            return SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db -> check(db, file) }
        } finally { file.delete() }
    }

    private fun SQLiteDatabase.number(sql: String) = DatabaseUtils.longForQuery(this, sql, null)
    private fun SQLiteDatabase.text(sql: String) = DatabaseUtils.stringForQuery(this, sql, null)

    @Test fun oldConsentAndLogShardsStayOutsideStartupExportAndClear() = runBlocking {
        val root = File(context.cacheDir, "log-isolation-$id").apply { check(mkdir()) }
        val scope = object : ContextWrapper(context) {
            override fun getNoBackupFilesDir() = root
            override fun getSharedPreferences(name: String, mode: Int) = context.getSharedPreferences("$id-$name", mode)
        }
        val oldPrefs = scope.getSharedPreferences("client-log", Context.MODE_PRIVATE)
        val oldLog = File(root, "ClientLogs/1.chirplog").apply { parentFile!!.mkdir(); writeText("old log") }
        check(oldPrefs.edit().putBoolean("enabled", true).commit())
        val current = ClientLog.create(scope)
        try {
            current.start()
            assertFalse(current.enabled.value)
            assertNull(current.prepareExport())
            current.setEnabled(true)
            current.setEnabled(false)
            assertNotNull(current.prepareExport())
            current.clear()
            assertNull(current.prepareExport())
            assertEquals("old log", oldLog.readText())
            assertTrue(oldPrefs.getBoolean("enabled", false))
        } finally {
            current.close()
            context.deleteSharedPreferences("$id-client-log")
            context.deleteSharedPreferences("$id-${LocalStorage.LOG_PREFS}")
            check(root.deleteRecursively())
        }
    }

    @Test fun networkObserverRetainsOnlyFixedOperationsAndCurrentGeneration() = runBlocking {
        assertNull(log.begin("/room/signal"))
        log.setEnabled(true)
        val abandoned = requireNotNull(log.begin("/room/preflight"))
        log.clear()
        abandoned(ChirpException("PRIVATE_TOKEN", 403), 403)
        requireNotNull(log.begin("/admin/PRIVATE_ROOM"))(null, 428)
        requireNotNull(log.begin("/PRIVATE_ACTION"))(ChirpException("PRIVATE_TOKEN", 403), 403)
        export { db, file ->
            assertEquals(2L, db.number("SELECT count(*) FROM network"))
            assertEquals("administration", db.text("SELECT event FROM network WHERE http_status=428 AND outcome='succeeded'"))
            assertEquals("request", db.text("SELECT event FROM network WHERE http_status=403 AND outcome='failed'"))
            assertFalse(file.readBytes().decodeToString().contains("PRIVATE_"))
        }
    }

    @Test fun consentPrivacyOrderingAndPortableSnapshot() = runBlocking {
        assertFalse(log.enabled.value)
        log.record(LogEvent.loginAccepted)
        assertNull(log.prepareExport())
        assertFalse(directory.exists())
        log.setEnabled(true)
        val beforeStop = log.begin(LogEvent.preflight)
        log.record(LogEvent.sessionEnded, LogOutcome.failed, "PRIVATE_ACCOUNT_123")
        log.record(LogEvent.voiceDecrypt, details = LogDetails.Voice(2, 80_000, 50_000))
        log.record(LogEvent.voiceDecrypt, details = LogDetails.Voice(1, 70_000, 70_000))
        coroutineScope { repeat(4) { launch(Dispatchers.Default) { repeat(90) { log.record(LogEvent.rooms) } } } }
        log.setEnabled(false)
        beforeStop?.finish(ChirpException("PRIVATE_SERVER_TOKEN_123", 403))
        log.record(LogEvent.loginAccepted)
        export { db, file ->
            assertEquals("SQLite format 3\u0000", file.inputStream().use { it.readNBytes(16).decodeToString() })
            assertEquals("ok", db.text("PRAGMA integrity_check"))
            assertEquals(ChirpLogStore.APPLICATION_ID.toLong(), db.number("PRAGMA application_id"))
            assertEquals(1L, db.number("PRAGMA user_version"))
            assertEquals(6L, db.number("SELECT json_extract(details,'$.protocol') FROM settings WHERE event='recordingEnabled'"))
            assertEquals("chirp-room-security-v1",
                db.text("SELECT json_extract(details,'$.profile') FROM settings WHERE event='recordingEnabled'"))
            assertEquals(BuildConfig.VERSION_NAME,
                db.text("SELECT json_extract(details,'$.app_version') FROM settings WHERE event='recordingEnabled'"))
            assertEquals(BuildConfig.CLIENT_BUILD.toLong(),
                db.number("SELECT json_extract(details,'$.app_build') FROM settings WHERE event='recordingEnabled'"))
            val tables = db.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                buildSet { while (c.moveToNext()) add(c.getString(0)) }
            }
            assertEquals(LogTable.entries.map { it.name }.toSet(), tables)
            val columns = "time_ms,event,outcome,error_code,duration_us,http_status,details,segment,seq"
            for (table in tables) {
                assertEquals(columns, db.text("SELECT group_concat(name, ',') FROM pragma_table_info('$table')"))
                assertEquals(1L, db.number("SELECT count(*) FROM pragma_index_list('$table') WHERE name='${table}_time'"))
            }
            assertEquals(360L, db.number("SELECT count(*) FROM navigation"))
            assertEquals(0L, db.number("SELECT count(*) FROM network"))
            assertEquals(1L, db.number("SELECT count(*) FROM account"))
            assertEquals("CLIENT_UNKNOWN_SERVER_ERROR", db.text("SELECT error_code FROM account"))
            val all = LogTable.entries.joinToString(" UNION ALL ") { "SELECT seq,segment FROM $it" }
            assertEquals(365L, db.number("SELECT count(DISTINCT seq) FROM ($all)"))
            assertEquals(365L, db.number("SELECT max(seq) FROM ($all)"))
            UUID.fromString(db.text("SELECT segment FROM account"))
            assertEquals(1L, db.number("SELECT count(DISTINCT segment) FROM ($all)"))
            assertEquals(50L, db.number("SELECT sum(json_extract(details,'$.total_ns')) / (1000 * sum(json_extract(details,'$.frames'))) FROM crypto"))
            assertEquals(70L, db.number("SELECT max(json_extract(details,'$.max_ns')) / 1000 FROM crypto"))
            assertFalse(file.readBytes().decodeToString().contains("PRIVATE_"))
        }
        log.setEnabled(true)
        val inFlight = log.begin(LogEvent.admit)
        val stale = requireNotNull(log.prepareExport())
        log.clear()
        log.clear()
        assertTrue(log.enabled.value)
        inFlight?.finish()
        assertNull(log.prepareExport())
        assertTrue(runCatching { log.finishExport(stale) { error("stale snapshot") } }.isFailure)
        log.record(LogEvent.loginAccepted)
        export { db, _ ->
            assertEquals(1L, db.number("SELECT seq FROM account"))
            assertEquals(0L, db.number("SELECT count(*) FROM network"))
        }
    }

    @Test fun exactHourlyRetentionEvenAfterDisabledRestart() = runBlocking {
        time.set(start - ChirpLogStore.HOUR)
        log.setEnabled(true)
        log.record(LogEvent.login)
        time.set(start - 1)
        log.record(LogEvent.friends)
        time.set(start)
        log.record(LogEvent.settings)
        time.set(start + 100)
        log.setEnabled(false)
        export { _, _ -> Unit }
        val old = File(directory, "${Math.floorDiv(start, ChirpLogStore.HOUR) - 1}.chirplog")
        assertTrue(old.exists())
        val interrupted = File(directory, "export-interrupted.chirplog").apply { writeText("test") }
        log.close()
        time.set(start + ChirpLogStore.RETENTION)
        log = open()
        assertFalse(log.enabled.value)
        kotlinx.coroutines.withTimeout(5_000) {
            while (old.exists() || interrupted.exists()) kotlinx.coroutines.delay(10)
        }
        export { db, _ ->
            assertEquals("settings", db.text("SELECT event FROM navigation"))
            assertEquals(1L, db.number("SELECT count(*) FROM navigation"))
        }
        assertFalse(old.exists())
        assertFalse(interrupted.exists())
        time.addAndGet(101)
        assertNull(log.prepareExport())
        assertTrue(directory.listFiles().orEmpty().isEmpty())
    }

    @Test fun networkUsesOnlyNamedOperationsStatusAndAllowlistedFailures() = runBlocking {
        log.setEnabled(true)
        for (code in listOf("PRIVATE_SERVER_TEXT", "private prose", "CLIENT_NETWORK_FAILURE")) {
            val span = log.begin(LogEvent.preflight)
            span?.finish(ChirpException(code, 403))
        }
        export { db, file ->
            assertEquals(3L, db.number("SELECT count(*) FROM network WHERE event='preflight' AND outcome='failed' " +
                "AND duration_us>=0 AND http_status=403 AND details IS NULL"))
            assertEquals(2L, db.number("SELECT count(*) FROM network WHERE error_code='CLIENT_UNKNOWN_SERVER_ERROR'"))
            assertEquals(1L, db.number("SELECT count(*) FROM network WHERE error_code='CLIENT_NETWORK_FAILURE'"))
            assertFalse(file.readBytes().decodeToString().contains("private", ignoreCase = true))
        }
    }

    @Test fun diskFailureHasBoundedBacklogAndReportsExactlyHowManyRowsWereDropped() = runBlocking {
        log.prepareExport() // Wait for startup maintenance.
        directory.writeText("unavailable")
        try {
            log.setEnabled(true)
            log.record(LogEvent.voiceDropsWhileStaged, details = LogDetails.Dropped(1000))
            log.record(LogEvent.voicePayloadTooLarge, details = LogDetails.Dropped(79))
            repeat(4096) { log.record(LogEvent.rooms) }
            assertTrue(runCatching { log.prepareExport() }.isFailure)
        } finally { check(directory.delete()) }
        export { db, _ ->
            val dropped = db.number("SELECT sum(json_extract(details,'$.count')) FROM application WHERE event='storageOverflow'")
            assertTrue(dropped > 0)
            assertEquals(4099L, dropped + db.number("SELECT count(*) FROM navigation") + db.number("SELECT count(*) FROM crypto") +
                db.number("SELECT count(*) FROM settings WHERE event='recordingEnabled'"))
        }
    }

    @Test fun openPickerHoldsAnUnlinkedSingleUseSnapshotAndDoesNotIncludeLaterRows() = runBlocking {
        log.setEnabled(true)
        log.record(LogEvent.friends)
        val token = checkNotNull(log.prepareExport())
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("export-") })
        log.record(LogEvent.settings)
        log.foreground()
        val file = File.createTempFile("support-", ".chirplog", context.cacheDir)
        try {
            log.finishExport(token) { file.outputStream() }
            SQLiteDatabase.openDatabase(file.path, null, SQLiteDatabase.OPEN_READONLY).use { db ->
                assertEquals("friends", db.text("SELECT group_concat(event) FROM navigation"))
            }
            assertTrue(runCatching { log.finishExport(token) { ByteArrayOutputStream() } }.isFailure)
        } finally { file.delete() }
        val first = checkNotNull(log.prepareExport())
        val second = checkNotNull(log.prepareExport())
        assertTrue(runCatching { log.finishExport(first) { ByteArrayOutputStream() } }.isFailure)
        log.finishExport(second, null)
        assertTrue(runCatching { log.finishExport(second) { ByteArrayOutputStream() } }.isFailure)
    }

    @Test fun sameVersionShardsRejectUnexpectedTablesAndMissingIndices() = runBlocking {
        log.setEnabled(true)
        log.record(LogEvent.friends)
        log.setEnabled(false)
        export { _, _ -> Unit }
        val shard = directory.listFiles()!!.single { it.nameWithoutExtension.toLongOrNull() != null }
        fun change(sql: String) {
            SQLiteDatabase.openDatabase(shard.path, null, SQLiteDatabase.OPEN_READWRITE or
                SQLiteDatabase.NO_LOCALIZED_COLLATORS).use { db ->
                db.execSQL(sql)
                assertEquals(1L, db.number("PRAGMA user_version"))
                assertEquals(ChirpLogStore.APPLICATION_ID.toLong(), db.number("PRAGMA application_id"))
            }
        }
        change("CREATE TABLE unknown (value TEXT)")
        assertTrue(runCatching { log.prepareExport() }.isFailure)
        change("DROP TABLE unknown")
        export { db, _ -> assertEquals("friends", db.text("SELECT event FROM navigation")) }
        change("DROP INDEX navigation_time")
        assertTrue(runCatching { log.prepareExport() }.isFailure)
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("export-") })
    }

    @Test fun blockedDestinationDoesNotBlockRecordingOrClearingPrivateLogs() = runBlocking {
        log.setEnabled(true)
        val name = checkNotNull(log.prepareExport())
        val entered = CountDownLatch(1)
        val allow = CountDownLatch(1)
        val bytes = ByteArrayOutputStream()
        val export = async(start = CoroutineStart.UNDISPATCHED) {
            log.finishExport(name) {
                entered.countDown()
                check(allow.await(10, TimeUnit.SECONDS))
                bytes
            }
        }
        try {
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            log.record(LogEvent.rooms)
            withTimeout(5000) {
                log.clear()
                assertNull(log.prepareExport())
            }
        } finally { allow.countDown() }
        export.await()
        assertTrue(bytes.size() > 0)
        assertNull(log.prepareExport())
    }

    @Test fun snapshotExcludesFutureRowsAndRejectsForeignFiles() = runBlocking {
        log.setEnabled(true)
        log.record(LogEvent.profile)
        time.incrementAndGet()
        log.record(LogEvent.friends)
        time.decrementAndGet()
        export { db, _ -> assertEquals("profile", db.text("SELECT group_concat(event) FROM navigation")) }
        val shard = directory.listFiles()!!.single { it.nameWithoutExtension.toLongOrNull() != null }
        SQLiteDatabase.openDatabase(shard.path, null, SQLiteDatabase.OPEN_READWRITE).use { it.execSQL("PRAGMA user_version=2") }
        assertTrue(runCatching { log.prepareExport() }.isFailure)
        assertFalse(directory.listFiles().orEmpty().any { it.name.startsWith("export-") })
    }
}
