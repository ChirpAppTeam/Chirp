package cn.youzifeile.chirp.data

import kotlinx.coroutines.CancellationException
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

private val exportTime = DateTimeFormatter.ofPattern("uuuu-MM-dd_HHmmss'Z'", Locale.ROOT).withZone(ZoneOffset.UTC)
internal fun logExportFilename(time: Instant = Instant.now()) = "Android_${exportTime.format(time)}.chirplog"

private val releaseVersion = Regex("""(?:0|[1-9][0-9]{0,5})(?:\.(?:0|[1-9][0-9]{0,5})){2}""")
internal fun validDiagnosticVersion(version: String, build: Int) =
    build > 0 && version.length in 5..20 && releaseVersion.matches(version)

internal enum class LogTable { application, navigation, account, identity, network, room, call, audio, crypto, chat, attachment, settings }

/** Operation names are client constants. No overload accepts a URL, request, exception text or user input. */
internal enum class LogEvent(val table: LogTable, private val exportedName: String? = null) {
    launch(LogTable.application), active(LogTable.application), background(LogTable.application), storageOverflow(LogTable.application),

    login(LogTable.navigation), identitySetup(LogTable.navigation), rooms(LogTable.navigation),
    room(LogTable.navigation), roomChat(LogTable.navigation), friends(LogTable.navigation),
    settings(LogTable.navigation), profile(LogTable.navigation), audioSettings(LogTable.navigation),
    logSettings(LogTable.navigation), storageSettings(LogTable.navigation, "attachmentCache"), licenses(LogTable.navigation), devices(LogTable.navigation),
    pairingRequest(LogTable.navigation), disclosure(LogTable.navigation),
    signIn(LogTable.account, "login"), loginAccepted(LogTable.account), sessionEnded(LogTable.account), logout(LogTable.account),
    createIdentity(LogTable.identity), restoreIdentity(LogTable.identity), verifyBackup(LogTable.identity),
    confirmBackup(LogTable.identity), removeFriend(LogTable.identity),
    approveDevice(LogTable.identity),
    request(LogTable.network), connect(LogTable.network), administration(LogTable.network), groupAction(LogTable.network),
    openTunnel(LogTable.network), declareProfile(LogTable.network), register(LogTable.network), recover(LogTable.network),
    applicationStatus(LogTable.network), activate(LogTable.network), activationChallenge(LogTable.network),
    loginChallenge(LogTable.network), authenticate(LogTable.network), endSession(LogTable.network),
    getProfile(LogTable.network), personalDiagnostics(LogTable.network), updateProfile(LogTable.network),
    updateAvatar(LogTable.network), getAvatar(LogTable.network), getStatus(LogTable.network),
    listDevices(LogTable.network), revokeDevice(LogTable.network), syncIdentity(LogTable.network),
    pairingAction(LogTable.network), verification(LogTable.network), directoryEvents(LogTable.network),
    directorySnapshot(LogTable.network), preflight(LogTable.network), admit(LogTable.network),
    leaveRoom(LogTable.network), groupEvents(LogTable.network), groupHeartbeat(LogTable.network),
    sendSignal(LogTable.network), mediaLease(LogTable.network), groupSnapshot(LogTable.network),
    groupChat(LogTable.network), groupReport(LogTable.network), attachmentEvents(LogTable.network),
    attachmentCatalog(LogTable.network), attachmentReserve(LogTable.network), attachmentStatus(LogTable.network),
    attachmentTicket(LogTable.network), attachmentCancel(LogTable.network), attachmentPause(LogTable.network),
    attachmentComplete(LogTable.network), attachmentReceived(LogTable.network),
    uploadChunk(LogTable.network), downloadChunk(LogTable.network),
    join(LogTable.room), leave(LogTable.room),
    lifecycle(LogTable.call), trackSample(LogTable.call),
    selectInput(LogTable.audio), preferOutput(LogTable.audio), selectPreset(LogTable.audio),
    enableVoiceActivation(LogTable.audio), disableVoiceActivation(LogTable.audio),
    changeActivationThreshold(LogTable.audio), microphoneTestStarted(LogTable.audio),
    microphoneTestStopped(LogTable.audio), microphoneTestPlayback(LogTable.audio), captureInitialized(LogTable.audio),
    captureFailed(LogTable.audio), presenceSound(LogTable.audio),
    warningIssued(LogTable.audio), warningStarted(LogTable.audio), warningReleased(LogTable.audio), warningMuted(LogTable.audio),
    warningUnavailable(LogTable.audio), warningFailed(LogTable.audio), warningTimeout(LogTable.audio),
    warningFirstFrame(LogTable.audio),
    voiceDecrypt(LogTable.crypto), voiceDropsWhileStaged(LogTable.crypto), voicePayloadTooLarge(LogTable.crypto),
    attachmentEncrypt(LogTable.crypto), attachmentDecrypt(LogTable.crypto),
    thumbnailEncrypt(LogTable.crypto), thumbnailDecrypt(LogTable.crypto),
    compose(LogTable.chat), discardDraft(LogTable.chat), restoreDraft(LogTable.chat),
    sendMessage(LogTable.chat), sendAttachment(LogTable.chat), receiveMessage(LogTable.chat),
    receiveAttachment(LogTable.chat),
    selectFile(LogTable.attachment), selectPhoto(LogTable.attachment), prepareExport(LogTable.attachment),
    prepareAttachment(LogTable.attachment), upload(LogTable.attachment), download(LogTable.attachment),
    pauseDownload(LogTable.attachment), retryUpload(LogTable.attachment), retryDownload(LogTable.attachment),
    cancelUpload(LogTable.attachment), cancelPreparation(LogTable.attachment), previewAttachment(LogTable.attachment),
    exportAttachment(LogTable.attachment),
    permissionMicrophone(LogTable.settings), permissionCamera(LogTable.settings), permissionNetwork(LogTable.settings),
    confirmServer(LogTable.settings), changeLanguage(LogTable.settings), changeTheme(LogTable.settings), clearAttachmentCache(LogTable.settings),
    clearLocalData(LogTable.settings), recordingEnabled(LogTable.settings), recordingDisabled(LogTable.settings),
    exportLogs(LogTable.settings);

    val operation get() = exportedName ?: name

    fun record(outcome: LogOutcome? = null, error: String? = null) {
        EventRecorder.current?.recordEvent(this, outcome, error)
    }

    fun begin(started: Boolean = false): LogSpan? = EventRecorder.current?.begin(this, started)

    inline fun <T> measure(started: Boolean = false, block: () -> T): T {
        val span = begin(started) ?: return block()
        var failure: Throwable? = null
        try {
            return block()
        } catch (e: Throwable) {
            failure = e
            throw e
        } finally {
            span.finish(failure)
        }
    }
}

private fun fixedOperation(path: String) = when (path) {
    "/v6/tunnel" -> LogEvent.openTunnel
    "/session/profile" -> LogEvent.declareProfile
    "/register" -> LogEvent.register
    "/recover" -> LogEvent.recover
    "/request" -> LogEvent.applicationStatus
    "/activate" -> LogEvent.activate
    "/activate/challenge" -> LogEvent.activationChallenge
    "/login/challenge" -> LogEvent.loginChallenge
    "/login" -> LogEvent.authenticate
    "/logout" -> LogEvent.endSession
    "/me" -> LogEvent.getProfile
    "/profiles" -> LogEvent.personalDiagnostics
    "/profile/name" -> LogEvent.updateProfile
    "/profile/avatar/set", "/profile/avatar/delete" -> LogEvent.updateAvatar
    "/profile/avatar" -> LogEvent.getAvatar
    "/status", "/status/targets" -> LogEvent.getStatus
    "/devices" -> LogEvent.listDevices
    "/revoke" -> LogEvent.revokeDevice
    "/sync/get", "/sync/put" -> LogEvent.syncIdentity
    "/pair", "/pair/pickup" -> LogEvent.pairingAction
    "/sas/cancel", "/sas/decline", "/sas/join", "/sas/next", "/sas/open", "/sas/send" -> LogEvent.verification
    "/events" -> LogEvent.directoryEvents
    "/state" -> LogEvent.directorySnapshot
    "/room/preflight" -> LogEvent.preflight
    "/room/reserve" -> LogEvent.admit
    "/room/leave" -> LogEvent.leaveRoom
    "/room/events" -> LogEvent.groupEvents
    "/room/heartbeat" -> LogEvent.groupHeartbeat
    "/room/signal" -> LogEvent.sendSignal
    "/room/group/permit" -> LogEvent.mediaLease
    "/room/group/state" -> LogEvent.groupSnapshot
    "/room/group/chat" -> LogEvent.groupChat
    "/room/group/report" -> LogEvent.groupReport
    "/files/events" -> LogEvent.attachmentEvents
    "/files/catalog" -> LogEvent.attachmentCatalog
    "/files/reserve" -> LogEvent.attachmentReserve
    "/files/state" -> LogEvent.attachmentStatus
    "/files/ticket" -> LogEvent.attachmentTicket
    "/files/cancel" -> LogEvent.attachmentCancel
    "/files/pause" -> LogEvent.attachmentPause
    "/files/complete" -> LogEvent.attachmentComplete
    "/files/received" -> LogEvent.attachmentReceived
    else -> null
}

internal fun networkEvent(path: String) = fixedOperation(path) ?: when {
    path.startsWith("/admin/") -> LogEvent.administration
    path.startsWith("/room/group/") -> LogEvent.groupAction
    else -> LogEvent.request
}

internal enum class LogOutcome { started, succeeded, failed, cancelled }

internal interface EventRecorder {
    companion object {
        @Volatile var current: EventRecorder? = null
    }

    val generation: Long
    fun recordEvent(event: LogEvent, outcome: LogOutcome?, error: String?, duration: Long? = null,
                    status: Int? = null, expected: Long = generation)

    fun begin(event: LogEvent, started: Boolean = false): LogSpan? {
        val gen = generation
        if (gen == 0L) return null
        val span = LogSpan(this, event, gen)
        if (started) recordEvent(event, LogOutcome.started, null, expected = gen)
        return span
    }
}

internal class LogSpan(private val log: EventRecorder, private val event: LogEvent, private val generation: Long) {
    private val start = System.nanoTime()
    fun finish(error: Throwable? = null, status: Int? = null) {
        val cancelled = error is CancellationException && error !is kotlinx.coroutines.TimeoutCancellationException
        val outcome = when {
            cancelled -> LogOutcome.cancelled
            error != null || (status != null && status !in 200..299 &&
                !(status == 428 && event == LogEvent.administration)) -> LogOutcome.failed
            else -> LogOutcome.succeeded
        }
        val code = when {
            error == null || cancelled -> null
            error is Exception -> error.clientFailure().code
            else -> "CLIENT_UNEXPECTED"
        }
        log.recordEvent(event, outcome, code,
            (System.nanoTime() - start) / 1000, status ?: (error as? ChirpException)?.status?.takeIf { it > 0 },
            expected = generation)
    }
}
