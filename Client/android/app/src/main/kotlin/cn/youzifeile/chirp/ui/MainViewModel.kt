package cn.youzifeile.chirp.ui

import android.net.Uri
import android.os.SystemClock
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import kotlinx.coroutines.*
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

internal suspend fun clearLocalData(
    eraseAccounts: suspend () -> Unit,
    forgetAccounts: () -> Unit,
    eraseAttachments: suspend () -> Unit,
) {
    try {
        eraseAccounts()
    } catch (e: ChirpException) {
        // Authentication and setup failures leave the selected site untouched.
        // Once erasure began, an old slot may no longer have valid keys or pins.
        if (e.code == "LOCAL_ACCOUNTS_CLEAR_FAILED") forgetAccounts()
        throw e
    }
    forgetAccounts()
    try { eraseAttachments() } catch (_: Exception) {
        currentCoroutineContext().ensureActive()
        invalid("LOCAL_CACHE_CLEAR_FAILED")
    }
}

/** Owned by the task, even when Android recreates its windows during a live call. */
internal class MainViewModel(private val app: ChirpApplication) : ViewModel() {
    private val mutable = MutableStateFlow(MainState())
    val state = mutable.asStateFlow()
    private val current get() = state.value
    val calls get() = app.calls
    private val vault get() = app.identities
    private val clock = NetworkClock { NtpTime.query(app) }
    private val clockLock = Mutex()
    private val recovery = ForegroundRecovery()
    // A slider can produce changes faster than a device can apply or persist
    // them. Finish the current confirmation and then apply the latest choice.
    private val audioChanges = Channel<Triple<AudioPreset, Boolean, Float>>(Channel.CONFLATED)
    private val elapsed = SystemClock::elapsedRealtime
    private var prompt: Authenticate? = null
    private val auth: Authenticate = { cipher -> (prompt ?: invalid("UNLOCK_CANCELLED"))(cipher) }
    private var tunnel: Tunnel? = null
    private var closingExchange: Deferred<Boolean>? = null
    private var account: ActiveAccount? = null
    private var monitors: Job? = null
    private var command: Job? = null
    private var completedJoin: String? = null
    private var checkingSwitch: RoomSwitch? = null
    private var wake: Job? = null
    private var adminExpiry: Job? = null
    private var enrollment: Enrollment? = null
    private var pendingRecovery: Recovery? = null
    private var awaitingAdminReply: ActiveAccount? = null
    private var resumeOnLaunch = true
    private var launchAccount: String? = null

    internal class Recovery(
        val site: Site, val ref: DeviceRef, val previous: ByteArray?, private val checkLastChange: Boolean,
    ) {
        fun forUnlock(forgetPrevious: Boolean) = Recovery(site, ref, if (forgetPrevious) null else previous?.copyOf(), checkLastChange)

        // A successful login does not settle a write whose reply was lost. No
        // action, challenge or request body is carried into the restored session.
        fun restored(state: MainState): MainState {
            if (state.site != site || state.signed?.ref != ref) return state
            return if (checkLastChange) state.copy(failure = ClientFailure("RESTORED_CHANGE_UNKNOWN"), notice = null)
            else state.copy(notice = Success.LoginRestored)
        }

        fun close() { previous?.fill(0) }
    }

    init {
        perform(Operation.Loading) {
            vault.lastSite()?.let { site ->
                accounts(site)
                launchAccount = vault.get("launch/${site.key}")?.bytes(32)?.hex()
            }
        }
        viewModelScope.launch {
            app.settings.dynamicColorFlow.catch { report("SETTINGS_FAILED") }.collect { enable ->
                mutable.update { it.copy(dynamicColor = enable) }
            }
        }
        viewModelScope.launch {
            try {
                val (preset, activation, threshold) = app.settings.audioSettings()
                calls.audio.configure(preset, activation, threshold)
            } catch (e: Exception) { ensureActive(); report("SETTINGS_FAILED") }
            for ((preset, activation, threshold) in audioChanges) {
                try { calls.audio.change(preset, activation, threshold) }
                catch (e: Exception) { ensureActive(); calls.audio.reportError(e.clientFailure().code); continue }
                try { app.settings.saveAudioSettings(preset, activation, threshold) }
                catch (e: Exception) { ensureActive(); calls.audio.reportError("SETTINGS_FAILED") }
            }
        }
        viewModelScope.launch {
            calls.state.collect { call ->
                // A system or notification hangup bypasses the in-app leave
                // button. Stop both kinds of preflight while still in flight.
                if (checkingSwitch?.stillInSource(call) == false) cancelOperation(current.ticket)
                if (current.switching?.stillInSource(call) == false) cancelSwitch()
                val original = current.conflict?.request?.room
                if (original != null && original !in call.targets) dismissInvitation()
                val comparison = current.comparison
                if (comparison?.room != null && comparison.room !in call.targets) {
                    cancelComparison()
                    if (call.verificationEnded(comparison.room)) report("VERIFICATION_ENDED")
                }
            }
        }
    }

    private fun perform(action: Operation, room: LobbyRoom? = null, block: suspend () -> Unit) {
        if (command != null) return
        val task = viewModelScope.launch(start = CoroutineStart.LAZY) {
            completedJoin = null
            mutable.update { it.copy(busy = action, ticket = OperationTicket(room), cancellingJoin = false,
                failure = null, notice = null, pendingApplication = null) }
            try { block() }
            catch (e: Exception) {
                if (!isActive && command === coroutineContext.job && action.joining &&
                    (e as? ChirpException)?.code == "RESERVATION_RELEASE_UNKNOWN") report(e.code)
                ensureActive()
                if (e is ChirpException && e.code == "UNLOCK_CANCELLED") return@launch
                // AtomicFile may have committed the envelope before a later record failed.
                val staged = if (e is ChirpException && e.code == "VAULT_UNAVAILABLE" && account == null)
                    current.site?.let { site -> reconcileAccounts(site) } else null
                val signed = account
                if (staged != null && current.selected != staged.account)
                    fail(ApplicationReview(staged, "STAGED_NOT_SELECTED"))
                else if (signed != null && (e as? ChirpException)?.code in setOf("AUTHORIZATION_STALE", "SESSION_ENDED"))
                    ended(signed, e)
                else fail(e)
            } finally {
                if (command === coroutineContext[Job]) {
                    command = null
                    mutable.update { it.copy(busy = null, cancellingJoin = false) }
                }
            }
        }
        command = task
        task.start()
    }

    fun cancelOperation(ticket: OperationTicket) {
        if (ticket !== current.ticket || current.cancellingJoin) return
        // The admission may have arrived between composition and this tap.
        if (current.busy == null) {
            if (current.switching != null) cancelSwitch() else calls.leaveEntry(completedJoin)
            return
        }
        if (current.busy == Operation.Recovering) clearRecovery()
        if (current.busy?.joining == true) mutable.update { it.copy(cancellingJoin = true) }
        if (current.busy?.joining == true || current.busy in setOf(
                Operation.OpeningSavedSite, Operation.Connecting, Operation.Recovering, Operation.Unlocking)) command?.cancel()
    }
    fun signInManually(ticket: OperationTicket) {
        if (ticket !== current.ticket) return
        if (current.busy == Operation.Recovering || current.busy == Operation.OpeningSavedSite) {
            cancelOperation(ticket)
        } else if (current.checkingOnWake && current.busy == null) {
            val site = current.site
            reset(false)?.close()
            if (site != null) clearLaunch(site)
        }
    }
    private class ApplicationReview(val slot: IdentitySlot, code: String = "ACTIVATION_REQUIRED") : ChirpException(code)
    fun report(code: String) { mutable.update { it.copy(failure = ClientFailure(code), notice = null, pendingApplication = null) } }
    fun fail(e: Exception) {
        mutable.update { it.copy(failure = e.clientFailure(), notice = null, pendingApplication = (e as? ApplicationReview)?.slot) }
    }
    fun done(value: Success) { mutable.update { it.copy(notice = value) } }
    fun clearFeedback() { mutable.update { it.copy(notice = null, failure = null, pendingApplication = null) } }
    fun consumeEntryDenial(ticket: OperationTicket) {
        mutable.update { state ->
            if (state.ticket === ticket && state.failure?.code == "CLIENT_ROOM_ENTRY_DENIED") state.copy(failure = null)
            else state
        }
    }
    fun clearNotice() { mutable.update { it.copy(notice = null) } }

    private fun requireClock() {
        val reading = clock.read()
        if (!reading.ready) {
            mutable.update { it.copy(clock = reading) }
            invalid(if (reading.status == ClockStatus.OutOfSync) "CLOCK_OFFSET" else "CLOCK_UNAVAILABLE")
        }
    }
    private suspend fun refreshClock(manual: Boolean) = clockLock.withLock {
        clock.check(manual) { reading -> mutable.update { it.copy(clock = reading) } }
    }
    suspend fun checkClock(manual: Boolean = false) {
        refreshClock(manual)
        if (prompt != null && current.idle && current.proposed == null && resumeOnLaunch) {
            resumeOnLaunch = false
            val slot = current.choice?.active
            val site = current.site
            if (site != null && !current.connected && (!site.needsLocalAccess || app.hasLocalAccess())) {
                perform(Operation.OpeningSavedSite) {
                    mutable.update { it.copy(proposed = site, siteInput = null) }
                    connect(site)
                    // The server may retain a login after process death. The continuity proof stays
                    // in memory only. A fresh process asks before displacing any other device.
                    if (current.clock.ready && slot != null && slot.account == launchAccount && current.choice?.active == slot &&
                        current.choice?.pending == null) mutable.update { it.copy(launchConfirmation = slot) }
                }
            }
        }
    }
    fun retryClock() { viewModelScope.launch { checkClock(true) } }
    fun enterForeground(authenticate: Authenticate) {
        prompt = authenticate
        recovery.resume()
        // Handler delays do not include deep sleep. Check the elapsed-time deadline
        // before either an unsigned pairing or a signed-in comparison can continue.
        exchange?.let { if (elapsed() >= it.deadline) { cancelComparison(); report("VERIFICATION_ENDED") } }
        val live = account ?: return
        live.administration?.expire()
        wake?.cancel()
        wake = viewModelScope.launch {
            try {
                live.check()
                val me = if (current.checkingOnWake) withTimeout(4_000) { live.api.currentIdentity(live.local.ref) }
                    else live.api.currentIdentity(live.local.ref)
                ensureActive()
                if (account === live) {
                    verify(me.admin == live.login.admin, "IDENTITY_CHANGED")
                    live.check()
                    mutable.update { it.copy(checkingOnWake = false) }
                }
            } catch (e: Exception) { if (isActive) ended(live, e) }
        }
    }
    fun leaveForeground() {
        prompt = null
        recovery.pause()
        wake?.cancel()
    }
    fun enterBackground() {
        if (account != null && calls.admission == null && current.comparison == null)
            mutable.update { it.copy(checkingOnWake = true) }
    }

    fun configureAudio(preset: AudioPreset, activation: Boolean, threshold: Float) {
        if (!threshold.isFinite()) return
        audioChanges.trySend(Triple(preset, activation, threshold))
    }
    fun dynamicColor(enable: Boolean) {
        viewModelScope.launch {
            try { app.settings.saveDynamicColor(enable) }
            catch (e: Exception) { ensureActive(); report("SETTINGS_FAILED") }
        }
    }

    private suspend fun accounts(site: Site) = publishAccounts(site, vault.accountIndex(site))

    // Staging a new identity also changes the selected account. Reconcile the
    // resumable login against the durable index even when staging only partly succeeded.
    private fun publishAccounts(site: Site, index: AccountIndex, resetForm: Boolean = false) {
        val pending = pendingRecovery
        if (pending != null && (pending.site != site || index.recoverySlot(pending.ref) == null)) clearRecovery()
        mutable.update { it.withAccountIndex(site, index, resetForm) }
    }
    private suspend fun reconcileAccounts(site: Site): IdentitySlot? {
        try {
            accounts(site)
            val draft = enrollment ?: return null
            val slot = current.accounts.find { it.id == draft.device.account }?.pending ?: return null
            if (slot.matches(draft.device.ref) && slot.application == draft.device.application) {
                enrollment = null
                draft.close()
                // If only the envelope made it to disk, retain the actual account
                // selection. The picker can perform the missing selection explicitly.
                mutable.update { it.copy(setup = null, receipt = null, missing = null) }
                return slot
            }
        } catch (_: Exception) {
            currentCoroutineContext().ensureActive()
            // Never leave a stale slot enabled if durable state cannot be re-read.
            clearRecovery()
            mutable.update { it.withoutAccountIndex() }
        }
        return null
    }
    fun retryAccounts(site: Site) {
        if (current.site != site || !current.siteReady || !current.accountsUnavailable || current.blocking || account != null) return
        perform(Operation.Loading) {
            val staged = reconcileAccounts(site)
            if (current.accountsUnavailable) report("VAULT_UNAVAILABLE")
            else if (staged != null && current.selected != staged.account)
                throw ApplicationReview(staged, "STAGED_NOT_SELECTED")
        }
    }
    fun editSite() { resumeOnLaunch = false }
    fun manualSite(raw: String?) {
        if (!current.idle || current.connected || current.proposed != null || account != null) return
        if (raw != null && raw.utf8Length(4096) < 0) return report("INVALID_CODE")
        editSite()
        mutable.update { it.copy(siteInput = raw, failure = null) }
    }
    fun reviewSaved(site: Site) {
        if (!current.idle || current.connected || current.site != site || current.proposed != null || account != null) return
        editSite()
        mutable.update { it.copy(siteInput = null, proposed = site) }
    }
    fun dismissLaunch() { mutable.update { it.copy(launchConfirmation = null) } }
    fun receiveSiteLink(raw: String) {
        if (account != null || tunnel != null || enrollment != null || pendingRecovery != null || exchange != null) return
        val site = current.incomingSite(raw, launching = resumeOnLaunch) ?: return
        resumeOnLaunch = false
        mutable.update { it.copy(proposed = site, siteInput = null) }
    }
    fun offerSite(raw: String) {
        resumeOnLaunch = false
        if (current.connected || account != null || current.comparison != null || current.setup != null || current.interrupted ||
            current.busy !in listOf(null, Operation.Loading)) return report("FINISH_SESSION_FIRST")
        try {
            val candidate = Site.parse(raw)
            mutable.update { it.copy(proposed = candidate, siteInput = null, failure = null) }
        } catch (_: Exception) { report("INVALID_CODE") }
    }
    fun cancelSite() {
        if (current.idle && !current.connected) mutable.update { it.copy(proposed = null, siteInput = null) }
    }
    fun useSite(site: Site) {
        if (site != current.proposed || current.connected || !current.idle) return
        resumeOnLaunch = false
        perform(Operation.Connecting) {
            verify(account == null && current.comparison == null && enrollment == null && current.proposed == site)
            LogEvent.confirmServer.measure { connect(site) }
        }
    }
    private suspend fun open(site: Site): Tunnel {
        val next = app.http.connect(site, app.pins.floor(site))
        try {
            currentCoroutineContext().ensureActive()
            app.pins.remember(site, next.generation)
            currentCoroutineContext().ensureActive()
            verify(next.isOpen, "TUNNEL_CLOSED")
            tunnel?.close()
            closingExchange = null
            tunnel = next
            return next
        } catch (e: Throwable) { next.close(); throw e }
    }
    private suspend fun connect(site: Site) = LogEvent.connect.measure(started = true) {
        val next = open(site)
        try {
            // A failed index read must not replace the last usable site. Once
            // selection commits, keep the picker aligned even if the user cancels.
            val index = vault.accountIndex(site)
            currentCoroutineContext().ensureActive()
            verify(tunnel === next && next.isOpen, "TUNNEL_CLOSED")
            withContext(NonCancellable) {
                vault.selectSite(site)
                if (tunnel === next) {
                    clearRecovery()
                    publishAccounts(site, index, resetForm = true)
                }
            }
            currentCoroutineContext().ensureActive()
            verify(tunnel === next && next.isOpen, "TUNNEL_CLOSED")
            mutable.update { it.copy(connected = true, proposed = null, siteInput = null) }
        } catch (e: Throwable) {
            detach(next)
            mutable.update { it.copy(connected = false) }
            throw e
        }
    }
    private fun detach(connection: Tunnel) {
        if (tunnel === connection) tunnel = null
        connection.close()
    }

    private suspend fun unsigned(): Tunnel {
        awaitExchangeClose()
        val site = current.site ?: invalid("IDENTITY_REQUIRED")
        verify(account == null && current.connected, "FINISH_SESSION_FIRST")
        verify(!current.accountsUnavailable, "VAULT_UNAVAILABLE")
        return tunnel?.takeIf { it.site == site && it.isOpen } ?: open(site)
    }
    fun disconnect() {
        if (!current.idle || account != null || current.setup != null || current.comparison != null) return
        resumeOnLaunch = false
        clearRecovery()
        tunnel?.close()
        tunnel = null
        mutable.update { it.copy(connected = false, receipt = null, missing = null, launchConfirmation = null) }
    }
    fun selectAccount(id: String) = selectAccount(id, null)
    fun reviewApplication(site: Site, target: IdentitySlot) {
        if (current.site != site || current.reviewTarget != target || current.blocking) return
        selectAccount(target.account, target)
    }
    private fun selectAccount(id: String, pending: IdentitySlot?) = perform(Operation.Loading) {
        verify(account == null && current.comparison == null && enrollment == null)
        val site = current.site ?: invalid()
        vault.select(site, id, pending)
        clearRecovery()
        mutable.update { it.copy(selected = id, receipt = null, missing = null, launchConfirmation = null) }
    }
    fun clearFiles() = perform(Operation.ClearingFiles) {
        try {
            calls.clearCache()
            done(Success.FilesCleared)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            invalid("ATTACHMENT_CACHE_CLEAR_FAILED")
        }
    }

    fun clearAll() {
        if (current.blocking || account != null || enrollment != null) return
        perform(Operation.Clearing) {
            LogEvent.clearLocalData.measure {
                clearLocalData({ vault.clearAll(auth) }, forgetAccounts = {
                    resumeOnLaunch = false
                    launchAccount = null
                    clearRecovery()
                    tunnel?.close()
                    tunnel = null
                    mutable.update {
                        MainState(busy = it.busy, ticket = it.ticket, dynamicColor = it.dynamicColor,
                            clock = it.clock, sessionId = it.sessionId + 1)
                    }
                }, eraseAttachments = { calls.clearCache() })
            }
            done(Success.Cleared)
        }
    }

    private fun review(own: LocalDevice): IdentitySlot? {
        val old = current.accounts.find { it.id == own.account }?.pending ?: return null
        if (old.application?.registering == true) throw ApplicationReview(old)
        return old
    }
    private suspend fun createDraft(build: (NativeCore) -> Enrollment): SetupState {
        val site = unsigned().site
        verify(enrollment == null, "PENDING_IDENTITY")
        var draft: Enrollment? = null
        try {
            val item = withContext(Dispatchers.Default) { NativeCore(site).use { build(it).also { value -> draft = value } } }
            val old = review(item.device)
            val form = SetupState(item.device.ref, checkNotNull(item.device.application),
                exported = false, checked = item.checked, replacing = old)
            mutable.update { it.copy(setup = form, receipt = null, missing = null) }
            enrollment = item
            return form
        } finally { if (enrollment !== draft) draft?.close() }
    }
    fun register(name: String, password: String, recheck: BackupRecheck) = perform(Operation.Backup) {
        password.utf8().using { pass ->
            val form = LogEvent.createIdentity.measure { createDraft { Enrollment.register(it, name, pass) } }
            recheck.bind(form, pass)
        }
    }
    fun recover(uri: Uri, password: String) = perform(Operation.Reading) {
        app.contentResolver.readBackup(uri).using { file ->
            password.utf8().using { pass -> LogEvent.restoreIdentity.measure { createDraft { Enrollment.recover(it, file, pass) } } }
        }
    }
    fun exportBackup(uri: Uri, ref: DeviceRef) = perform(Operation.Saving) {
        val draft = enrollment ?: invalid("BACKUP_INVALID")
        verify(ref == draft.device.ref)
        // The provider can still be writing when the task closes the draft.
        val file = draft.backup?.copyOf() ?: invalid("BACKUP_INVALID")
        file.using { app.contentResolver.saveDocument(uri, it) }
        mutable.update { it.copy(setup = it.setup?.copy(exported = true)) }
    }
    fun readBack(uri: Uri, expected: SetupState, password: () -> ByteArray) = perform(Operation.Reading) {
        val draft = enrollment ?: invalid("BACKUP_INVALID")
        val site = current.site ?: invalid()
        verify(current.setup == expected && expected.exported && !expected.checked &&
            draft.device.ref == expected.ref && draft.device.application == expected.request, "BACKUP_REQUIRED")
        password().using { pass ->
            app.contentResolver.readBackup(uri).using { file ->
                LogEvent.verifyBackup.measure {
                    withContext(Dispatchers.Default) { NativeCore(site).use { draft.readBack(it, file, pass) } }
                }
            }
        }
        verify(enrollment === draft && current.setup == expected && draft.checked, "BACKUP_REQUIRED")
        mutable.update { it.copy(setup = expected.copy(checked = true)) }
    }
    fun dropDraft() {
        if (!current.idle) return
        enrollment?.close()
        enrollment = null
        mutable.update { it.copy(setup = null) }
    }
    fun submit(expected: SetupState) = perform(Operation.Submitting) {
        val draft = enrollment ?: invalid()
        verify(current.setup == expected && draft.checked && expected.checked && expected.ref == draft.device.ref, "BACKUP_REQUIRED")
        val site = unsigned().site
        LogEvent.confirmBackup.measure {
            vault.withGrant(auth) { grant ->
                verify(current.site == site && enrollment === draft && current.setup == expected, "IDENTITY_CHANGED")
                vault.stage(site, draft.device, grant, expected.replacing)
            }
        }
        enrollment = null
        mutable.update { it.copy(setup = null, receipt = null, missing = null) }
        draft.use {
            accounts(site)
            sendApplication(draft.device)
        }
    }
    private suspend fun sendApplication(device: LocalDevice) {
        val api = unsigned()
        // Once a new submission starts, an earlier 404 no longer proves that it is safe
        // to discard the only registration key. A lost reply needs a new /request check.
        mutable.update { it.copy(missing = null, receipt = null) }
        try { receipt(api.application(device, submit = true)) }
        catch (e: ChirpException) {
            val app = device.application
            if (app != null && app.formRejected(e)) {
                vault.reviseForm(api.site, device, app.copy(correcting = true))
                mutable.update { it.copy(missing = null, receipt = null) }
                accounts(api.site)
                invalid("INVALID_NAME")
            }
            throw e
        }
    }
    fun correctName(slot: IdentitySlot, input: String) = perform(Operation.Submitting) {
        verify(slot.pending && slot == current.choice?.pending && account == null, "IDENTITY_CHANGED")
        val next = (slot.application ?: invalid("IDENTITY_CHANGED")).renamed(input)
        val api = unsigned()
        vault.unlock(api.core, slot, auth).use { local ->
            vault.reviseForm(api.site, local, next)
            accounts(api.site)
            sendApplication(local)
        }
    }
    private fun receipt(response: Receipt) {
        mutable.update { it.copy(receipt = response, missing = null) }
    }
    fun checkRequest(slot: IdentitySlot, retry: Boolean = false) = perform(if (retry) Operation.Submitting else Operation.Checking) {
        verify(account == null && slot.pending && slot == current.choice?.pending && slot.application?.correcting == false)
        if (retry) verify(current.missing == slot, "APPLICATION_NOT_RECEIVED")
        val api = unsigned()
        vault.unlock(api.core, slot, auth).use { local ->
            try { if (retry) sendApplication(local) else receipt(unsigned().application(local, submit = false)) }
            catch (e: ChirpException) {
                if (e.code == "APPLICATION_NOT_RECEIVED") mutable.update { it.copy(missing = slot, receipt = null) }
                throw e
            }
        }
    }
    fun forget(slot: IdentitySlot) = perform(Operation.Clearing) {
        val site = current.site ?: invalid()
        verify(slot.pending && slot == current.choice?.pending && account == null)
        val rejected = current.receipt?.let { it.id == slot.application?.id && it.state == "rejected" } == true
        verify(slot.application?.registering != true || rejected || current.missing == slot || slot.application.correcting, "ACTIVATION_REQUIRED")
        NativeCore(site).use { vault.unlock(it, slot, auth).close() }
        vault.forgetPending(site, slot)
        mutable.update { it.copy(receipt = null, missing = null) }
        accounts(site)
    }

    fun login(slot: IdentitySlot) = perform(Operation.Unlocking) {
        resumeOnLaunch = false
        clearRecovery()
        signIn(slot, LoginMode.Manual)
    }

    fun loginPaired(attempt: PairingAttempt, expected: IdentitySlot) = perform(Operation.Unlocking) {
        val site = current.site ?: invalid("IDENTITY_REQUIRED")
        verify(account == null && current.attempt == attempt && current.comparison == null, "IDENTITY_CHANGED")
        val pairing = PairedLogin(site, current.choice, attempt, expected)
        pairing.check(site, vault.accountIndex(site))
        resumeOnLaunch = false
        signIn(expected, LoginMode.Manual, paired = pairing)
    }

    fun resumeLogin() = perform(Operation.Unlocking) {
        val attempt = pendingRecovery ?: invalid("SESSION_ENDED")
        unlockInterrupted(attempt)
    }
    private fun clearRecovery() {
        pendingRecovery?.close()
        pendingRecovery = null
        mutable.update { it.copy(interrupted = false) }
    }
    private suspend fun signIn(slot: IdentitySlot, mode: LoginMode, restoring: Recovery? = null, paired: PairedLogin? = null) =
        LogEvent.signIn.measure(started = true) { unlockAndLogin(slot, mode, restoring, paired) }

    private suspend fun unlockAndLogin(slot: IdentitySlot, mode: LoginMode, restoring: Recovery?, paired: PairedLogin?) {
        verify(account == null && current.comparison == null && enrollment == null, "IDENTITY_CHANGED")
        if (paired == null) {
            verify(current.canSignIn(slot), "IDENTITY_CHANGED")
        } else {
            verify(mode == LoginMode.Manual && restoring == null && current.site == paired.site && slot == paired.slot,
                "IDENTITY_CHANGED")
            paired.check(paired.site, AccountIndex(current.accounts, current.selected, current.attempt))
        }
        requireClock()
        val api = unsigned()
        verify(!app.pins.history(api.site, slot.account).denies(slot.device), "IDENTITY_BLACKLISTED")
        requireClock()
        val local = if (paired == null) vault.unlock(api.core, slot, auth) else vault.unlockPaired(api.core, paired, auth)
        var opened = api
        try {
            suspend fun finish() {
                requireClock()
                opened = unsigned()
                if (restoring != null) {
                    verify(local.ref == restoring.ref && local.application == null && opened.site == restoring.site &&
                        mode !is LoginMode.Manual && checkedSlot(restoring) == slot, "IDENTITY_CHANGED")
                }
                val result = try { opened.login(local, mode, ::requireClock, ::receipt) }
                catch (e: ChirpException) {
                    if (e.code == "APPLICATION_NOT_RECEIVED") mutable.update { it.copy(missing = slot, receipt = null) }
                    // A lost continuity marker permits this retry only after a new local unlock.
                    if (restoring == null || e.code != "REUNLOCK_IDLE" || mode !is LoginMode.Resume) throw e
                    opened.login(local, LoginMode.OnlyIfIdle, ::requireClock)
                }
                activate(opened, local, result, slot, paired)
            }
            if (restoring == null) finish() else recovery.runUnlocked {
                withTimeout(15_000) { finish() }
            }
        } catch (e: Throwable) {
            if (account?.local === local) return
            local.close()
            detach(opened)
            if ((slot.pending || paired != null) && current.site == api.site && account == null && currentCoroutineContext().isActive) {
                reconcileAccounts(api.site)
            }
            throw e
        }
    }
    private suspend fun activate(api: Tunnel, local: LocalDevice, login: Login, slot: IdentitySlot? = null, paired: PairedLogin? = null) {
        val session = ActiveAccount(api, local, login, app.pins, elapsed) { id, device ->
            if (account?.api === api) calls.group?.deny { it.account == id && (device == null || device == it.device) }
        }
        try {
            val signed = session.load()
            currentCoroutineContext().ensureActive()
            requireClock()
            verify(account == null && tunnel === api, "SESSION_ENDED")
            if (slot != null && (slot.pending || paired != null)) {
                // The paired device must pass the same server and identity checks
                // as a regular login before changing the user's selected account.
                // Stop accepting cancellation before committing a selection or
                // replacing the original local key. This also rejects stale taps.
                currentCoroutineContext().ensureActive()
                mutable.update { it.copy(busy = Operation.Saving) }
                withContext(NonCancellable) {
                    try {
                        if (paired != null) vault.selectPaired(paired, signed)
                        if (slot.pending) {
                            vault.promote(api.site, slot, signed)
                            local.application = null
                            mutable.update { it.copy(promoted = slot.copy(pending = false)) }
                        }
                    } finally {
                        if (current.site == api.site && tunnel === api) accounts(api.site)
                    }
                }
                currentCoroutineContext().ensureActive()
                requireClock()
                verify(account == null && tunnel === api, "SESSION_ENDED")
            }
            session.check()
            withContext(NonCancellable) {
                val index = vault.recordLogin(api.site, local.ref)
                if (tunnel === api) publishAccounts(api.site, index)
            }
            val review = issuedReminders(api.site, local.account)
            currentCoroutineContext().ensureActive()
            requireClock()
            verify(account == null && tunnel === api, "SESSION_ENDED")
            val snapshot = session.snapshot()
            val images = ProfileImages(viewModelScope, local.account, api::avatar)
            clearRecovery()
            account = session
            mutable.update { it.copy(signed = snapshot, connected = true, checkingOnWake = prompt == null, sessionId = it.sessionId + 1,
                images = images, receipt = null, missing = null, issued = review.orEmpty(), issuedUnavailable = review == null,
                launchConfirmation = null, promoted = null) }
            images.retain(snapshot.profiles.values.toList())
            session.changed = {
                if (account === session) {
                    val next = session.snapshot()
                    if (current.signed?.profiles !== next.profiles) images.retain(next.profiles.values.toList())
                    // A temporary closure or rename invalidates this attempt
                    // even if a later lobby update restores the original values.
                    val invalidCheck = checkingSwitch?.invalidReason(calls.admission, next.lobby)
                    if (invalidCheck != null) cancelOperation(current.ticket)
                    mutable.update { state ->
                        val reason = invalidCheck ?: state.switching?.invalidReason(calls.admission, next.lobby)
                        if (reason == null) state.copy(signed = next)
                        else state.copy(signed = next, switching = null, failure = state.failure ?: ClientFailure(reason))
                    }
                    calls.setRoomInfo(next.lobby.rooms, next.lobby.maintenance.active)
                }
            }
            session.trustChanged = { value -> if (account === session) calls.group?.updateTrust(value) }
            monitors = session.monitor(viewModelScope) { error -> ended(session, error) }
            LogEvent.loginAccepted.record()
        } catch (e: Throwable) {
            login.continuity.fill(0)
            if (account === session) reset(false)
            else session.retire(retainDevice = true)
            throw e
        }
    }

    /** Stop media immediately. The owner decides whether to keep the old device just long enough to resume. */
    private fun reset(keep: Boolean): Tunnel? {
        val previous = tunnel
        tunnel = null
        wake?.cancel()
        wake = null
        monitors?.cancel()
        monitors = null
        adminExpiry?.cancel()
        adminExpiry = null
        cancelComparison()
        closingExchange = null
        checkingSwitch = null
        account?.let { calls.endSession(it.api) }
        calls.audio.stopTest()
        account?.retire(keep)
        awaitingAdminReply = null
        account = null
        clearRecovery()
        enrollment?.close()
        enrollment = null
        current.images?.close()
        mutable.update {
            MainState(busy = it.busy, clock = it.clock, dynamicColor = it.dynamicColor, site = it.site,
                accounts = it.accounts, selected = it.selected, attempt = it.attempt, connected = it.connected,
                accountsUnavailable = it.accountsUnavailable, promoted = it.promoted,
                sessionId = it.sessionId + 1)
        }
        return previous
    }
    private fun ended(session: ActiveAccount, error: Exception) {
        if (account !== session) return
        val transient = session.canRestore(error)
        val checkLastChange = awaitingAdminReply === session ||
            current.failure?.code in setOf("ADMIN_UNKNOWN", "RESTORED_CHANGE_UNKNOWN")
        val interrupted = command
        command = null
        interrupted?.cancel()
        reset(keep = transient)?.close()
        mutable.update { it.copy(busy = null) }
        LogEvent.sessionEnded.record()
        if (!transient) {
            report(error.clientFailure().code)
            clearLaunch(session.api.site)
            return
        }
        val previous = session.login.continuity
        val local = session.local
        val site = session.api.site
        perform(Operation.Recovering) {
            val original = Recovery(site, local.ref, previous, checkLastChange)
            try {
                try {
                    recovery.runWhileActive {
                        refreshClock(manual = false)
                        requireClock()
                        withTimeout(8_000) {
                            for (attempt in 0..1) {
                                try {
                                    checkedSlot(original)
                                    val fresh = open(site)
                                    try {
                                        verify(local.bundle.verifyWith(fresh.core) == local.ref, "IDENTITY_CHANGED")
                                        val login = fresh.login(local, LoginMode.Resume(previous), ::requireClock)
                                        activate(fresh, local, login)
                                        break
                                    } finally {
                                        if (account?.api !== fresh) detach(fresh)
                                    }
                                } catch (e: Exception) {
                                    ensureActive()
                                    if (!e.interruption || attempt > 0) throw e
                                    delay(400)
                                }
                            }
                        }
                    }
                    mutable.update(original::restored)
                    return@perform
                } catch (e: Exception) {
                    currentCoroutineContext().ensureActive()
                    if (account?.local === local) return@perform
                    val forgotten = (e as? ChirpException)?.code == "REUNLOCK_IDLE"
                    if (!forgotten && !e.interruption) {
                        clearLaunch(site)
                        throw e
                    }
                    pendingRecovery = original.forUnlock(forgotten)
                    mutable.update { it.copy(interrupted = true) }
                }
            } finally {
                if (account?.local !== local) local.close()
                original.close()
            }
            pendingRecovery?.let { unlockInterrupted(it) }
        }
    }

    private suspend fun checkedSlot(expected: Recovery): IdentitySlot {
        verify(current.site == expected.site && current.selected == expected.ref.account, "IDENTITY_CHANGED")
        val slot = vault.accountIndex(expected.site).activeForRecovery(expected.ref)
        verify(slot == current.choice?.active, "IDENTITY_CHANGED")
        verify(!app.pins.history(expected.site, slot.account).denies(slot.device), "IDENTITY_BLACKLISTED")
        return slot
    }

    private suspend fun unlockInterrupted(expected: Recovery) {
        var retry = false
        try {
            // Do not show a biometric prompt until the original site is reachable and verified again.
            val slot = recovery.runWhileActive {
                requireClock()
                withTimeout(8_000) {
                    verify(pendingRecovery === expected && unsigned().site == expected.site, "IDENTITY_CHANGED")
                    checkedSlot(expected)
                }
            }
            signIn(slot, expected.previous?.let { LoginMode.Resume(it) } ?: LoginMode.OnlyIfIdle, expected)
            mutable.update(expected::restored)
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            retry = e.interruption || (e as? ChirpException)?.code in setOf("CLOCK_UNAVAILABLE", "CLOCK_OFFSET")
            if (!retry) clearLaunch(expected.site)
            throw e
        } finally {
            if (!retry && pendingRecovery === expected) clearRecovery()
        }
    }

    private fun clearLaunch(site: Site) {
        app.taskCleanup.launch { runCatching { vault.set("launch/${site.key}", null) } }
    }
    fun logout() {
        if (account == null || current.busy == Operation.SigningOut) return
        val old = command
        val exit = calls.exiting(old?.takeIf { current.busy?.joining == true })
        command = null
        old?.cancel()
        val retiring = reset(false) ?: return
        perform(Operation.SigningOut) {
            val failure = withContext(NonCancellable) {
                // Neither a failed preference write nor a slow room release should skip sign-out.
                val cleared = async {
                    runCatching { vault.set("launch/${retiring.site.key}", null) }.isSuccess
                }
                val confirmed = try {
                    exit.awaitRelease()
                    withTimeout(5_000) { retiring.post("/logout") }
                    true
                } catch (_: Exception) { false }
                finally { retiring.close() }
                when {
                    !confirmed -> "LOGOUT_UNCONFIRMED"
                    !cleared.await() -> "LAUNCH_CLEAR_FAILED"
                    else -> null
                }
            }
            LogEvent.logout.record()
            if (failure == null) done(Success.SignedOut) else report(failure)
        }
    }

    override fun onCleared() {
        val exit = calls.exiting(command?.takeIf { current.busy?.joining == true })
        val retiring = reset(false) ?: return
        app.taskCleanup.launch {
            try { exit.awaitRelease() }
            finally { retiring.close() }
        }
    }

    private fun active() = account?.also { it.check() } ?: invalid("SESSION_ENDED")
    private fun ensure(session: ActiveAccount) {
        verify(account === session, "SESSION_ENDED")
        session.check()
    }
    fun editProfile(session: Long, changes: ProfileDraft) {
        if (current.sessionId != session || account == null || !current.idle) return
        mutable.update { state ->
            if (state.profileDraft == changes) state else state.copy(profileDraft = changes,
                notice = state.notice.takeUnless { it == Success.Updated })
        }
    }
    fun saveProfile(session: Long, draft: ProfileDraft) = perform(Operation.Saving) {
        val s = active()
        verify(current.sessionId == session && current.profileDraft == draft, "IDENTITY_CHANGED")
        draft.save(s.snapshot().me.name, rename = { name ->
            val saved = s.api.updateName(s.local.account, name)
            ensure(s)
            s.apply(saved)
        }, avatar = { png ->
            ensure(s)
            val saved = s.api.updateAvatar(s.local.account, png)
            ensure(s)
            s.apply(saved)
        }) { next ->
            ensure(s)
            mutable.update { it.copy(profileDraft = next) }
        }
        done(Success.Updated)
    }
    fun editFriend(old: Friend, label: String?) = perform(Operation.Saving) {
        val s = active()
        if (label == null) LogEvent.removeFriend.measure { s.edit(old, null) } else {
            val next = label.trim()
            if (next == old.label) return@perform
            verify(Friend.validLabel(next), "INVALID_LABEL")
            s.edit(old, next)
        }
        ensure(s)
        done(Success.Updated)
    }
    fun loadDevices() = perform(Operation.Loading) { devices(active()) }
    // A local reminder isn't an authorization record. Its absence or read
    // failure must never suppress a verified server list or a revocation.
    private suspend fun issuedReminders(site: Site, id: String): List<String>? =
        try { vault.issued(site, id) } catch (_: ChirpException) { null }

    private suspend fun devices(s: ActiveAccount) {
        val list = s.api.devices(s.local.account)
        list.requireOwnDevice(s.local.ref)
        val issued = issuedReminders(s.api.site, s.local.account)
        ensure(s)
        mutable.update { it.copy(devices = list, issued = issued ?: it.issued, issuedUnavailable = issued == null) }
    }
    private suspend fun refreshChangedDevices(s: ActiveAccount, success: Success) {
        ensure(s)
        // The server has committed the change. Never offer another revocation
        // from the old list if the independent refresh fails.
        mutable.update { it.copy(devices = null, busy = Operation.Loading) }
        try { devices(s) } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            ensure(s)
            invalid("ADMIN_REFRESH")
        }
        done(success)
    }
    fun dismissIssued(fingerprint: String) = perform(Operation.Saving) {
        val s = active()
        verify(current.devices != null && fingerprint in current.issued, "IDENTITY_CHANGED")
        val updated = vault.review(s.api.site, s.local.account, fingerprint, false)
        ensure(s)
        mutable.update { it.copy(issued = updated, issuedUnavailable = false) }
    }
    fun revoke(device: RegisteredDevice) = perform(Operation.Saving) {
        val s = active()
        verify(exchange == null && current.revocable(device), "IDENTITY_CHANGED")
        val slot = current.choice?.active ?: invalid("IDENTITY_REQUIRED")
        vault.unlock(s.api.core, slot, auth).use { local ->
            ensure(s)
            verify(local.ref == s.local.ref, "IDENTITY_CHANGED")
            try {
                s.api.revoke(local, device, s.authority, confirmed = {
                    if (awaitingAdminReply === s) awaitingAdminReply = null
                }) {
                    ensure(s)
                    verify(exchange == null && current.revocable(device), "IDENTITY_CHANGED")
                    awaitingAdminReply = s
                    mutable.update { it.copy(devices = null) }
                }
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (awaitingAdminReply === s && (e.interruption || (e as? ChirpException)?.code == "INVALID_RESPONSE")) invalid("ADMIN_UNKNOWN")
                throw e
            } finally {
                if (awaitingAdminReply === s) awaitingAdminReply = null
            }
        }
        refreshChangedDevices(s, Success.Revoked)
    }
    fun dismissAttempt(site: Site, expected: PairingAttempt, saved: IdentitySlot?) = perform(Operation.Saving) {
        verify(!current.accountsUnavailable && current.site == site && account == null && exchange == null &&
            current.attempt == expected && expected.savedIn(current.accounts) == saved, "IDENTITY_CHANGED")
        withContext(NonCancellable) {
            val index = vault.dismissPairing(site, expected, saved)
            if (current.site == site && account == null && current.attempt == expected) {
                publishAccounts(site, index)
            }
        }
    }
    fun loadAdmin() {
        if (current.intent != null) return
        perform(Operation.Loading) { admin(active()) }
    }
    private suspend fun admin(s: ActiveAccount) {
        try {
            val data = (s.administration ?: invalid("DENIED")).read()
            ensure(s)
            val rooms = data.rooms.mapTo(mutableSetOf("")) { it.id }
            mutable.update { it.copy(adminData = data, adminNeedsRefresh = false,
                roomDrafts = it.roomDrafts.filterKeys(rooms::contains)) }
        } catch (e: Exception) {
            if (account === s) mutable.update { it.copy(adminNeedsRefresh = true) }
            throw e
        }
    }
    fun editRoom(session: Long, room: String, draft: RoomDraft) {
        if (session != current.sessionId || current.intent != null || current.signed?.admin != true) return
        mutable.update { it.copy(roomDrafts = if (draft == RoomDraft()) it.roomDrafts - room else it.roomDrafts + (room to draft)) }
    }
    fun prepareAdmin(action: AdminAction) = perform(Operation.Preparing) {
        val s = active()
        val service = s.administration ?: invalid("DENIED")
        verify(current.intent == null && current.comparison == null, "INTENT_EXPIRED")
        verify(current.currentTarget(action, calls.state.value), "CONFLICT")
        try {
            val prepared = service.prepare(action)
            ensure(s)
            verify(current.currentTarget(action, calls.state.value), "CONFLICT")
            mutable.update { it.copy(intent = prepared) }
            adminExpiry = viewModelScope.launch {
                delay((prepared.deadline - elapsed()).coerceAtLeast(0))
                if (current.intent === prepared) service.expire()
            }
        } catch (e: Exception) {
            service.close()
            throw e
        }
    }
    fun cancelAdmin() {
        adminExpiry?.cancel()
        adminExpiry = null
        account?.administration?.close()
        mutable.update { it.copy(intent = null) }
    }
    fun confirmAdmin(intent: Administration.Intent) = perform(Operation.Confirming) {
        val s = active()
        verify(current.intent === intent, "INTENT_EXPIRED")
        adminExpiry?.cancel()
        adminExpiry = null
        mutable.update { it.copy(intent = null) }
        val service = s.administration ?: invalid("DENIED")
        try {
            val action = intent.action
            verify(current.currentTarget(action, calls.state.value), "CONFLICT")
            awaitingAdminReply = s
            val response = try { service.confirm(intent) }
            finally { if (awaitingAdminReply === s) awaitingAdminReply = null }
            // Apply a confirmed denial before any secondary read, even if the affected session closes.
            if (action is AdminAction.Member) when (action.operation) {
                AdminAction.Member.Operation.Ban -> s.authority.denied(action.row.account, null)
                AdminAction.Member.Operation.BanDevice -> s.authority.denied(action.row.account, action.row.id)
                AdminAction.Member.Operation.Reset -> Unit
            }
            ensure(s)
            if (action is AdminAction.Kick && calls.admission?.room == action.room) {
                calls.group?.deny { it.entry == action.entry }
            }
            if (action is AdminAction.Member && action.operation == AdminAction.Member.Operation.Reset) {
                val profile = Profile.parse(response)
                verify(profile.id == action.row.account, "IDENTITY_CHANGED")
                s.apply(profile)
            }
            if (action is AdminAction.Room) {
                val key = action.room?.id.orEmpty()
                current.roomDrafts[key]?.let { editRoom(current.sessionId, key, it.committed(action.operation)) }
                if (action.operation in setOf(AdminAction.Room.Operation.Password, AdminAction.Room.Operation.Clear))
                    mutable.update { it.copy(passwordChange = RoomPasswordChange(key)) }
            }
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e.interruption || (e as? ChirpException)?.code == "INVALID_RESPONSE") invalid("ADMIN_UNKNOWN")
            throw e
        } finally {
            service.close()
            if (account === s && intent.action !is AdminAction.Kick) mutable.update { it.copy(adminNeedsRefresh = true) }
        }
        // Entry removal only changes the live room streams. No administration snapshot is needed.
        if (intent.action !is AdminAction.Kick) try { admin(s) } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (e is ExpiredAuthorization || (e as? ChirpException)?.code == "SESSION_ENDED") throw e
            invalid("ADMIN_REFRESH")
        }
        done(Success.Submitted)
    }

    fun enter(room: LobbyRoom, password: String) {
        if (!current.canJoin) return
        val source = calls.admission
        perform(if (source == null) Operation.Joining else Operation.CheckingRoom, room) {
            val s = active()
            if (source == null) {
                verify(room.canRequestPlace, "ROOM_FULL")
                room.reservationIn(s.snapshot().lobby)
                val checked = s.api.preflight(room.id, password)
                ensure(s)
                join(s, room, checked)
            } else {
                val next = RoomSwitch(source, room, password)
                verify(calls.state.value.canSwitchRooms, "FINISH_REQUEST_FIRST")
                checkSwitch(s, next) ?: return@perform
                mutable.update { it.copy(switching = next) }
            }
        }
    }

    private suspend fun checkSwitch(s: ActiveAccount, next: RoomSwitch): Preflight? {
        if (!next.stillInSource(calls.state.value)) return null
        next.validate(calls.admission, s.snapshot().lobby)
        checkingSwitch = next
        try {
            val checked = s.api.preflight(next.target.id, next.password)
            ensure(s)
            if (!next.stillInSource(calls.state.value)) return null
            next.validate(calls.admission, s.snapshot().lobby)
            return checked
        } catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            if (!next.stillInSource(calls.state.value)) return null
            throw e
        } finally {
            // A deliberate switch now owns the old room's withdrawal. Its
            // Leaving event must not cancel the new reservation.
            if (checkingSwitch === next) checkingSwitch = null
        }
    }
    fun cancelSwitch() { mutable.update { it.copy(switching = null) } }
    fun confirmSwitch(next: RoomSwitch) = perform(Operation.Switching, next.target) {
        verify(current.switching === next, "GROUP_STATE_CHANGED")
        cancelSwitch()
        val s = active()
        val checked = checkSwitch(s, next) ?: return@perform
        // Withdrawal publishes its own failure, even if this waiter is cancelled.
        // Never reserve a second room without a confirmed release of the first.
        if (!calls.leaveAndWait(next.source)) return@perform
        currentCoroutineContext().ensureActive()
        ensure(s)
        verify(!current.maintenance.active, "MAINTENANCE")
        join(s, next.target, checked)
    }
    private suspend fun join(s: ActiveAccount, room: LobbyRoom, checked: Preflight) {
        val place = calls.join(s.api, s.local, checked, destination = {
            ensure(s)
            room.reservationIn(s.snapshot().lobby)
        }) {
            ensure(s)
            verify(!current.maintenance.active, "MAINTENANCE")
            s.trust()
        } ?: return
        completedJoin = place.entry
        calls.setRoomInfo(s.snapshot().lobby.rooms, current.maintenance.active)
        mutable.update { it.copy(openedEntry = place.entry) }
    }
    fun showCall(actionId: String?) {
        if (account == null) return
        val entry = calls.entryForAction(actionId) ?: return
        // A verified return to the original call abandons a preview or a
        // pending recheck. An obsolete notification must not affect a join.
        if (checkingSwitch?.source?.entry == entry) cancelOperation(current.ticket)
        mutable.update { it.copy(openedEntry = entry, switching = null) }
    }
    fun entryShown() { mutable.update { it.copy(openedEntry = null) } }
    fun leave() {
        if (current.busy?.joining == true) cancelOperation(current.ticket)
        cancelSwitch()
        calls.leave()
    }

    private var exchange: DevicePairing? = null
    private var handshake: Job? = null
    private var expiry: Job? = null

    fun openFriend(target: PeerTarget, room: RoomVerification? = null, decline: Boolean = false) =
        perform(if (decline) Operation.Saving else Operation.Preparing) { openVerification(target, room, decline) }

    private suspend fun openVerification(target: PeerTarget, room: RoomVerification?, decline: Boolean) {
        awaitExchangeClose()
        val s = active()
        verify(exchange == null, "VERIFICATION_BUSY")
        dismissInvitation()
        val request = VerificationRequest.bind(target, room, calls.group?.targets.orEmpty())
        fun checkRequest() {
            ensure(s)
            verify(exchange == null, "VERIFICATION_BUSY")
            request.requireCurrent(calls.group?.targets.orEmpty())
        }
        if (target.invitation != null) {
            val fresh = s.freshInvitations()
            checkRequest()
            val exact = fresh.singleOrNull { request.accepting(it) == request } ?: invalid("VERIFICATION_ENDED")
            if (decline) {
                DevicePairing.decline(s.api, exact)
                ensure(s)
                s.removeInvitation(exact.id)
                return
            }
        } else verify(!decline, "VERIFICATION_ENDED")
        val pairing = try { DevicePairing.friend(s.api, s.local, request.target, s.authority, elapsed) }
        catch (e: ChirpException) {
            if (e.code != "SAS_PEER_BUSY" || e.status != 409 || target.invitation != null) throw e
            val matches = s.freshInvitations().filter { request.accepting(it) != null }
            checkRequest()
            mutable.update { it.copy(conflict = InvitationConflict(request, matches)) }
            return
        }
        try {
            currentCoroutineContext().ensureActive()
            checkRequest()
            target.invitation?.let { s.removeInvitation(it) }
            start(pairing, if (request.room != null) ComparisonKind.Room else ComparisonKind.Friend, request.room)
        } catch (e: Exception) {
            closeExchange(pairing)
            throw e
        }
    }
    fun accept(invitation: Invitation, room: RoomVerification? = null) = openFriend(PeerTarget.from(invitation), room)
    fun dismissInvitation() { mutable.update { it.copy(conflict = null) } }
    fun decline(invitation: Invitation, room: RoomVerification? = null) =
        openFriend(PeerTarget.from(invitation), room, decline = true)
    fun friendCode(raw: String) {
        val site = current.site ?: return
        try { openFriend(PeerTarget.parse(site, raw.trim())) }
        catch (_: Exception) { report("INVALID_FRIEND_CODE") }
    }
    fun requestDevice() = perform(Operation.Preparing) {
        verify(exchange == null && enrollment == null && current.attempt == null, "PENDING_PAIRING")
        requireClock()
        val api = unsigned()
        requireClock()
        val candidate = try { DevicePairing.request(api, elapsed) }
        catch (e: Throwable) {
            // An anonymous open may have reached the relay without returning its
            // ID. Only this pre-login connection can own that reservation.
            if (tunnel === api && account == null) detach(api)
            throw e
        }
        start(candidate, ComparisonKind.Request)
    }
    fun authorizeDevice(raw: String) = perform(Operation.Preparing) {
        awaitExchangeClose()
        val s = active()
        requireClock()
        verify(exchange == null, "VERIFICATION_BUSY")
        start(DevicePairing.authorize(s.api, s.local, raw.trim(), s.authority, elapsed), ComparisonKind.Authorize)
    }
    private fun start(p: DevicePairing, kind: ComparisonKind, room: RoomVerification? = null) {
        exchange = p
        mutable.update { it.copy(comparison = Comparison(p.session, kind, p.deadline, p.target, room, p.qr)) }
        expiry = viewModelScope.launch {
            delay((p.deadline - elapsed()).coerceAtLeast(1))
            if (p === exchange) { cancelComparison(); report("VERIFICATION_ENDED") }
        }
        handshake = viewModelScope.launch {
            try {
                checkTarget(room)
                val digits = p.compare()
                verify(p === exchange, "VERIFICATION_ENDED")
                val boundRoom = room ?: if (kind == ComparisonKind.Friend)
                    calls.group?.targets?.singleOrNull { it.peer == p.peer } else null
                checkTarget(boundRoom)
                val old = if (kind == ComparisonKind.Request) current.accounts.find { it.id == p.peer?.account }?.pending else null
                if (old?.application?.registering == true) throw ApplicationReview(old)
                mutable.update { it.copy(comparison = it.comparison?.copy(step = ComparisonStep.Compare, code = digits,
                    peer = p.peer, room = boundRoom, replacing = old)) }
                p.watch()
            } catch (e: Exception) {
                if (isActive && p === exchange) { cancelComparison(); fail(e) }
            }
        }
    }
    private fun checkTarget(target: RoomVerification?) {
        if (target != null) verify(calls.group?.targets?.contains(target) == true, "GROUP_STATE_CHANGED")
    }
    fun editComparisonLabel(id: String, label: String) {
        val shown = current.comparison ?: return
        if (shown.id == id && shown.step == ComparisonStep.Compare && label.length <= NOTE_DRAFT_LIMIT) {
            mutable.update { it.copy(comparison = shown.copy(labelDraft = label)) }
        }
    }
    fun cancelComparison(id: String) {
        if (current.comparison?.id == id && exchange?.session == id) cancelComparison()
    }
    private fun cancelComparison() {
        if (current.comparison?.step == ComparisonStep.Confirming) command?.cancel()
        stopComparison()
    }
    private fun stopComparison() {
        val p = exchange ?: return
        exchange = null
        expiry?.cancel()
        expiry = null
        handshake?.cancel()
        handshake = null
        mutable.update { it.copy(comparison = null) }
        closeExchange(p)
    }

    private fun closeExchange(pairing: DevicePairing) {
        closingExchange = app.taskCleanup.async {
            runCatching { withTimeout(4_000) { pairing.cancel() } }.isSuccess
        }
    }

    // The relay reserves one exchange per login. A quick retry waits for cancel,
    // without closing an active call or racing a final local identity write.
    private suspend fun awaitExchangeClose() {
        val closing = closingExchange ?: return
        val released = closing.await()
        if (closingExchange !== closing) return
        closingExchange = null
        if (!released && account == null) tunnel?.let(::detach)
    }

    fun confirmComparison(shown: Comparison, label: String) = perform(Operation.Confirming) {
        val p = exchange ?: invalid("VERIFICATION_ENDED")
        verify(current.comparison == shown && shown.id == p.session && shown.step == ComparisonStep.Compare, "VERIFICATION_ENDED")
        val digits = shown.code ?: invalid()
        val bound = shown.room ?: if (shown.kind == ComparisonKind.Friend)
            calls.group?.targets?.singleOrNull { it.peer == shown.peer } else null
        val nickname = label.trim()
        if (shown.kind in setOf(ComparisonKind.Friend, ComparisonKind.Room)) verify(Friend.validLabel(nickname), "INVALID_LABEL")
        // Only personal device pairing uses a network time sample. Every SAS flow
        // still checks the live session, elapsed deadline and any bound room.
        fun checkPairingClock() { if (shown.kind.needsNetworkClock) requireClock() }
        checkPairingClock()
        checkTarget(bound)
        val site = current.site ?: invalid()
        val api = tunnel ?: invalid("TUNNEL_CLOSED")
        val s = account
        mutable.update { it.copy(comparison = shown.copy(step = ComparisonStep.Confirming, room = bound)) }
        fun sameSession() = account === s && tunnel === api && current.site == site
        fun currentExchange() {
            verify(exchange === p && sameSession() && elapsed() < p.deadline, "VERIFICATION_ENDED")
            if (s != null) ensure(s)
            checkTarget(bound)
        }
        // Cancellation can race with an AtomicFile rename. Publish a committed
        // reminder or saved child even if the comparison closed during disk I/O,
        // without carrying it into another session or releasing another tag.
        suspend fun <T> persist(write: suspend () -> T, publish: (T) -> Unit) {
            currentCoroutineContext().ensureActive()
            currentExchange()
            requireClock()
            withContext(NonCancellable) {
                val value = try { write() } catch (e: Exception) {
                    if (sameSession() && s == null) reconcileAccounts(site)
                    throw e
                }
                if (sameSession()) publish(value)
            }
            currentCoroutineContext().ensureActive()
        }
        suspend fun complete(grant: IdentityVault.WriteGrant?) {
            currentExchange()
            checkPairingClock()
            if (shown.kind == ComparisonKind.Request) {
                // The consent tag lets the issuer sign. Check local denials and the exact
                // pending identity after user presence and before releasing that tag.
                val issuer = shown.peer ?: invalid("IDENTITY_CHANGED")
                verify(p.peer == issuer, "IDENTITY_CHANGED")
                val attempt = PairingAttempt.checked(issuer, checkNotNull(p.newId), app.pins.history(site, issuer.account))
                persist({ vault.rememberPairing(site, attempt, shown.replacing) }) {
                    mutable.update { it.copy(attempt = attempt) }
                }
            }
            currentExchange()
            handshake?.cancelAndJoin()
            handshake = null
            val result = p.confirm(digits,
                beforeTag = {
                    currentExchange()
                    if (bound != null) {
                        verify(bound.peer == p.peer, "IDENTITY_CHANGED")
                        (calls.group ?: invalid("GROUP_STATE_CHANGED")).requireSave(bound, p.session)
                    }
                    checkPairingClock()
                    currentExchange()
                },
                unlockIssuer = {
                    currentExchange()
                    requireClock()
                    val slot = current.choice?.active ?: invalid("IDENTITY_REQUIRED")
                    verify(slot.matches(checkNotNull(s).local.ref), "IDENTITY_CHANGED")
                    vault.unlock(api.core, slot, auth)
                },
                rememberIssued = { fingerprint ->
                    persist({ vault.review(site, checkNotNull(s).local.account, fingerprint, true) }) { updated ->
                        mutable.update { it.copy(issued = updated, issuedUnavailable = false, devices = null) }
                    }
                },
                checkIssuer = { currentExchange(); requireClock() })
            when (result) {
                is SasResult.Trusted -> {
                    currentExchange()
                    verify(result.peer == shown.peer, "IDENTITY_CHANGED")
                    checkNotNull(s).save(result.peer, nickname, ::currentExchange)
                    currentExchange()
                    if (bound != null) (calls.group ?: invalid("GROUP_STATE_CHANGED")).saved(bound, p.session)
                    LogEvent.addFriend.record()
                    done(Success.FriendSaved)
                }
                SasResult.Issued -> {
                    currentExchange()
                    stopComparison()
                    LogEvent.approveDevice.record()
                    refreshChangedDevices(checkNotNull(s), Success.Issued)
                }
                is SasResult.Paired -> result.child.use { child ->
                    currentExchange()
                    verify(review(child) == shown.replacing && child.account == shown.peer?.account, "IDENTITY_CHANGED")
                    persist({
                        vault.stage(site, child, checkNotNull(grant), shown.replacing)
                        vault.accountIndex(site)
                    }) { index -> publishAccounts(site, index, resetForm = true) }
                    done(Success.Paired)
                }
            }
        }
        try {
            if (shown.kind == ComparisonKind.Request) vault.withGrant(auth) { complete(it) } else complete(null)
        } finally { if (exchange === p) stopComparison() }
    }
}
