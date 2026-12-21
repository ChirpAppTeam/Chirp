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
    private var selectedRoom: String? = null
    private var joining: RoomAttempt? = null
    private var joinExpiry: Job? = null
    private var wake: Job? = null
    private var adminExpiry: Job? = null
    private var enrollment: Enrollment? = null
    private var pendingRecovery: Recovery? = null
    private var awaitingAdminReply: ActiveAccount? = null
    private val launchGate = LaunchLoginGate()
    // Keep sensitive transient UI routing and SAF picker tokens process-local, never in savedInstanceState.
    internal var audioPageEntry: String? = null
    internal class SetupUiState {
        var staged: List<String>? = null
        var exportingKey: String? = null
        var exportingPassword: String? = null
        var pickingKind: String? = null
        fun clear() {
            staged = null
            exportingKey = null
            exportingPassword = null
            pickingKind = null
        }
    }
    internal val setupUi = SetupUiState()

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
            val savedSites = vault.sites()
            val lastSite = savedSites.firstOrNull()
            if (lastSite != null) accounts(lastSite)
            val saved = vault.lastLogin(app.pins, ::isValidStoredAvatar)
            mutable.update {
                it.copy(sites = savedSites, lastLogin = saved, choosingSite = saved == null,
                    autoSignIn = saved?.autoSignIn ?: false)
            }
        }
        // NTP may finish before the vault opens. Recheck once the initial command
        // releases its slot instead of waiting for the next two-second clock tick.
        viewModelScope.launch {
            state.first { it.busy != Operation.Loading }
            tryLaunchLogin()
        }
        viewModelScope.launch {
            app.settings.dynamicColorFlow.catch { report("SETTINGS_FAILED") }.collect { enable ->
                mutable.update { it.copy(dynamicColor = enable) }
            }
        }
        viewModelScope.launch {
            app.settings.themeModeFlow.catch { report("SETTINGS_FAILED") }.collect { mode ->
                mutable.update { it.copy(themeMode = mode) }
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
            // Either the directory or the ordered room can deliver the second half of an invitation.
            combine(state, calls.state) { main, call -> call to main.roomChoices(call) }
                .collect { (call, choices) -> calls.invitations(call, choices) }
        }
        viewModelScope.launch {
            calls.state.collect { call ->
                checkRoomVerification(call)
                // A system or notification hangup bypasses the in-app leave
                // button. Stop both kinds of preflight while still in flight.
                val plan = joining
                if (plan != null && !plan.releasing && plan.preview?.stillInSource(call) == false) abort(plan)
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
            val pending = current.switching
            if (pending != null) cancelSwitch(pending)
            else completedJoin?.let { leave(it, confirmed = false) }
            return
        }
        if (current.busy == Operation.Recovering) clearRecovery()
        if (current.busy?.joining == true) {
            joining?.microphone?.stop()
            joining?.close()
            mutable.update { it.copy(cancellingJoin = true) }
        }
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
    private fun tryLaunchLogin() {
        val snapshot = current
        val saved = snapshot.lastLogin?.takeIf { it.autoSignIn } ?: return
        if (saved.site.needsLocalAccess && !app.hasLocalAccess()) {
            launchGate.disarm()
            return
        }
        val ready = prompt != null && snapshot.idle && !snapshot.connected && account == null &&
            snapshot.proposed == null && !snapshot.choosingSite && snapshot.siteInput == null &&
            snapshot.failure == null && snapshot.clock.ready
        if (launchGate.take(elapsed(), ready)) continueSaved(saved, automatic = true)
    }
    suspend fun checkClock(manual: Boolean = false) {
        refreshClock(manual)
        val status = current.clock.status
        launchGate.onClock(status == ClockStatus.OutOfSync || status == ClockStatus.Unavailable)
        tryLaunchLogin()
    }
    fun retryClock() { viewModelScope.launch { checkClock(true) } }
    fun enterForeground(authenticate: Authenticate) {
        prompt = authenticate
        recovery.resume()
        // Handler delays do not include deep sleep. Check the elapsed-time deadline
        // before either an unsigned pairing or a signed-in comparison can continue.
        calls.group?.checkOnWake()
        exchange?.let { if (elapsed() >= it.deadline) { cancelComparison(); report("VERIFICATION_ENDED") } }
        val live = account
        if (live == null) {
            tryLaunchLogin()
            return
        }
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
    fun membershipSounds(enable: Boolean) {
        viewModelScope.launch {
            try { app.settings.saveMembershipSounds(enable) }
            catch (e: Exception) { ensureActive(); calls.audio.reportError("SETTINGS_FAILED") }
        }
    }
    fun dynamicColor(enable: Boolean) {
        viewModelScope.launch {
            try { app.settings.saveDynamicColor(enable) }
            catch (e: Exception) { ensureActive(); report("SETTINGS_FAILED") }
        }
    }
    fun themeMode(mode: ThemeMode) {
        if (current.themeMode == mode) return
        LogEvent.changeTheme.record()
        viewModelScope.launch {
            try { app.settings.saveThemeMode(mode) }
            catch (e: Exception) { ensureActive(); report("SETTINGS_FAILED") }
        }
    }

    private suspend fun refreshSavedOverview() {
        val savedSites = vault.sites()
        val saved = vault.lastLogin(app.pins, ::isValidStoredAvatar)
        mutable.update { state ->
            state.copy(
                sites = savedSites,
                lastLogin = saved,
                choosingSite = if (saved == null) true else state.choosingSite,
                autoSignIn = if (state.signed != null) (saved?.autoSignIn ?: state.autoSignIn) else (saved?.autoSignIn ?: false),
            )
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
                mutable.update { it.copy(setup = null, missing = null, missingResubmit = null) }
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
    fun editSite() { launchGate.disarm() }
    fun showSiteChooser(show: Boolean) {
        if (!current.idle || current.connected || account != null) return
        if (!show && current.lastLogin == null) return
        editSite()
        mutable.update { it.copy(choosingSite = show, proposed = null, failure = null) }
    }
    fun manualSite(raw: String?) {
        if (!current.idle || current.connected || current.proposed != null || account != null) return
        if (raw != null && raw.utf8Length(4096) < 0) return report("INVALID_CODE")
        editSite()
        mutable.update { it.copy(siteInput = raw, failure = null) }
    }
    fun reviewSaved(site: Site): Boolean {
        if (!current.idle || current.connected || (site !in current.sites && current.site != site) ||
            current.proposed != null || account != null) return false
        editSite()
        mutable.update { it.copy(proposed = site, failure = null) }
        return true
    }
    fun selectEnteredSite(raw: String): Site? {
        if (current.siteInput != raw || !current.idle || current.proposed != null || account != null) return null
        offerSite(raw)
        return current.proposed
    }
    fun receiveSiteLink(raw: String) {
        val launching = launchGate.isArmed
        launchGate.disarm()
        if (account != null || tunnel != null || enrollment != null || pendingRecovery != null || exchange != null) return
        val site = current.incomingSite(raw, launching = launching) ?: return
        mutable.update { it.copy(proposed = site) }
    }
    fun offerSite(raw: String) {
        launchGate.disarm()
        if (current.connected || account != null || current.comparison != null || current.setup != null || current.interrupted ||
            current.busy !in listOf(null, Operation.Loading)) return report("FINISH_SESSION_FIRST")
        try {
            val candidate = Site.parse(raw)
            mutable.update { it.copy(proposed = candidate, siteInput = null, failure = null) }
        } catch (_: Exception) { report("INVALID_CODE") }
    }
    fun cancelSite() {
        if (current.idle && !current.connected) mutable.update { it.copy(proposed = null) }
    }
    fun useSite(site: Site) {
        if (site != current.proposed || current.connected || !current.idle) return
        launchGate.disarm()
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
                val savedSites = vault.sites()
                val saved = vault.lastLogin(app.pins, ::isValidStoredAvatar)
                if (tunnel === next) {
                    clearRecovery()
                    publishAccounts(site, index, resetForm = true)
                    mutable.update { it.copy(sites = savedSites, lastLogin = saved) }
                }
            }
            currentCoroutineContext().ensureActive()
            verify(tunnel === next && next.isOpen, "TUNNEL_CLOSED")
            mutable.update { it.copy(connected = true, proposed = null, siteInput = null, choosingSite = false) }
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
        launchGate.disarm()
        setupUi.clear()
        clearRecovery()
        tunnel?.close()
        tunnel = null
        mutable.update {
            it.copy(connected = false, choosingSite = it.lastLogin == null, receipts = emptyMap(),
                receiptNotice = null, missing = null, missingResubmit = null, discardReview = null)
        }
    }
    fun reviewApplication(site: Site, target: IdentitySlot) {
        if (current.site != site || current.reviewTarget != target || current.blocking) return
        perform(Operation.Loading) {
            verify(current.site == site && account == null && current.comparison == null && enrollment == null)
            vault.selectPending(site, target)
            clearRecovery()
            mutable.update { it.copy(selected = target.account, missing = null, missingResubmit = null, discardReview = null) }
        }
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
                    launchGate.disarm()
                    audioPageEntry = null
                    setupUi.clear()
                    clearRecovery()
                    tunnel?.close()
                    tunnel = null
                    mutable.update {
                        MainState(busy = it.busy, ticket = it.ticket, dynamicColor = it.dynamicColor,
                            themeMode = it.themeMode, clock = it.clock, choosingSite = true, sessionId = it.sessionId + 1)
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
    private suspend fun createDraft(
        beforePublish: (SetupState) -> Unit = {},
        build: (NativeCore) -> Enrollment,
    ): SetupState {
        val site = unsigned().site
        verify(enrollment == null, "PENDING_IDENTITY")
        var draft: Enrollment? = null
        try {
            val item = withContext(Dispatchers.Default) { NativeCore(site).use { build(it).also { value -> draft = value } } }
            val oldPending = review(item.device)
            val oldActive = current.accounts.find { it.id == item.device.account }?.active
            val form = SetupState(
                ref = item.device.ref,
                request = checkNotNull(item.device.application),
                checked = item.checked,
                replacing = oldPending,
                replacingActive = oldActive,
            )
            enrollment = item
            beforePublish(form)
            mutable.update { it.copy(setup = form, missing = null, missingResubmit = null, discardReview = null) }
            return form
        } finally { if (enrollment !== draft) draft?.close() }
    }
    fun register(name: String, recheck: BackupRecheck) = perform(Operation.Backup) {
        generateRecoveryPassword().using { pass ->
            LogEvent.createIdentity.measure {
                createDraft(beforePublish = { form -> recheck.bind(form, pass) }) { Enrollment.register(it, name, pass) }
            }
        }
    }
    fun recover(uri: Uri, password: String) = perform(Operation.Reading) {
        app.contentResolver.readBackup(uri).using { file ->
            password.utf8().using { pass -> LogEvent.restoreIdentity.measure { createDraft { Enrollment.recover(it, file, pass) } } }
        }
    }
    fun exportKeyBackup(uri: Uri, suggestedName: String, expected: SetupState, recheck: BackupRecheck) = perform(Operation.Saving) {
        val draft = enrollment ?: invalid("BACKUP_INVALID")
        verify(current.setup == expected && expected.request.registering && !expected.checked &&
            expected.ref == draft.device.ref && expected.request == draft.device.application, "BACKUP_REQUIRED")
        verify(uri != expected.passwordFile?.uri, "BACKUP_SAME_FILE")
        // The provider can still be writing when the task closes the draft.
        val file = draft.backup?.copyOf() ?: invalid("BACKUP_INVALID")
        file.using { app.contentResolver.saveDocument(uri, it) }
        val display = app.contentResolver.documentDisplayName(uri, suggestedName)
        savedBackup(expected, expected.copy(keyFile = SavedBackupFile(uri, display)), recheck)
    }
    fun exportPasswordBackup(uri: Uri, suggestedName: String, expected: SetupState, recheck: BackupRecheck) = perform(Operation.Saving) {
        val draft = enrollment ?: invalid("BACKUP_INVALID")
        verify(current.setup == expected && expected.request.registering && !expected.checked &&
            expected.ref == draft.device.ref && expected.request == draft.device.application, "BACKUP_REQUIRED")
        verify(uri != expected.keyFile?.uri, "BACKUP_SAME_FILE")
        verify(recheck.matches(expected), "BACKUP_PASSWORD_LOST")
        recheck.copyForPasswordExport(expected).using { pass -> app.contentResolver.saveDocument(uri, pass) }
        val display = app.contentResolver.documentDisplayName(uri, suggestedName)
        savedBackup(expected, expected.copy(passwordFile = SavedBackupFile(uri, display)), recheck)
    }
    // A completed picker belongs to one exact draft. Keep both documents on
    // read failure so providers without read-back can use the manual flow.
    private suspend fun savedBackup(expected: SetupState, saved: SetupState, recheck: BackupRecheck) {
        verify(current.setup == expected, "BACKUP_REQUIRED")
        val form = saved.copy(needsManualReadBack = false)
        mutable.update { if (it.setup == expected) it.copy(setup = form) else it }
        if (recheck.canReadBackOnSave(form)) readBack(form, recheck, null, null)
    }

    fun verifyBackups(expected: SetupState, recheck: BackupRecheck, keyUri: Uri? = null, passwordUri: Uri? = null) =
        perform(Operation.Reading) { readBack(expected, recheck, keyUri, passwordUri) }

    private suspend fun readBack(expected: SetupState, recheck: BackupRecheck, keyUri: Uri?, passwordUri: Uri?) {
        val draft = enrollment ?: invalid("BACKUP_INVALID")
        val site = current.site ?: invalid()
        val actualKey = keyUri ?: expected.keyFile?.uri ?: invalid("BACKUP_REQUIRED")
        val actualPass = passwordUri ?: expected.passwordFile?.uri ?: invalid("BACKUP_REQUIRED")
        verify(current.setup == expected && expected.exported && !expected.checked &&
            draft.device.ref == expected.ref && draft.device.application == expected.request, "BACKUP_REQUIRED")
        verify(actualKey != actualPass, "BACKUP_SAME_FILE")
        val automatic = keyUri == null && passwordUri == null
        try {
            app.contentResolver.readPasswordFile(actualPass).using { pass ->
                if (recheck.matches(expected)) {
                    recheck.copyForVerify(expected).using { known ->
                        verify(java.security.MessageDigest.isEqual(known, pass), "BACKUP_PASSWORD_MISMATCH")
                    }
                }
                app.contentResolver.readBackup(actualKey).using { file ->
                    LogEvent.verifyBackup.measure {
                        withContext(Dispatchers.Default) { NativeCore(site).use { draft.readBack(it, file, pass) } }
                    }
                }
            }
        } catch (e: ChirpException) {
            if (automatic && e.code == "DOCUMENT_UNAVAILABLE") {
                mutable.update {
                    if (it.setup == expected) it.copy(setup = expected.copy(needsManualReadBack = true)) else it
                }
            }
            throw e
        }
        verify(enrollment === draft && current.setup == expected && draft.checked, "BACKUP_REQUIRED")
        recheck.clear()
        mutable.update { it.copy(setup = expected.copy(checked = true, needsManualReadBack = false)) }
    }

    fun verifyBackupsWithTypedPassword(keyUri: Uri, expected: SetupState, typedPassword: String, recheck: BackupRecheck) =
        perform(Operation.Reading) {
            val draft = enrollment ?: invalid("BACKUP_INVALID")
            val site = current.site ?: invalid()
            verify(current.setup == expected && expected.exported && !expected.checked &&
                draft.device.ref == expected.ref && draft.device.application == expected.request, "BACKUP_REQUIRED")
            typedPassword.utf8().using { pass ->
                verify(isGeneratedPasswordBytes(pass), "BACKUP_PASSWORD_MISMATCH")
                if (recheck.matches(expected)) {
                    recheck.copyForVerify(expected).using { known ->
                        verify(java.security.MessageDigest.isEqual(known, pass), "BACKUP_PASSWORD_MISMATCH")
                    }
                }
                app.contentResolver.readBackup(keyUri).using { file ->
                    LogEvent.verifyBackup.measure {
                        withContext(Dispatchers.Default) { NativeCore(site).use { draft.readBack(it, file, pass) } }
                    }
                }
            }
            verify(enrollment === draft && current.setup == expected && draft.checked, "BACKUP_REQUIRED")
            recheck.clear()
            mutable.update { it.copy(setup = expected.copy(checked = true, needsManualReadBack = false)) }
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
        val stagedSlot = LogEvent.confirmBackup.measure {
            vault.withGrant(auth) { grant ->
                verify(current.site == site && enrollment === draft && current.setup == expected, "IDENTITY_CHANGED")
                vault.stage(site, draft.device, grant, expected.replacing)
            }
        }
        enrollment = null
        mutable.update { it.copy(setup = null, missing = null, missingResubmit = null, discardReview = null) }
        draft.use {
            accounts(site)
            refreshSavedOverview()
            sendApplication(draft.device, stagedSlot)
        }
    }
    private suspend fun sendApplication(device: LocalDevice, slot: IdentitySlot?) {
        val api = unsigned()
        val key = slot?.let { ReceiptKey.forSlot(api.site, it) }
        // Once a new submission starts, an earlier 404 no longer proves that it is safe
        // to discard the only registration key. A lost reply needs a new /request check.
        mutable.update { state ->
            state.copy(
                missing = null,
                missingResubmit = null,
                receipts = if (key != null) state.receipts - key else state.receipts,
            )
        }
        try {
            val response = api.application(device, submit = true)
            recordReceipt(api.site, response, slot, checked = false)
        } catch (e: ChirpException) {
            val app = device.application
            if (app != null && app.formRejected(e)) {
                vault.reviseForm(api.site, device, app.copy(correcting = true))
                mutable.update { state ->
                    state.copy(missing = null, missingResubmit = null,
                        receipts = if (key != null) state.receipts - key else state.receipts)
                }
                accounts(api.site)
                invalid("INVALID_NAME")
            }
            throw e
        }
    }
    fun correctName(slot: IdentitySlot, input: String) = perform(Operation.Submitting) {
        verify(slot.pending && current.accounts.any { it.pending?.sameIdentity(slot) == true } && account == null, "IDENTITY_CHANGED")
        val next = (slot.application ?: invalid("IDENTITY_CHANGED")).renamed(input)
        val api = unsigned()
        vault.unlock(api.core, slot, auth, requireSelected = false).use { local ->
            vault.reviseForm(api.site, local, next)
            accounts(api.site)
            val updated = current.accounts.find { it.id == slot.account }?.pending
            sendApplication(local, updated)
        }
    }
    private fun recordReceipt(site: Site, response: Receipt, slot: IdentitySlot?, checked: Boolean, showDialog: Boolean = true) {
        val key = ReceiptKey.forReceipt(site, response)
        mutable.update { state ->
            state.copy(
                receipts = state.receipts + (key to response),
                missing = state.missing?.takeUnless { it.account == response.account && it.application?.id == response.id },
                missingResubmit = null,
                receiptNotice = if (showDialog) ReceiptNotice(site, response, slot, checked) else state.receiptNotice,
            )
        }
    }
    fun dismissReceiptNotice() { mutable.update { it.copy(receiptNotice = null) } }
    fun dismissDiscardReview() { mutable.update { it.copy(discardReview = null) } }
    fun dismissMissingResubmit() { mutable.update { it.copy(missingResubmit = null) } }

    fun checkRequest(slot: IdentitySlot) = perform(Operation.Checking) {
        verify(account == null && slot.pending && current.accounts.any { it.pending?.sameIdentity(slot) == true } &&
            slot.application?.correcting == false, "IDENTITY_CHANGED")
        val api = unsigned()
        try {
            val response = api.checkApplication(slot)
            recordReceipt(api.site, response, slot, checked = true)
        } catch (e: ChirpException) {
            if (e.code == "APPLICATION_NOT_RECEIVED") {
                val key = ReceiptKey.forSlot(api.site, slot)
                mutable.update { state ->
                    state.copy(
                        missing = slot,
                        missingResubmit = slot,
                        receipts = if (key != null) state.receipts - key else state.receipts,
                    )
                }
                return@perform
            }
            throw e
        }
    }

    fun resubmitRequest(slot: IdentitySlot) = perform(Operation.Submitting) {
        verify(account == null && slot.pending && current.accounts.any { it.pending?.sameIdentity(slot) == true } &&
            current.missing?.sameIdentity(slot) == true && slot.application?.correcting == false, "APPLICATION_NOT_RECEIVED")
        mutable.update { it.copy(missingResubmit = null) }
        val api = unsigned()
        vault.unlock(api.core, slot, auth, requireSelected = false).use { local ->
            // Recheck the server first; only resend if the application is still missing.
            val existing = try { unsigned().checkApplication(slot) }
            catch (e: ChirpException) {
                if (e.code == "APPLICATION_NOT_RECEIVED") null else throw e
            }
            if (existing != null) {
                recordReceipt(api.site, existing, slot, checked = true)
                return@perform
            }
            sendApplication(local, slot)
        }
    }

    fun prepareDiscard(slot: IdentitySlot) = perform(Operation.Checking) {
        verify(account == null && slot.pending && current.accounts.any { it.pending?.sameIdentity(slot) == true }, "IDENTITY_CHANGED")
        val api = unsigned()
        if (slot.application?.registering == true) {
            val receipt = try { api.checkApplication(slot) }
            catch (e: ChirpException) {
                if (e.code == "APPLICATION_NOT_RECEIVED") null else throw e
            }
            if (receipt == null) {
                val key = ReceiptKey.forSlot(api.site, slot)
                mutable.update { state ->
                    state.copy(
                        missing = slot,
                        receipts = if (key != null) state.receipts - key else state.receipts,
                        discardReview = DiscardReview(api.site, slot, DiscardStatus.Missing),
                    )
                }
                return@perform
            }
            if (receipt.state == "approved") {
                recordReceipt(api.site, receipt, slot, checked = true)
                return@perform
            }
            recordReceipt(api.site, receipt, slot, checked = true, showDialog = false)
            val status = if (receipt.state == "rejected") DiscardStatus.Rejected else DiscardStatus.Pending
            mutable.update { it.copy(discardReview = DiscardReview(api.site, slot, status)) }
        } else {
            mutable.update { it.copy(discardReview = DiscardReview(api.site, slot, DiscardStatus.NonRegistration)) }
        }
    }

    fun confirmDiscard(review: DiscardReview) = perform(Operation.Clearing) {
        verify(account == null && current.site == review.site && current.discardReview == review, "IDENTITY_CHANGED")
        mutable.update { it.copy(discardReview = null) }
        val slot = review.slot
        val site = review.site
        val api = unsigned()
        val currentPending = vault.accountIndex(site).choices.find { it.id == slot.account }?.pending
        verify(currentPending != null && currentPending.sameIdentity(slot), "IDENTITY_CHANGED")
        // Require user presence on the exact staged device before clearing keys.
        vault.unlock(api.core, slot, auth, requireSelected = false).close()
        // Recheck after confirmation: approval may have won the race while the dialog was open,
        // or the server may have become unreachable (unknown status must never clear local keys).
        if (slot.application?.registering == true) {
            val latest = try { unsigned().checkApplication(slot) }
            catch (e: ChirpException) {
                if (e.code == "APPLICATION_NOT_RECEIVED") null else throw e
            }
            if (latest != null) {
                if (latest.state == "approved") {
                    recordReceipt(site, latest, slot, checked = true)
                    return@perform
                }
                if (latest.state != "rejected" && !(latest.state == "pending" && review.status == DiscardStatus.Pending)) {
                    recordReceipt(site, latest, slot, checked = true, showDialog = false)
                    invalid("ACTIVATION_REQUIRED")
                }
            }
        }
        val key = ReceiptKey.forSlot(site, slot)
        vault.forgetPending(site, slot)
        mutable.update { state ->
            state.copy(
                receipts = if (key != null) state.receipts - key else state.receipts,
                missing = state.missing?.takeUnless { it.sameIdentity(slot) },
                missingResubmit = null,
            )
        }
        accounts(site)
        refreshSavedOverview()
    }

    fun continueSaved(saved: SavedLogin, automatic: Boolean) {
        launchGate.disarm()
        if (account != null || current.connected || !current.idle || current.lastLogin != saved) return
        perform(Operation.OpeningSavedSite) {
            requireClock()
            val fresh = vault.lastLogin(app.pins, ::isValidStoredAvatar)
            verify(fresh == saved && (!automatic || fresh.autoSignIn), "IDENTITY_CHANGED")
            verify(!app.pins.history(saved.site, saved.slot.account).denies(saved.slot.device), "IDENTITY_BLACKLISTED")
            val api = open(saved.site)
            var local: LocalDevice? = null
            try {
                val index = vault.accountIndex(saved.site)
                verify(index.attempt == null && index.pickup == null &&
                    index.choices.find { it.id == saved.slot.account }?.let {
                        it.pending == null && it.active?.sameIdentity(saved.slot) == true
                    } == true && index.selected == saved.slot.account, "IDENTITY_CHANGED")
                // Close the full-screen connecting cover before showing the system biometric prompt.
                mutable.update { it.copy(busy = Operation.Unlocking) }
                requireClock()
                val device = vault.unlock(api.core, saved.slot, auth, requireSelected = true)
                local = device
                requireClock()
                val previous = vault.savedLoginMarker(saved, device)
                val result = try {
                    resumeAfterUnlock(previous) { mode -> api.login(device, mode, ::requireClock) }
                } catch (_: ConditionalLoginDenied) {
                    // Taking over another login requires explicit consent and a fresh unlock.
                    device.close()
                    publishAccounts(saved.site, index, resetForm = true)
                    mutable.update { it.copy(connected = true, failure = ClientFailure("SAVED_LOGIN_DENIED")) }
                    return@perform
                } finally { previous?.fill(0) }
                activate(api, device, result, saved.slot, paired = null, rememberAutoSignIn = null)
            } catch (e: Throwable) {
                if (local != null && account?.local === local) return@perform
                local?.close()
                detach(api)
                throw e
            }
        }
    }

    fun login(slot: IdentitySlot, rememberAutoSignIn: Boolean) = perform(Operation.Unlocking) {
        launchGate.disarm()
        setupUi.clear()
        clearRecovery()
        signIn(slot, rememberAutoSignIn = rememberAutoSignIn)
    }

    fun loginPaired(attempt: PairingAttempt, expected: IdentitySlot, rememberAutoSignIn: Boolean) = perform(Operation.Unlocking) {
        val site = current.site ?: invalid("IDENTITY_REQUIRED")
        verify(account == null && current.attempt == attempt && current.pickup == null && current.comparison == null, "IDENTITY_CHANGED")
        val pairing = PairedLogin(site, current.choice, attempt, expected)
        pairing.check(site, vault.accountIndex(site))
        launchGate.disarm()
        signIn(expected, paired = pairing, rememberAutoSignIn = rememberAutoSignIn)
    }

    fun setAutoSignIn(enabled: Boolean) = perform(Operation.Saving) {
        val s = active()
        vault.setAutoSignIn(s.api.site, s.local.ref, enabled)
        ensure(s)
        mutable.update { it.copy(autoSignIn = enabled) }
        refreshSavedOverview()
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
    private suspend fun signIn(
        slot: IdentitySlot,
        restoring: Recovery? = null,
        paired: PairedLogin? = null,
        rememberAutoSignIn: Boolean? = null,
    ) = LogEvent.signIn.measure(started = true) { unlockAndLogin(slot, restoring, paired, rememberAutoSignIn) }

    private suspend fun unlockAndLogin(
        slot: IdentitySlot,
        restoring: Recovery?,
        paired: PairedLogin?,
        rememberAutoSignIn: Boolean?,
    ) {
        verify(account == null && current.comparison == null && enrollment == null, "IDENTITY_CHANGED")
        if (paired == null) {
            verify(current.canSignIn(slot), "IDENTITY_CHANGED")
        } else {
            verify(restoring == null && current.site == paired.site && slot.sameIdentity(paired.slot),
                "IDENTITY_CHANGED")
            paired.check(paired.site, AccountIndex(current.accounts, current.selected, current.attempt, current.pickup))
        }
        requireClock()
        val api = unsigned()
        verify(!app.pins.history(api.site, slot.account).denies(slot.device), "IDENTITY_BLACKLISTED")
        requireClock()
        val local = if (paired == null) vault.unlock(api.core, slot, auth, requireSelected = restoring != null)
            else vault.unlockPaired(api.core, paired, auth)
        var opened = api
        try {
            suspend fun finish() {
                requireClock()
                opened = unsigned()
                val result = if (restoring != null) {
                    verify(local.ref == restoring.ref && local.application == null && opened.site == restoring.site &&
                        checkedSlot(restoring).sameIdentity(slot), "IDENTITY_CHANGED")
                    resumeAfterUnlock(restoring.previous) { mode -> opened.login(local, mode, ::requireClock) }
                } else try {
                    opened.login(local, LoginMode.Manual, ::requireClock) { r ->
                        recordReceipt(opened.site, r, slot, checked = true, showDialog = false)
                    }
                } catch (e: ChirpException) {
                    if (e.code == "APPLICATION_NOT_RECEIVED") {
                        val key = ReceiptKey.forSlot(opened.site, slot)
                        mutable.update { state ->
                            state.copy(missing = slot, receipts = if (key != null) state.receipts - key else state.receipts)
                        }
                    }
                    throw e
                }
                activate(opened, local, result, slot, paired, rememberAutoSignIn)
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
    private fun backfillOwnAvatar(session: ActiveAccount, profile: Profile, png: ByteArray) {
        viewModelScope.launch {
            if (account !== session || profile.id != session.local.account || profile.avatarRevision == null) return@launch
            runCatching {
                vault.updateSavedProfile(session.api.site, session.local.ref, profile.name, profile.avatarRevision, png)
                if (account === session) refreshSavedOverview()
            }
        }
    }
    private suspend fun activate(
        api: Tunnel,
        local: LocalDevice,
        login: Login,
        slot: IdentitySlot? = null,
        paired: PairedLogin? = null,
        rememberAutoSignIn: Boolean? = null,
    ) {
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
            val snapshot = session.snapshot()
            var savedOverview: Pair<List<Site>, SavedLogin?>? = null
            withContext(NonCancellable) {
                vault.selectSite(api.site)
                val index = vault.recordLogin(api.site, local.ref, login.continuity, snapshot.me.name,
                    snapshot.me.avatarRevision, rememberAutoSignIn)
                savedOverview = vault.sites() to vault.lastLogin(app.pins, ::isValidStoredAvatar)
                if (tunnel === api) publishAccounts(api.site, index)
            }
            val review = issuedReminders(api.site, local.account)
            currentCoroutineContext().ensureActive()
            requireClock()
            verify(account == null && tunnel === api, "SESSION_ENDED")
            val images = ProfileImages(viewModelScope, local.account, api::avatar) { profile, png ->
                backfillOwnAvatar(session, profile, png)
            }
            clearRecovery()
            account = session
            val (savedSites, savedLogin) = savedOverview ?: (current.sites to current.lastLogin)
            mutable.update {
                it.copy(
                    site = api.site,
                    sites = savedSites,
                    lastLogin = savedLogin,
                    choosingSite = false,
                    autoSignIn = savedLogin?.autoSignIn ?: (rememberAutoSignIn ?: it.autoSignIn),
                    signed = snapshot,
                    connected = true,
                    checkingOnWake = prompt == null,
                    sessionId = it.sessionId + 1,
                    images = images,
                    receipts = emptyMap(),
                    receiptNotice = null,
                    missing = null,
                    missingResubmit = null,
                    discardReview = null,
                    issued = review.orEmpty(),
                    issuedUnavailable = review == null,
                    promoted = null,
                )
            }
            images.retain(snapshot.profiles.values.toList())
            session.changed = {
                if (account === session) {
                    val next = session.snapshot()
                    if (current.signed?.profiles !== next.profiles) images.retain(next.profiles.values.toList())
                    // A temporary closure or rename invalidates this attempt
                    // even if a later lobby update restores the original values.
                    val plan = joining
                    if (plan != null && !current.cancellingJoin) plan.invalidReason(next.lobby)?.let { abort(plan, it) }
                    mutable.update { it.copy(signed = next) }
                    checkRoomVerification(calls.state.value)
                    calls.setRoomInfo(next.lobby.rooms, next.lobby.maintenance.active)
                }
            }
            session.roomDevices = { calls.group?.protectedDevices().orEmpty() }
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
        joining?.let(::forgetAttempt)
        selectedRoom = null
        completedJoin = null
        account?.let { calls.endSession(it.api) }
        calls.audio.stopTest()
        account?.retire(keep)
        awaitingAdminReply = null
        account = null
        clearRecovery()
        enrollment?.close()
        enrollment = null
        audioPageEntry = null
        setupUi.clear()
        current.images?.close()
        mutable.update {
            MainState(busy = it.busy, clock = it.clock, dynamicColor = it.dynamicColor, themeMode = it.themeMode, site = it.site,
                sites = it.sites, lastLogin = it.lastLogin, choosingSite = it.lastLogin == null,
                autoSignIn = it.lastLogin?.autoSignIn ?: false,
                accounts = it.accounts, selected = it.selected, attempt = it.attempt, pickup = it.pickup,
                connected = it.connected, accountsUnavailable = it.accountsUnavailable, promoted = it.promoted,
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
        verify(current.choice?.active?.sameIdentity(slot) == true, "IDENTITY_CHANGED")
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
            signIn(slot, restoring = expected)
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
        app.taskCleanup.launch {
            runCatching {
                vault.clearLaunchSession(site)
                val saved = vault.lastLogin(app.pins, ::isValidStoredAvatar)
                mutable.update { it.copy(lastLogin = saved, autoSignIn = saved?.autoSignIn ?: false) }
            }
        }
    }
    fun logout() {
        if (account == null || current.busy == Operation.SigningOut) return
        launchGate.disarm()
        val old = command
        val exit = calls.exiting(old?.takeIf { current.busy?.joining == true })
        command = null
        old?.cancel()
        val retiring = reset(false) ?: return
        mutable.update { it.copy(connected = false) }
        perform(Operation.SigningOut) {
            val failure = withContext(NonCancellable) {
                // Neither a failed preference write nor a slow room release should skip sign-out.
                val cleared = async {
                    runCatching { vault.clearLaunchSession(retiring.site) }.isSuccess
                }
                val confirmed = try {
                    exit.awaitRelease()
                    withTimeout(5_000) { retiring.post("/logout") }
                    true
                } catch (_: Exception) { false }
                finally { retiring.close() }
                val launchCleared = cleared.await()
                runCatching { refreshSavedOverview() }
                when {
                    !confirmed -> "LOGOUT_UNCONFIRMED"
                    !launchCleared -> "LAUNCH_CLEAR_FAILED"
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
            runCatching {
                val index = vault.updateSavedProfile(s.api.site, s.local.ref, saved.name, saved.avatarRevision, null)
                if (account === s) {
                    publishAccounts(s.api.site, index)
                    refreshSavedOverview()
                }
            }
        }, avatar = { png ->
            ensure(s)
            val saved = s.api.updateAvatar(s.local.account, png)
            ensure(s)
            s.apply(saved)
            runCatching {
                val index = vault.updateSavedProfile(s.api.site, s.local.ref, saved.name, saved.avatarRevision, png)
                if (account === s) {
                    publishAccounts(s.api.site, index)
                    refreshSavedOverview()
                }
            }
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
    fun loadTrustUsage(show: (TrustUsage) -> Unit) = perform(Operation.Loading) {
        val s = active()
        val usage = s.trustUsage()
        ensure(s)
        show(usage)
    }

    fun previewForget(version: Long, selected: List<SeenDevice>, show: (ForgetPreview) -> Unit) = perform(Operation.Loading) {
        val s = active()
        val preview = s.previewForget(version, selected)
        ensure(s)
        show(preview)
    }

    fun forgetSeen(confirmed: ForgetPreview) = perform(Operation.Saving) {
        val s = active()
        s.forgetSeen(confirmed)
        ensure(s)
        done(Success.Forgotten)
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
            current.pickup == null && current.attempt == expected &&
            expected.savedIn(current.accounts)?.let { s -> saved != null && s.sameIdentity(saved) } ?: (saved == null), "IDENTITY_CHANGED")
        withContext(NonCancellable) {
            val index = vault.dismissPairing(site, expected, saved)
            if (current.site == site && account == null && current.attempt == expected) {
                publishAccounts(site, index)
                refreshSavedOverview()
            }
        }
    }
    fun collectPickup(expected: PairingPickupSummary) = perform(Operation.Confirming) {
        launchGate.disarm()
        requireClock()
        val api = unsigned()
        verify(account == null && exchange == null && enrollment == null &&
            current.pickup == expected && current.attempt == PairingAttempt(expected.account, expected.device),
            "IDENTITY_CHANGED")
        requireClock()
        val child = vault.unlockPickup(api.core, expected, auth).use { ticket ->
            requireClock()
            ticket.collect(unsigned(), api.core)
        }
        child.use { device ->
            verify(review(device)?.let { old -> expected.replacing != null && old.sameIdentity(expected.replacing) }
                ?: (expected.replacing == null), "REPLACEMENT_REQUIRED")
            vault.withGrant(auth) { grant ->
                verify(current.site == api.site && account == null && current.pickup == expected, "IDENTITY_CHANGED")
                vault.stageFromPickup(api.site, device, grant, expected)
            }
            accounts(api.site)
            refreshSavedOverview()
            done(Success.Paired)
        }
    }
    fun discardPickup(expected: PairingPickupSummary) = perform(Operation.Clearing) {
        val site = current.site ?: invalid("IDENTITY_REQUIRED")
        verify(account == null && exchange == null && current.pickup == expected, "IDENTITY_CHANGED")
        val index = vault.discardPickup(site, expected, auth)
        publishAccounts(site, index)
        refreshSavedOverview()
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
        verify(current.currentTarget(action, calls.state.value, elapsed()), "CONFLICT")
        try {
            val prepared = service.prepare(action)
            ensure(s)
            verify(current.currentTarget(action, calls.state.value, elapsed()), "CONFLICT")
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
            verify(current.currentTarget(action, calls.state.value, elapsed()), "CONFLICT")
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

    fun refreshRooms() {
        if (current.blocking || account == null) return
        perform(Operation.RefreshingRooms) { active().refreshLobby() }
    }

    fun roomSelection(session: Long, id: String?) {
        if (current.sessionId != session) return
        selectedRoom = id
        joining?.takeIf { it.target.id != id }?.let { abort(it) }
    }

    private fun forgetAttempt(plan: RoomAttempt) {
        calls.forget(plan.microphone)
        plan.close()
        if (joining !== plan) return
        joinExpiry?.cancel()
        joinExpiry = null
        joining = null
        mutable.update { it.copy(switching = null) }
    }

    private fun abort(plan: RoomAttempt, reason: String? = null) {
        if (joining !== plan || current.cancellingJoin) return
        if (current.busy?.joining == true) cancelOperation(current.ticket) else forgetAttempt(plan)
        if (reason != null) report(reason)
    }

    fun enter(session: Long, expected: Admission?, room: LobbyRoom, password: String) {
        if (!current.canJoin || current.sessionId != session || selectedRoom != room.id || joining != null) return
        val source = calls.admission
        if (source != expected) return
        perform(if (source == null) Operation.Joining else Operation.CheckingRoom, room) {
            val s = active()
            if (source != null) verify(calls.state.value.canSwitchRooms, "FINISH_REQUEST_FIRST")
            val plan = RoomAttempt(s.api, room, source, password, elapsed, lobby = {
                ensure(s)
                verify(selectedRoom == room.id, "GROUP_STATE_CHANGED")
                s.snapshot().lobby
            }, current = { calls.admission })
            joining = plan
            calls.expect(plan.microphone)
            joinExpiry = viewModelScope.launch {
                delay(plan.expires - elapsed())
                abort(plan, "CONFIRMATION_EXPIRED")
            }
            if (source == null) submit(s, plan, null)
            else try {
                val preview = plan.inspect()
                verify(preview.stillInSource(calls.state.value), "GROUP_STATE_CHANGED")
                mutable.update { it.copy(switching = preview) }
            } catch (e: Throwable) {
                forgetAttempt(plan)
                throw e
            }
        }
    }

    fun cancelSwitch(next: RoomSwitch) {
        if (current.switching === next) joining?.let { abort(it) }
    }

    fun confirmSwitch(next: RoomSwitch) {
        val plan = joining ?: return
        if (current.switching !== next || plan.preview !== next || !current.idle) return
        perform(Operation.Switching, next.target) {
            mutable.update { it.copy(switching = null) }
            submit(account ?: invalid("SESSION_ENDED"), plan, next)
        }
    }

    private suspend fun submit(s: ActiveAccount, plan: RoomAttempt, preview: RoomSwitch?) {
        try {
            val place = plan.enter(preview, release = { source ->
                ensure(s)
                verify(preview?.stillInSource(calls.state.value) == true, "GROUP_STATE_CHANGED")
                calls.leaveAndWait(source)
            }) { checked, destination ->
                calls.join(s.api, s.local, checked, destination, plan.microphone) {
                    ensure(s)
                    s.trust()
                }
            } ?: return
            completedJoin = place.entry
            calls.setRoomInfo(s.snapshot().lobby.rooms, current.maintenance.active)
            mutable.update { it.copy(openedEntry = place.entry) }
        } catch (e: Exception) {
            if (!plan.released || account !== s) throw e
            // Even a cancellation during teardown cannot restore the previous call.
            val failure = if (e is CancellationException) current.failure ?: ClientFailure("JOIN_CANCELLED")
                else e.clientFailure()
            mutable.update { it.copy(failure = failure.copy(leftRoom = preview?.source?.room)) }
            if (failure.code in setOf("AUTHORIZATION_STALE", "SESSION_ENDED")) throw e
        } finally {
            forgetAttempt(plan)
        }
    }

    fun showCall(actionId: String?) {
        if (account == null) return
        val entry = calls.entryForAction(actionId) ?: return
        // A verified return to the original call abandons a preview or a
        // pending recheck. An obsolete notification must not affect a join.
        joining?.takeIf { it.preview?.source?.entry == entry && !it.releasing }?.let { abort(it) }
        mutable.update { it.copy(openedEntry = entry, switching = null) }
    }
    fun entryShown() { mutable.update { it.copy(openedEntry = null) } }
    fun leave(entry: String, confirmed: Boolean) {
        if (calls.admission?.entry != entry) return
        // A tap on Cancel joining may race the ordered switch. It still
        // cancels opening, but never leaves a formal call without confirmation.
        if (!confirmed && calls.state.value.admitted) return calls.mute(entry)
        joining?.let { abort(it) }
        calls.leaveEntry(entry)
    }

    private var exchange: DevicePairing? = null
    private var handshake: Job? = null
    private var expiry: Job? = null

    private fun checkRoomVerification(call: CallState) {
        current.roomReview?.let { review ->
            if (review !in current.roomChoices(call)) mutable.update { it.copy(roomReview = null) }
        }
        val pairing = exchange ?: return
        val target = pairing.target ?: return
        if (call.entryID != target.localEntry || calls.group == null) {
            cancelComparison()
            return
        }
        try { pairing.recheckFriend() }
        catch (e: ChirpException) {
            cancelComparison()
            if (e.code == "TRUST_CHANGED") fail(e)
        }
    }

    fun reviewVerification(choice: VerificationChoice?) {
        if (choice != null && (current.blocking || choice !in current.roomChoices(calls.state.value))) return
        mutable.update { it.withRoomReview(choice) }
    }

    fun startVerification(shown: VerificationChoice, decline: Boolean = false) = perform(Operation.Preparing) {
        awaitExchangeClose()
        val session = active()
        val group = calls.group ?: invalid("VERIFICATION_ENDED")
        verify(exchange == null && current.roomReview == shown && shown in current.roomChoices(calls.state.value),
            "VERIFICATION_ENDED")
        mutable.update { it.copy(roomReview = null) }
        val invitation = shown.invitation
        if (decline) {
            DevicePairing.decline(session, group, shown.target, invitation ?: invalid("VERIFICATION_ENDED"))
            return@perform
        }
        val opened = try {
            if (invitation != null) DevicePairing.joinFriend(session, group, shown.target, invitation, elapsed)
            else DevicePairing.openFriend(session, group, shown.target, elapsed)
        } catch (e: CrossedInvitation) {
            val reverse = current.roomChoices(calls.state.value).singleOrNull {
                it.target == shown.target && it.invitation == e.offer
            } ?: invalid("VERIFICATION_ENDED")
            // A crossed open is never consent to join.
            mutable.update { it.withRoomReview(reverse) }
            return@perform
        }
        if (account !== session || calls.group !== group || exchange != null) {
            closeExchange(opened)
            invalid("VERIFICATION_ENDED")
        }
        start(opened, ComparisonKind.Friend, shown)
    }

    fun editComparison(shown: Comparison, note: String = shown.note, minimized: Boolean = shown.minimized) {
        if (shown.room == null || current.comparison != shown || note.length > NOTE_DRAFT_LIMIT) return
        mutable.update { it.copy(comparison = shown.copy(note = note, minimized = minimized)) }
    }

    fun mismatch(shown: Comparison) {
        val p = exchange ?: return
        if (shown.room == null || current.comparison != shown || shown.step != ComparisonStep.Compare ||
            p.target != shown.room.target || !p.rejectFriend(shown.id, shown.code ?: return)) return
        cancelComparison()
        report("SAS_MISMATCH")
    }

    // Waiting for a peer's tag must not own the global command slot or block
    // chat, mute or hangup. The same exchange remains reserved until cleanup.
    fun confirmFriend(shown: Comparison) {
        val p = exchange ?: return
        val target = shown.room?.target ?: return
        val code = shown.code ?: return
        if (current.comparison != shown || shown.step != ComparisonStep.Compare || p.target != target ||
            p.peer != target.peer || p.session != shown.id || !Friend.validLabel(shown.note.trim()) ||
            calls.group?.verificationState(target) != VerificationState.Ready || elapsed() >= p.deadline) return
        val watch = handshake
        mutable.update { it.copy(comparison = shown.copy(step = ComparisonStep.Confirming)) }
        handshake = viewModelScope.launch {
            try {
                watch?.cancelAndJoin()
                p.confirmFriend(code, shown.note) {
                    verify(exchange === p && account?.verificationLogin === target.login && calls.group != null,
                        "VERIFICATION_ENDED")
                }
                if (exchange === p) done(Success.VerifiedLocally)
            } catch (e: Exception) {
                if (isActive && exchange === p) fail(e)
            } finally { if (exchange === p) stopComparison() }
        }
    }

    fun requestDevice() = perform(Operation.Preparing) {
        verify(exchange == null && enrollment == null && current.attempt == null && current.pickup == null, "PENDING_PAIRING")
        requireClock()
        val api = unsigned()
        requireClock()
        val candidate = try { DevicePairing.request(api, elapsed) { vault.checkIssuer(api.site, it) } }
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
    private fun start(p: DevicePairing, kind: ComparisonKind, room: VerificationChoice? = null) {
        exchange = p
        val note = room?.let { choice ->
            val target = choice.target
            val signed = checkNotNull(current.signed)
            signed.verificationLabel(target.peer).ifEmpty {
                signed.lobby.rooms.singleOrNull { it.id == target.room }?.members?.singleOrNull {
                    it.entry == target.peerEntry && it.account == target.peer.account
                }?.name ?: choice.author.nickname
            }
        }
        mutable.update { it.copy(comparison = Comparison(p.session, kind, p.deadline, p.qr, room = room, note = note.orEmpty())) }
        expiry = viewModelScope.launch {
            delay((p.deadline - elapsed()).coerceAtLeast(1))
            if (p === exchange) { cancelComparison(); report("VERIFICATION_ENDED") }
        }
        handshake = viewModelScope.launch {
            try {
                val digits = p.compare()
                verify(p === exchange, "VERIFICATION_ENDED")
                val old = if (kind == ComparisonKind.Request) current.accounts.find { it.id == p.peer?.account }?.pending else null
                if (old?.application?.registering == true) throw ApplicationReview(old)
                mutable.update { it.copy(comparison = it.comparison?.copy(step = ComparisonStep.Compare, code = digits,
                    peer = p.peer, replacing = old)) }
                p.watch()
            } catch (e: Exception) {
                if (isActive && p === exchange) { cancelComparison(); fail(e) }
            }
        }
    }
    fun cancelComparison(id: String) {
        if (current.comparison?.id == id && exchange?.session == id) cancelComparison()
    }
    private fun cancelComparison() {
        if (exchange?.target == null && current.comparison?.step == ComparisonStep.Confirming) command?.cancel()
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

    fun confirmComparison(shown: Comparison) = perform(Operation.Confirming) {
        val p = exchange ?: invalid("VERIFICATION_ENDED")
        verify(p.target == null && shown.kind != ComparisonKind.Friend, "VERIFICATION_ENDED")
        verify(current.comparison == shown && shown.id == p.session && shown.step == ComparisonStep.Compare, "VERIFICATION_ENDED")
        val digits = shown.code ?: invalid()
        fun checkPairingClock() { if (shown.kind.needsNetworkClock) requireClock() }
        checkPairingClock()
        val site = current.site ?: invalid()
        val api = tunnel ?: invalid("TUNNEL_CLOSED")
        val s = account
        mutable.update { it.copy(comparison = shown.copy(step = ComparisonStep.Confirming)) }
        fun sameSession() = account === s && tunnel === api && current.site == site
        fun currentExchange() {
            verify(exchange === p && sameSession() && elapsed() < p.deadline, "VERIFICATION_ENDED")
            if (s != null) ensure(s)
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
                checkIssuer = { currentExchange(); requireClock() },
                deferPickup = if (shown.kind == ComparisonKind.Request) ({ ticket ->
                    val authorized = checkNotNull(grant)
                    if (!authorized.stored) {
                        val saved = vault.savePickup(site, ticket, authorized, shown.replacing)
                        val index = vault.accountIndex(site)
                        if (sameSession()) {
                            publishAccounts(site, index, resetForm = true)
                            mutable.update { it.copy(pickup = saved) }
                            refreshSavedOverview()
                        }
                    }
                }) else null)
            when (result) {
                is SasResult.Trusted -> invalid("VERIFICATION_ENDED")
                SasResult.Issued -> {
                    currentExchange()
                    stopComparison()
                    LogEvent.approveDevice.record()
                    refreshChangedDevices(checkNotNull(s), Success.Issued)
                }
                is SasResult.Paired -> result.child.use { child ->
                    currentExchange()
                    val old = review(child)
                    val sameOld = (old == null && shown.replacing == null) ||
                        (old != null && shown.replacing != null && old.sameIdentity(shown.replacing))
                    verify(sameOld && child.account == shown.peer?.account, "IDENTITY_CHANGED")
                    persist({
                        vault.stage(site, child, checkNotNull(grant), shown.replacing)
                        vault.accountIndex(site)
                    }) { index -> publishAccounts(site, index, resetForm = true) }
                    refreshSavedOverview()
                    done(Success.Paired)
                }
            }
        }
        try {
            if (shown.kind == ComparisonKind.Request) vault.withGrant(auth) { complete(it) } else complete(null)
        } finally { if (exchange === p) stopComparison() }
    }
}
