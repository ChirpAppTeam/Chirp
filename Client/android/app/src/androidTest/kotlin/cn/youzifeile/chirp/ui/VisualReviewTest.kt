package cn.youzifeile.chirp.ui

import android.app.Notification
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.AudioDeviceInfo
import android.net.Uri
import android.os.Build
import android.os.SystemClock
import android.view.InputDevice
import android.view.MotionEvent
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Surface
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.telecom.CallEndpointCompat
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.TaskPreview
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import java.io.File
import java.io.IOException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Before
import org.junit.Rule
import org.junit.Test

/** Opt-in portrait review on a disposable emulator. Capture fixtures only, never MainActivity or stored identities. */
class VisualReviewTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val instrument = InstrumentationRegistry.getInstrumentation()
    private val theme = InstrumentationRegistry.getArguments().getString("visualTheme")
    private val runId = InstrumentationRegistry.getArguments().getString("visualRun")?.also {
        require(it.matches(Regex("[a-zA-Z0-9_-]{1,40}")))
    } ?: "manual"
    private lateinit var activity: ComponentActivity
    private val labelIndex by lazy { VisualLabelIndex(activity) }
    private val ready = MainState(busy = null, clock = ClockReading(ClockStatus.Ready))
    private val site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
    private val connected = ready.copy(site = site, connected = true)
    private val example = previewCall()
    private val call = example.second
    private val original = requireNotNull(example.first.signed)
    private val me = original.ref
    private val other = original.friends.entries.first().ref
    private val guest = DeviceRef("ab".repeat(32), "ac".repeat(2592), "ad".repeat(32), "ae".repeat(48))
    private val incomingScope = call.chat.messages.first().scope
    private val outgoingScope = call.chat.messages.first { it.own }.scope
    private val lobbyRoom = requireNotNull(call.room).let { it.copy(members = it.members.drop(1), hasPlace = false, waiting = 1) }
    private val studio = LobbyRoom("studio", "声音工作室", "试音与合奏", true, false, emptyList(), 0, false)
    private val rooms = listOf(lobbyRoom, studio, studio.copy(id = "forest", name = "林间小憩", description = "", passwordRequired = false))
    private val lobby = original.lobby.copy(rooms = rooms)
    private val user = original.copy(lobby = lobby, profiles = original.profiles + (guest.account to Profile(guest.account, "听雨", 1, null)),
        allowed = original.allowed + (guest.id to guest))
    private val active = connected.copy(signed = user)
    private val inRoom = active.copy(signed = user.copy(lobby = lobby.copy(rooms = listOf(requireNotNull(call.room)) + rooms.drop(1))))
    private val application = ApplicationRecord("dc".repeat(32), "小云")
    private val slot = IdentitySlot(me.account, me.id, me.fingerprint, application, true, name = "小云")
    private val receipt = Receipt(application.id, me.account, "小云", me.fingerprint, "register", "pending")
    private val receiptKey = checkNotNull(ReceiptKey.forSlot(site, slot))
    private val keyFile = SavedBackupFile(Uri.parse("content://example.org/Chirp.chirpkey"), "小云_Android.chirpkey")
    private val passFile = SavedBackupFile(Uri.parse("content://example.org/Chirp.txt"), "小云_Android.txt")
    private val pending = connected.copy(accounts = listOf(AccountChoice(me.account, null, slot)),
        selected = me.account, receipts = mapOf(receiptKey to receipt))
    private val saved = pending.copy(receipts = emptyMap(), accounts = listOf(
        AccountChoice(me.account, slot.copy(application = null, pending = false), null),
        AccountChoice(other.account, IdentitySlot(other.account, other.id, other.fingerprint, null, false, name = "阿青"), null)))
    private val devices = listOf(
        RegisteredDevice(me.account, "Nimbus", me.id, me.fingerprint, false, false),
        RegisteredDevice(me.account, "Nimbus", "de".repeat(32), "df".repeat(48), false, false),
        RegisteredDevice(other.account, "Cirrus", other.id, other.fingerprint, false, false),
        RegisteredDevice(guest.account, "听雨", guest.id, guest.fingerprint, false, true),
    )
    private val adminData = AdminData(true, Maintenance.Off, listOf(receipt.copy(account = guest.account, fingerprint = guest.fingerprint)),
        devices, rooms)
    private val admin = active.copy(signed = user.copy(admin = true, certificateExpiry = nowSeconds() + 345600), adminData = adminData)
    private val applicant = RoomMember("cd".repeat(32), guest.account, guest.id, false, null)
    private val request = WaitingRequest(applicant, WaitingStatus.checking,
        listOf(WaitingPair(call.members.first().person, null, null)), deadline(), true)
    private val awaiting = call.copy(waiting = listOf(request))
    private var scene by mutableStateOf<@Composable (MainViewModel) -> Unit>({})
    private var firstFrame = true
    private fun deadline() = SystemClock.elapsedRealtime() + 114_000

    @Suppress("DEPRECATION") // Match MainActivity's manifest setting in the test-only host.
    @Before fun prepare() {
        assumeTrue(theme in listOf("light", "dark"))
        check(Build.HARDWARE.startsWith("ranchu") || Build.HARDWARE.startsWith("goldfish"))
        activity = compose.activity
        val owner = activity
        val app = owner.application as ChirpApplication
        check(app.calls.admission == null)
        compose.runOnUiThread {
            owner.enableEdgeToEdge()
            owner.window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
            owner.window.isNavigationBarContrastEnforced = false
            androidx.core.view.WindowCompat.getInsetsController(owner.window, owner.window.decorView).apply {
                isAppearanceLightStatusBars = theme != "dark"
                isAppearanceLightNavigationBars = theme != "dark"
            }
        }
        compose.setContent {
            val model = viewModel { MainViewModel(app) }
            ChirpTheme(darkTheme = theme == "dark") {
                Surface(Modifier.fillMaxSize()) { key(scene) { scene(model) } }
            }
        }
    }

    private fun show(name: String, content: @Composable (MainViewModel) -> Unit) {
        compose.runOnIdle { scene = content }
        capture(name)
    }

    private fun home(name: String, state: MainState, room: CallState = CallState()) =
        show(name) { ChirpApp(activity, state, room, it) }

    private fun room(name: String, value: CallState = call, chat: Boolean = false,
                     state: MainState = if (value.chatVisible) inRoom else active) =
        show(name) {
            RoomScreen(activity, state, value, it, chat, {}, {})
        }

    // Keep the member sheet open as the media monitor delivers new samples. Screenshot
    // encoding can take longer than a real monitor tick on a software-rendered emulator.
    private fun memberMonitor(initial: CallState): (ReceptionSample?) -> Unit {
        var stage by mutableStateOf(initial)
        compose.runOnIdle { scene = { RoomScreen(activity, example.first, stage, it, false, {}, {}) } }
        return { sample ->
            compose.runOnIdle { stage = initial.copy(reception = sample?.copy(at = SystemClock.elapsedRealtime())) }
        }
    }

    private fun assertGain(value: String) {
        compose.onNode(hasContentDescription(call.members[1].author.deviceName()) and hasStateDescription(value)).assertIsDisplayed()
    }

    private fun assertPairedScanButtons(login: Boolean = false) {
        fun bounds(id: Int) = compose.onNode(hasText(label(id)) and hasClickAction())
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        val left = bounds(if (login) R.string.pair_choose_image else R.string.scan_qr)
        val right = bounds(if (login) R.string.enter_connection_code else R.string.pair_choose_image)
        check(left.right <= right.left && left.top == right.top && left.bottom == right.bottom &&
            kotlin.math.abs(left.width - right.width) <= 1f) { "QR source buttons differ in size or alignment" }
        if (login) {
            val scan = bounds(R.string.scan_connection_qr)
            check(scan.bottom < left.top && kotlin.math.abs(scan.left - left.left) <= 1f &&
                kotlin.math.abs(scan.right - right.right) <= 1f) { "The scan button must span both secondary actions" }
        }
    }

    private fun label(id: Int, vararg args: Any) = if (args.isEmpty()) activity.getString(id) else activity.getString(id, *args)
    private fun tap(id: Int) = tap(label(id))
    private fun tap(text: String) = compose.onAllNodes(hasText(text) and hasClickAction()).onFirst().performClick()
    private fun icon(id: Int) = compose.onAllNodesWithContentDescription(label(id)).onFirst().performClick()
    private fun scroll(id: Int) = compose.onAllNodesWithText(label(id)).onFirst().performScrollTo()

    // performScrollTo can stop with the label visible but the button at the edge of
    // the viewport. Leave some space around the action for the scrolled detail shot.
    // Initial page captures and keyboard assertions always use the unassisted layout.
    private fun frameAction(id: Int): SemanticsNodeInteraction {
        val action = scroll(id)
        val node = action.fetchSemanticsNode()
        val viewport = generateSequence(node.parent) { it.parent }.firstOrNull {
            SemanticsProperties.VerticalScrollAxisRange in it.config && SemanticsActions.ScrollBy in it.config
        } ?: return action
        val margin = with(compose.density) { 20.dp.toPx() }
        val distance = node.boundsInRoot.bottom + margin - viewport.boundsInRoot.bottom
        if (distance > 0f) {
            compose.runOnIdle { viewport.config[SemanticsActions.ScrollBy].action?.invoke(0f, distance) }
            compose.waitForIdle()
        }
        return action
    }

    private fun assertPinnedDeadline() {
        val prefix = activity.getString(R.string.expires_in, "")
        compose.onNode(hasText(prefix, substring = true) and !hasAnyAncestor(hasScrollAction())).assertIsDisplayed()
    }

    private fun input(id: Int, value: String) {
        compose.onNode(hasText(label(id)) and hasSetTextAction()).performScrollTo().performTextReplacement(value)
    }

    /** Scroll only to the input. The app must reveal the whole action without the test helping it. */
    private fun focusField(id: Int) {
        compose.onNode(hasText(label(id)) and hasSetTextAction()).performScrollTo().performClick()
    }

    private fun aboveKeyboard(action: Int) = aboveKeyboard(label(action), hasText(label(action)))

    private fun aboveKeyboard(title: String, matcher: SemanticsMatcher) {
        compose.waitUntil("The full $title control is above the keyboard", 6_000) {
            val limit = compose.runOnUiThread {
                // Dialogs have their own window and IME insets.
                val view = android.view.inspector.WindowInspector.getGlobalWindowViews()
                    .firstOrNull { it.hasWindowFocus() } ?: return@runOnUiThread 0
                val ime = view.rootWindowInsets?.getInsets(android.view.WindowInsets.Type.ime())?.bottom ?: 0
                if (ime > 0) view.height - ime else 0
            }
            val node = compose.onAllNodes(matcher).fetchSemanticsNodes().singleOrNull()
            limit > 0 && node != null && node.boundsInWindow.height >= node.size.height - 1 &&
                node.size.height > 0 && node.boundsInWindow.bottom <= limit
        }
    }

    private fun back() = compose.runOnIdle { activity.onBackPressedDispatcher.onBackPressed() }

    private fun capture(name: String) {
        if (name in setOf("30-pair-qr", "332-pair-clock")) {
            compose.waitUntil(5000) { compose.onAllNodesWithText(label(R.string.save_qr)).fetchSemanticsNodes().isNotEmpty() }
        }
        compose.waitForIdle()
        instrument.waitForIdleSync()
        // Compose can be idle before a dialog's surface has disappeared from the emulator.
        val frame = java.util.concurrent.CountDownLatch(1)
        compose.runOnUiThread {
            val view = activity.window.decorView
            view.viewTreeObserver.registerFrameCommitCallback { frame.countDown() }
            view.invalidate()
        }
        check(frame.await(5, java.util.concurrent.TimeUnit.SECONDS)) { "No frame submitted for $name" }
        SystemClock.sleep(if (firstFrame) 1000 else 420)
        firstFrame = false
        val automation = instrument.uiAutomation
        compose.waitUntil("Chirp in foreground for $name", 6_000) {
            automation.rootInActiveWindow?.packageName == activity.packageName
        }
        compose.waitForIdle()
        val window = checkNotNull(automation.rootInActiveWindow)
        check(window.packageName == activity.packageName) { "Unexpected foreground in $name" }
        val bitmap = checkNotNull(automation.takeScreenshot())
        val width = bitmap.width
        val height = bitmap.height
        val dir = File(activity.getExternalFilesDir(null), "ui-checks/$runId/$theme")
        try {
            dir.mkdirs()
            File(dir, "$name.png").outputStream().use { check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        } finally { bitmap.recycle() }
        if (name != "365-task-cover") {
            val insets = compose.runOnUiThread {
                android.view.inspector.WindowInspector.getGlobalWindowViews()
                    .firstOrNull { it.hasWindowFocus() }?.rootWindowInsets
            }
            labelIndex.write(dir, name, window, insets, width, height)
        }
    }

    @Test fun loginOptionsAndSettings() {
        show("01-welcome") { model ->
            val current by model.state.collectAsState()
            ChirpApp(activity, ready.copy(siteInput = current.siteInput), CallState(), model)
        }
        assertPairedScanButtons(login = true)
        icon(R.string.settings)
        capture("login-settings")
        val previous = if (Build.VERSION.SDK_INT >= 37) R.string.local_network else R.string.theme
        fun bounds(id: Int) = compose.onNodeWithText(label(id)).fetchSemanticsNode().boundsInRoot
        val clear = bounds(R.string.erase_all)
        check(bounds(previous).bottom <= clear.top && clear.bottom <= bounds(R.string.settings_support).top)
        tap(R.string.erase_all)
        compose.onNodeWithText(label(R.string.unlock_erase)).assertIsNotEnabled()
        capture("login-clear-confirmation")
        tap(R.string.cancel)
        scroll(R.string.project_link).assertIsDisplayed()
        capture("login-about")
        back()
        tap(R.string.enter_connection_code)
        aboveKeyboard(R.string.check_site)
        capture("170-manual-empty")
        input(R.string.connection_code, "chirp://connect?v=6")
        capture("02-manual")
        input(R.string.connection_code, site.connectionCode())
        aboveKeyboard(R.string.check_site)
        capture("171-manual-ready")
    }

    @Test fun connectAndResume() {
        home("03-invitation", ready.copy(proposed = site))
        tap(R.string.check_root)
        capture("04-pin")
        home("05-clock", ready.copy(clock = ClockReading(ClockStatus.OutOfSync, 300000, true)))
        home("06-connected", connected)
        tap(site.authority)
        capture("07-site")
        home("08-account", saved)
        compose.onAllNodes(hasText(label(R.string.unlock_sign_in)) and hasClickAction()).onFirst().performScrollTo().performClick()
        capture("09-sign-in")
        home("10-interrupted", saved.copy(interrupted = true))
        show("11-resume") { ResumeContent(true, true, false) {} }
        home("12-busy", ready.copy(busy = Operation.Connecting))
        home("13-error", ready.copy(failure = ClientFailure("CLOCK_UNAVAILABLE"), clock = ClockReading(ClockStatus.Unavailable, canRetry = true)))
    }

    @Test fun enrollment() {
        val draft = SetupState(me, application)
        fun setup(name: String, form: SetupState?, register: Boolean = true) =
            show(name) { Setup(activity, register, connected.copy(setup = form), it) {} }
        setup("14-register", null)
        setup("15-export", draft)
        val exported = draft.copy(keyFile = keyFile, passwordFile = passFile)
        val recheck = BackupRecheck().apply { bind(draft, generateRecoveryPassword()) }
        var picks = 0
        val picker = TestDocumentPicker {
            check(it is ActivityResultContracts.OpenDocument)
            picks++
            null
        }
        show("16-read-back") { model ->
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides picker) {
                Setup(activity, true, connected.copy(setup = exported), model, recheck) {}
            }
        }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.verify_saved_files)).assertIsEnabled()
        compose.onNodeWithText(label(R.string.submit_review)).assertDoesNotExist()
        tap(R.string.choose_saved_files_manually)
        tap(R.string.choose_file)
        compose.runOnIdle { check(picks == 1 && recheck.matches(exported)) }
        setup("17-confirm", exported.copy(checked = true))
        compose.runOnIdle { check(!recheck.matches(exported)) }
        compose.waitUntil(8_000) {
            compose.onAllNodes(hasText(label(R.string.submit_registration)) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(label(R.string.submit_registration)).assertIsEnabled()
        capture("18-submit")
        setup("19-recover", null, false)
        val old = slot.copy(device = devices[1].id, fingerprint = devices[1].fingerprint)
        setup("20-replace", draft.copy(request = application.copy(name = null), checked = true, replacing = old), false)
        tap(R.string.submit_review)
        capture("21-compare-replacement")
        home("22-pending", pending)
        compose.onNodeWithText(label(R.string.check_status)).assertIsDisplayed()
        home("23-approved", pending.copy(receipts = mapOf(receiptKey to receipt.copy(state = "approved"))))
        compose.onNodeWithText(label(R.string.activate)).assertIsDisplayed()
        home("24-rejected", pending.copy(receipts = mapOf(receiptKey to receipt.copy(state = "rejected"))))
        home("25-discard", pending.copy(discardReview = DiscardReview(site, slot, DiscardStatus.Pending)))
        home("26-missing", pending.copy(receipts = emptyMap(), missing = slot))
        home("27-resubmit", pending.copy(receipts = emptyMap(), missingResubmit = slot))
        val corrected = slot.copy(application = application.copy(correcting = true))
        home("28-correct", pending.copy(receipts = emptyMap(), accounts = listOf(AccountChoice(me.account, null, corrected))))
    }

    @Test fun pairingAndComparison() {
        show("29-pair") { NewDevice(connected, it) {} }
        val session = Comparison("ff".repeat(32), ComparisonKind.Request, deadline(), qr = "chirp://pair?v=6&example=1")
        home("30-pair-qr", connected.copy(comparison = session))
        val compare = session.copy(step = ComparisonStep.Compare, qr = null, code = "0682-0059-0712", peer = other)
        home("31-save-device", connected.copy(comparison = compare))
        home("32-authorize", active.copy(comparison = compare.copy(kind = ComparisonKind.Authorize, peer = null)))
        home("33-paired", saved.copy(attempt = PairingAttempt(me.account, me.id)))
        home("35-compare-device", active.copy(comparison = compare))
        tap(R.string.numbers_match)
        capture("36-matched")
        scroll(R.string.details).performClick()
        compose.onAllNodesWithText(other.fingerprint.groupedID()).onLast().performScrollTo()
        capture("37-peer-id")
        home("38-issue-device", active.copy(comparison = compare.copy(kind = ComparisonKind.Authorize, peer = null)))
        tap(R.string.minimize_verification)
        capture("39-minimized")
        home("40-confirming", active.copy(busy = Operation.Confirming,
            comparison = compare.copy(kind = ComparisonKind.Authorize, step = ComparisonStep.Confirming)))
    }

    @Test fun roomsAndMembers() {
        home("41-directory", active)
        tap(studio.name)
        capture("42-password")
        home("43-admin-directory", admin)
        tap(lobbyRoom.name)
        capture("44-room-info")
        val empty = user.copy(lobby = lobby.copy(rooms = emptyList()))
        home("45-empty-rooms", active.copy(signed = empty))
        compose.runOnIdle { scene = { ChirpApp(activity, active, CallState(), it) } }
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(studio.name).assertIsDisplayed()
        compose.onNodeWithText(lobbyRoom.name).assertIsDisplayed()
        val window = Maintenance(3, true, nowSeconds(), nowSeconds() + 240)
        home("48-maintenance", active.copy(signed = user.copy(lobby = lobby.copy(maintenance = window))))
        val next = RoomSwitch(Admission(lobbyRoom.id, requireNotNull(call.entryID)), studio)
        home("49-switch-room", active.copy(switching = next), call)
        home("50-active-call", active, call.copy(micRequested = true, micOn = true))
    }

    private fun friends(state: MainState = active) {
        compose.runOnIdle { scene = { ChirpApp(activity, state, CallState(), it) } }
        tap(R.string.friends_tab)
    }

    @Test fun trustedDevices() {
        friends()
        capture("52-friends")
        tap("阿青")
        capture("53-friend-details")
        tap(R.string.edit_note)
        capture("54-rename")
        friends()
        tap("阿青")
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(label(R.string.remove_trust)))
        tap(R.string.remove_trust)
        capture("55-remove")
        friends(active.copy(signed = user.copy(blocked = mapOf(guest.id to BlockedDevice(guest, false, true)))))
        tap(R.string.blacklist)
        capture("56-blacklist")
        tap("听雨")
        capture("57-revoked")
        friends()
        tap(R.string.blacklist)
        capture("58-empty-blacklist")
        val usage = TrustUsage(user.friends.version, TRUST_LIMIT, listOf(SeenDevice(guest.account, guest.id, guest.fingerprint)),
            reclaimable = 184)
        show("59-manage-seen") {
            ManageSeen(active, usage, it::previewForget, it::forgetSeen) {}
        }
        friends(active.copy(signed = user.copy(allowed = user.allowed - other.id)))
        capture("60-unavailable-friend")
        friends(active.copy(signed = user.copy(friends = FriendList(), profiles = mapOf(me.account to user.me))))
        capture("61-no-friends")
    }

    @Test fun profileAndSettings() {
        home("62-account-home", admin)
        tap(R.string.my_tab)
        capture("63-me")
        scroll(R.string.storage_cache)
        capture("63-general")
        scroll(R.string.open_source_licenses)
        capture("63-support")
        scroll(R.string.identity_details).performClick()
        capture("64-identity")
        tap(R.string.close)
        scroll(R.string.logout)
        capture("65-preferences")
        tap(R.string.logout)
        capture("66-logout")
        show("67-profile") { EditProfile(activity, active, it) {} }
        show("68-changed-profile") { EditProfile(activity, active.copy(profileDraft = ProfileDraft(name = "云中漫步")), it) {} }
        var checking by mutableStateOf(false)
        show("69-local-settings") { LocalPreferences(activity, connected.copy(checkingOnWake = checking), it, {}, {}) }
        val clear = scroll(R.string.erase_all).fetchSemanticsNode()
        val bottom = compose.runOnUiThread {
            val window = activity.window.decorView
            window.height - window.rootWindowInsets.getInsets(android.view.WindowInsets.Type.navigationBars()).bottom
        }
        check(clear.boundsInWindow.height >= clear.size.height - 1 && clear.boundsInWindow.bottom <= bottom) {
            "The local identity action and its explanation must fit above the gesture area"
        }
        scroll(R.string.language).performClick()
        val tags = AppLanguage.selected(activity)
        val selection = when (AppLanguage.option(tags)) {
            "" -> label(R.string.language_system)
            "zh-CN" -> "简体中文"
            else -> "English"
        }
        compose.onNode(hasText(selection) and isSelected()).assertIsDisplayed()
        capture("70-language")
        compose.onNode(hasText(selection) and isSelected()).performClick()
        compose.runOnIdle { check(tags == AppLanguage.selected(activity)) }
        compose.runOnIdle { checking = true }
        scroll(R.string.erase_all).assertIsNotEnabled()
        capture("71-clear-data")
        compose.runOnIdle { checking = false }
        tap(R.string.erase_all)
        capture("72-clear-confirm")
        compose.onNodeWithText(label(R.string.unlock_erase)).assertIsNotEnabled()
        tap(R.string.backup_safe)
        compose.onNodeWithText(label(R.string.unlock_erase)).assertIsEnabled()
        capture("467-clear-acknowledged")
        compose.runOnIdle { checking = true }
        compose.onNodeWithText(label(R.string.unlock_erase)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.backup_safe)).assertIsNotEnabled()
        capture("620-clear-locked")
        compose.runOnIdle { checking = false }
        compose.onNodeWithText(label(R.string.unlock_erase)).assertIsEnabled()
        tap(R.string.cancel)
    }

    @Test fun manageDevicesAndStorage() {
        show("73-devices") { Devices(activity, active.copy(devices = devices.take(2), issued = listOf(devices[1].fingerprint)), it) {} }
        compose.onNodeWithText(label(R.string.authorize_own_device)).assertIsDisplayed()
        assertPairedScanButtons()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(label(R.string.this_device)).assertDoesNotExist()
        scroll(R.string.site_devices).performClick()
        scroll(R.string.details).performClick()
        frameAction(R.string.revoke)
        capture("74-device-detail")
        tap(R.string.revoke)
        capture("75-revoke")
        tap(R.string.cancel)
        scroll(R.string.remove_pairing_reminder).performClick()
        capture("76-acknowledge")
        show("77-storage") { StorageSettings(it) {} }
        tap(R.string.cache_clear)
        capture("78-clear-cache")
        compose.runOnIdle { scene = { LogSettings(activity) {} } }
        compose.onNodeWithText(label(R.string.log_recording)).assertIsDisplayed()
        capture("79-logging")
        tap(R.string.clear_logs)
        capture("80-clear-logs")
    }

    @Test fun audio() {
        val options = AudioState(activation = true, inputs = listOf(AudioDevice(1, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_MIC)),
            outputs = listOf(AudioDevice(2, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_EARPIECE),
                AudioDevice(3, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)))
        show("81-presets") { AudioSettingsForm(options, CallState(), {}) }
        scroll(R.string.preset_webrtc).performClick()
        capture("82-selection")
        scroll(R.string.audio_input).performClick()
        scroll(R.string.audio_output).performClick()
        scroll(R.string.microphone_test_start)
        capture("83-outputs")
        val measuring = options.copy(applied = true, test = MicrophoneTestPhase.Measuring, progress = .7f,
            reading = CaptureReading(-30f, open = true, processing = true, preset = AudioPreset.RNNoise))
        show("84-active-preset") { AudioSettingsForm(options.copy(preset = AudioPreset.WebRTC, applied = true), CallState(), {}) }
        show("85-microphone") { AudioSettingsForm(measuring, CallState(), {}) }
        compose.onNodeWithText(label(R.string.microphone_test_listen)).assertIsDisplayed()
        scroll(R.string.voice_activation)
        capture("86-threshold")
        compose.runOnIdle { scene = { AudioSettingsForm(options.copy(changingPreset = true), call, {}) } }
        scroll(R.string.preset_changing)
        capture("87-applying")
        compose.runOnIdle { scene = { AudioSettingsForm(options.copy(error = "AUDIO_PRESET_FAILED"), call, {}) } }
        scroll(R.string.audio_presets)
        capture("88-failed")
        compose.runOnIdle { scene = { AudioSettingsForm(options.copy(unconfirmed = true), call.copy(held = true), {}) } }
        scroll(R.string.retry_preset)
        capture("89-unconfirmed")
        frameAction(R.string.audio_resume_call)
        capture("90-resume-audio")
    }

    private fun manage(tab: AdminPage, state: MainState = admin) {
        compose.runOnIdle { scene = { ChirpApp(activity, state, CallState(), it) } }
        // Resetting a search scene dismisses the IME asynchronously. On phones the
        // navigation bar returns only after the window reports the new insets.
        val adminTab = hasText(label(R.string.admin_tab)) and hasClickAction()
        compose.waitUntil("Admin navigation visible after search", 6_000) {
            compose.onAllNodes(adminTab).fetchSemanticsNodes().isNotEmpty()
        }
        tap(R.string.admin_tab)
        if (tab != AdminPage.Requests) tap(tab.label)
    }

    @Test fun management() {
        manage(AdminPage.Requests)
        capture("91-requests")
        frameAction(R.string.approve)
        capture("92-approval")
        manage(AdminPage.Members)
        capture("93-members")
        compose.onNode(hasSetTextAction()).performTextInput("Cirrus")
        capture("94-member")
        manage(AdminPage.Rooms)
        capture("95-create")
        tap(lobbyRoom.name)
        scroll(R.string.save_description)
        capture("96-admin-room")
        manage(AdminPage.Site)
        capture("97-site-settings")
        val window = Maintenance(2, true, nowSeconds(), nowSeconds() + 3600)
        manage(AdminPage.Site, admin.copy(adminData = adminData.copy(maintenance = window),
            signed = admin.signed!!.copy(lobby = lobby.copy(maintenance = window))))
        capture("98-maintaining")
        manage(AdminPage.Requests, admin.copy(adminNeedsRefresh = true))
        capture("99-refresh")
    }

    @Test fun managementConfirmations() {
        val row = adminData.requests.first()
        val actions = listOf(AdminAction.Decision(row, true), AdminAction.Decision(row, false),
            AdminAction.Registration(false), AdminAction.Window(0, 15)) +
            AdminAction.Member.Operation.entries.map { AdminAction.Member(devices[2], it) } +
            AdminAction.Room.Operation.entries.map {
                AdminAction.Room(if (it == AdminAction.Room.Operation.Create) null else studio, it, "清音")
            } + AdminAction.Kick(lobbyRoom.id, lobbyRoom.members.first().entry, lobbyRoom.members.first())
        for ((index, action) in actions.withIndex()) {
            val intent = Administration.Intent(action, byteArrayOf(), "ce".repeat(32), deadline())
            home("${100 + index}-admin-${action.path.substringAfterLast('/')}", admin.copy(intent = intent))
        }
    }

    @Test fun inCallControls() {
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val rotation = Rotation(8, "scheduled_rotation", wall - 1375000, wall - 115000, 180000, now + 65000, 3,
            null, null, 3, false, 0, 0, now, deadline())
        val devices = listOf("Earpiece" to CallEndpointCompat.TYPE_EARPIECE, "Speaker" to CallEndpointCompat.TYPE_SPEAKER,
            "Pixel Buds" to CallEndpointCompat.TYPE_BLUETOOTH).map { (title, type) ->
                CallEndpointCompat(title, type, android.os.ParcelUuid(java.util.UUID.randomUUID()))
            }
        val connected = call.copy(keys = KeySchedule(rotation, ScheduleMode.Confirmed), endpoints = devices, endpoint = devices.last())
        room("120-stage", connected)
        icon(R.string.audio_output_device)
        capture("121-routing")
        room("122-live", connected.copy(micOn = true, micRequested = true))
        icon(R.string.key_details)
        capture("123-keys")
        compose.onNodeWithText(label(R.string.room_id)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.room_description)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.next_rotation)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.scheduled_rotation)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.keys_ready_reports)).assertDoesNotExist()
        val entry = call.members[1].person.entry
        val measured = SystemClock.elapsedRealtime()
        val track = TrackDiagnostic(entry, true, false, "GOOD", 8.0, 39.0, 2, 425, measured - 50, true, measuredAt = measured)
        val sample = ReceptionSample("ed".repeat(32), measured, setOf(entry), listOf(track))
        val report = memberMonitor(connected.copy(volumes = mapOf(entry to 0f)))
        report(sample)
        capture("125-muted")
        report(sample)
        tap("阿青")
        assertGain("0%")
        capture("126-volume")
        report(sample)
        tap(R.string.call_diagnostics)
        compose.onNodeWithText(label(R.string.track_verified)).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.quality_now, label(R.string.quality_good)))
            .performScrollTo().assertIsDisplayed()
        capture("127-diagnostics")
        room("128-held", connected.copy(held = true, speaking = emptySet()))
        room("129-delayed", connected.copy(audioStartDelayed = true))
        room("130-rekey", connected.copy(keys = KeySchedule(rotation.copy(
            candidate = "ef".repeat(32), kind = RoundKind.rotate, ready = 2), ScheduleMode.Confirmed)))
        icon(R.string.key_details)
        compose.onNodeWithText(label(R.string.keys_report_count, 2, 3)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.keys_report_count, 0, 3)).assertIsDisplayed()
        capture("131-progress")
        room("132-recovery", connected.copy(phase = CallPhase.Securing, recoveringVoice = true))
        room("133-system-muted", connected.copy(systemMuted = true))
        icon(R.string.leave_action)
        capture("134-leave")
    }

    @Test fun admissionQueue() {
        check(awaiting.members.map { it.person.platform } == listOf("android", "windows", "android"))
        room("135-waiting", awaiting, state = active)
        compose.onNodeWithText(label(R.string.someone_joining)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.manage_waiting)).assertDoesNotExist()
        room("137-chat-waiting", awaiting, chat = true, state = admin)
        // On compact windows the chat occupies the entire member pane.
        room("136-admin-waiting", awaiting, state = admin)
        compose.onNodeWithText(label(R.string.manage_waiting)).assertIsDisplayed()
        tap(R.string.manage_waiting)
        compose.onNodeWithText(label(R.string.remove_waiting)).assertIsDisplayed()
        capture("138-request-admin")
        val own = request.copy(applicant = call.members[0].person.copy(admitted = false, alias = null),
            pairs = listOf(WaitingPair(call.members[1].person, null, TrustResult.eligible),
                WaitingPair(call.members[2].person, TrustResult.eligible, TrustResult.eligible)))
        val waiting = CallState(lobbyRoom, CallPhase.Securing, call.entryID, waiting = listOf(own))
        room("139-own-wait", waiting)
        room("140-queued", waiting.copy(waiting = listOf(own.copy(status = WaitingStatus.queued,
            pairs = own.pairs.map { it.copy(memberResult = TrustResult.eligible) }))))
        room("141-joining", CallState(lobbyRoom, CallPhase.Joining, call.entryID))
    }

    @Test fun transcriptAndFiles() {
        room("142-chat", call.copy(files = FilePanel(),
            chat = call.chat.copy(messages = call.chat.messages.filter { it.attachment == null })), chat = true)
        compose.onNodeWithContentDescription(label(R.string.recipient_list)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.transfers)).assertDoesNotExist()
        room("144-uploading", chat = true)
        icon(R.string.transfers)
        capture("145-transfer")
        tap(R.string.stop_upload)
        capture("146-cancel-upload")
        val draft = call.copy(files = FilePanel(), chat = call.chat.copy(draft = "下一首听什么？"))
        room("147-draft", draft, true)
        icon(R.string.send)
        capture("148-review-audience")
        room("149-empty-chat", draft.copy(chat = ChatState()), true)
        icon(R.string.attach)
        capture("150-attach")
        val file = requireNotNull(call.files.upload).info
        val incoming = file.copy(sender = incomingScope.author.entry)
        val rows = listOf(
            TransferState(incoming, incomingScope, TransferPhase.Available, 100, cached = true, remote = FileState.delivered),
            TransferState(incoming.copy(id = "01".repeat(16), name = "海边.png", mime = "image/png"),
                incomingScope, TransferPhase.Available, 100, cached = true, remote = FileState.expired, saved = true),
            TransferState(incoming.copy(id = "02".repeat(16)), incomingScope, TransferPhase.Paused, 52),
            TransferState(incoming.copy(id = "03".repeat(16)), incomingScope, TransferPhase.Downloading, waitingForUpload = true, remote = FileState.paused),
            TransferState(incoming.copy(id = "04".repeat(16)), incomingScope, TransferPhase.Retryable, error = "ATTACHMENT_BUSY",
                retryAtMillis = System.currentTimeMillis() + 60000),
            TransferState(file.copy(id = "05".repeat(16)), outgoingScope, TransferPhase.Available, 100, cached = true, remote = FileState.completed,
                expires = nowSeconds() + 540, delivery = DeliveryCount(1, 1, 0)))
        val mixed = call.copy(files = FilePanel(rows.associateBy { it.info.id }))
        room("151-files", mixed, true)
        icon(R.string.transfers)
        capture("152-retry")
        tap(activity.getString(R.string.receipt_summary, 1, 2, 1, 0))
        capture("154-receipt")
        compose.onAllNodes(hasScrollToIndexAction()).onLast().performScrollToIndex(rows.size)
        capture("153-saved")
    }

    @Test fun fileReviewAndPreview() {
        val file = requireNotNull(call.files.upload).info.copy(name = "海鸥.jpg", mime = "image/jpeg")
        val selection = AttachmentSelection(java.util.UUID.randomUUID(), file.audience, file.sender)
        val picked = listOf(file.name, "试听.wav", "曲谱.pdf", "旅途.mp4", "录音.zip", "附言.txt", "记录").mapIndexed { i, name ->
            SelectedDocument(Uri.parse("content://example.org/$i"), name, if (i == 6) -1 else 123456L,
                if (i == 0) file.mime else "application/octet-stream")
        }
        val reviewing = call.copy(files = FilePanel(), selecting = selection, selectedFiles = picked.map { it.uri })
        fun review(name: String, state: CallState, result: Result<List<SelectedDocument>>?) = show(name) {
            FileReview(state, selection, result, true, {}, {})
        }
        review("155-review-files", reviewing, Result.success(picked))
        val fingerprint = checkNotNull(call.members.last().author.fingerprint)
        val prefix = activity.getString(R.string.fingerprint_prefix, fingerprint.take(12))
        compose.onNode(hasText(prefix) and hasClickAction()).performScrollTo().performClick()
        compose.onAllNodesWithText(fingerprint.groupedID()).onLast().performScrollTo()
        capture("156-review-devices")
        review("157-review-changed", reviewing.copy(audience = file.audience.copy(roster = "cf".repeat(48))), Result.success(picked.take(1)))
        val single = reviewing.copy(selectedFiles = listOf(picked[0].uri))
        fun sized(name: String, bytes: Long) {
            val document = picked[0].copy(size = bytes, mime = attachmentMime(file.mime, file.name, bytes))
            review(name, single, Result.success(listOf(document)))
        }
        sized("158-oversize", FILE_LIMIT + 1)
        compose.onNodeWithText("> 100 MiB").assertIsDisplayed()
        compose.onNode(hasText(label(R.string.send)) and hasClickAction()).assertIsNotEnabled()
        sized("397-max-file", FILE_LIMIT)
        compose.onNodeWithText("100 MiB").assertIsDisplayed()
        compose.onNode(hasText(label(R.string.send)) and hasClickAction()).assertIsEnabled()
        sized("398-max-preview", IMAGE_LIMIT)
        sized("399-above-preview", IMAGE_LIMIT + 1)
        review("159-reading-files", reviewing, null)
        review("160-read-error", reviewing, Result.failure(ChirpException("DOCUMENT_UNAVAILABLE")))
        val bitmap = activity.assets.open("artwork/ChirpTidePanorama.jpg").use {
            checkNotNull(BitmapFactory.decodeStream(it))
        }
        val row = TransferState(file.copy(sender = incomingScope.author.entry), incomingScope, TransferPhase.Available, 100, cached = true)
        show("161-image") { ImageViewerContent(row, bitmap, false, true, {}, {}) }
        icon(R.string.zoom_in)
        capture("162-zoom")
        tap(R.string.fit_image)
        compose.onNodeWithText("100%").assertIsDisplayed()
        show("163-image-error") { ImageViewerContent(row, null, true, true, {}, {}) }
        show("164-image-loading") { ImageViewerContent(row, null, false, false, {}, {}) }
        val waiting = row.copy(phase = TransferPhase.Waiting, cached = false, progress = 0, remote = FileState.completed)
        val pending = call.copy(files = FilePanel(mapOf(file.id to waiting)))
        show("165-download-preview") { TransferList(pending, it.calls, {}, {}, {}) { _, _ -> } }
        show("166-no-transfers") { TransferList(call.copy(files = FilePanel()), it.calls, {}, {}, {}) { _, _ -> } }
        show("167-thumbnail") {
            ReadOnlyDialog(file.displayName, {}, R.drawable.ic_image) {
                Box(Modifier.fillMaxWidth(), contentAlignment = Alignment.Center) { AttachmentThumbnail(bitmap, true) {} }
            }
        }
    }

    @Test fun returningAndRegistration() {
        home("168-previous-site", ready.copy(site = site, sites = listOf(site), choosingSite = true))
        home("172-account-chooser", saved.copy(selected = null))
        scroll(R.string.recover)
        capture("174-alternate-login")
        val approved = pending.copy(receipts = mapOf(receiptKey to receipt.copy(state = "approved")),
            accounts = pending.accounts + saved.accounts.last())
        compose.runOnIdle { scene = { ChirpApp(activity, approved, CallState(), it) } }
        scroll(R.string.activate)
        capture("175-activate")
        tap(R.string.activate)
        capture("176-activate-confirm")
        val correction = slot.copy(application = application.copy(correcting = true))
        home("177-correct-request", pending.copy(receipts = emptyMap(), accounts = listOf(AccountChoice(me.account, null, correction))))
        focusField(R.string.nickname)
        input(R.string.nickname, "海风")
        aboveKeyboard(R.string.confirm_nickname)
        capture("178-nickname")
        compose.onNodeWithText(label(R.string.nickname)).performImeAction()
        scroll(R.string.confirm_nickname).performClick()
        compose.onNodeWithText(label(R.string.submit_correction)).assertIsDisplayed()
        capture("179-new-name")
    }

    @Test fun backupAndDismissal() {
        compose.runOnIdle { scene = connectedSetup(register = true) }
        input(R.string.nickname, "晴".repeat(81))
        capture("180-create")
        input(R.string.nickname, "晴云")
        aboveKeyboard(R.string.make_backup)
        capture("183-create-ready")
        val draft = SetupState(me, application, keyFile = keyFile, passwordFile = passFile, checked = false,
            needsManualReadBack = true)
        compose.runOnIdle { scene = connectedSetup(true, draft) }
        capture("184-backup-exported")
        back()
        capture("185-discard-backup")
        show("186-backup-recovered", connectedSetup(false, SetupState(me, application.copy(name = null), checked = true)))
        back()
        capture("187-discard-recovery")
        val attempt = PairingAttempt(me.account, devices[1].id)
        show("188-incomplete-pair") { NewDevice(connected.copy(attempt = attempt), it) {} }
        tap(R.string.reviewed)
        capture("189-acknowledge-pair")
        val child = IdentitySlot(me.account, attempt.device, devices[1].fingerprint, null, true)
        val choices = listOf(AccountChoice(me.account, saved.choice?.active, child))
        val paired = saved.copy(attempt = attempt, accounts = choices)
        home("190-login-paired", paired)
        scroll(R.string.pair_login).performClick()
        capture("191-pair-will-replace")
        val code = Comparison("bd".repeat(32), ComparisonKind.Request, deadline(), step = ComparisonStep.Compare,
            code = "0682-0059-0712", peer = me, replacing = child)
        home("192-replace-pending", paired.copy(attempt = null, comparison = code))
        scroll(R.string.numbers_match).performClick()
        scroll(R.string.replace_staged).performClick()
        assertPinnedDeadline()
        capture("193-agree-replace")
        home("194-pair-expired", connected.copy(comparison = code.copy(deadline = 0, replacing = null)))
    }

    private fun connectedSetup(register: Boolean, form: SetupState? = null): @Composable (MainViewModel) -> Unit =
        { model -> Setup(activity, register, connected.copy(setup = form), model) {} }

    @Test fun avatarImportFeedbackKeepsTheEditorAndNickname() {
        val name = "晚风"
        val account = active.copy(profileDraft = ProfileDraft(name = name))
        lateinit var viewModel: MainViewModel
        compose.runOnIdle {
            scene = { model ->
                SideEffect { viewModel = model }
                val feedback by model.state.collectAsState()
                ChirpApp(activity, account.copy(failure = feedback.failure), CallState(), model)
            }
        }
        tap(R.string.my_tab)
        tap(R.string.edit_profile)
        val messages = activity.resources.getStringArray(R.array.client_error_messages)
        val nickname = compose.onNode(hasSetTextAction())
        for ((shot, code) in listOf(
            "601-avatar-unsupported" to "AVATAR_INVALID",
            "602-avatar-large-file" to "AVATAR_FILE_TOO_LARGE",
            "603-avatar-large-image" to "AVATAR_DIMENSIONS",
            "604-avatar-large-png" to "AVATAR_TOO_LARGE",
            "605-avatar-unreadable" to "DOCUMENT_UNAVAILABLE",
        )) {
            compose.runOnIdle { viewModel.report(code) }
            val text = messages.single { it.startsWith("$code=") }.substringAfter('=')
            compose.onNodeWithText(text).assertIsDisplayed()
            capture(shot)
            tap(R.string.close)
            compose.onNodeWithText(text).assertDoesNotExist()
            nickname.assertTextContains(name)
        }
        compose.onNodeWithText(label(R.string.pick_photo)).assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(label(R.string.choose_photo_file)).assertDoesNotExist()
        capture("606-avatar-try-again")
    }

    @Composable
    private fun rememberImages(load: suspend (Profile) -> ByteArray): ProfileImages {
        val scope = rememberCoroutineScope()
        val images = remember { ProfileImages(scope, me.account, load) }
        DisposableEffect(images) { onDispose { images.close() } }
        return images
    }

    @Test fun downloadedAvatarsRetryAfterASnapshotAndDropStalePreviews() {
        val source = activity.resources.openRawResource(R.drawable.ic_chirp_avatar).use { PreparedAvatar.prepare(it.readBytes()) }
        val valid = user.me.copy(avatarRevision = sha384(source.png).hex())
        val badBytes = byteArrayOf(0, 1, 2)
        val invalid = valid.copy(revision = valid.revision + 1, avatarRevision = sha384(badBytes).hex())
        val selected = "晚风"
        var profile by mutableStateOf(valid)
        var attempts = 0
        val release = CompletableDeferred<Unit>()
        lateinit var cache: ProfileImages
        compose.runOnIdle {
            scene = { model ->
                val images = rememberImages { item ->
                    if (item == invalid) badBytes else {
                        check(item == valid)
                        release.await()
                        if (++attempts <= 3) throw IOException("Offline test fixture")
                        source.png
                    }
                }
                SideEffect { cache = images }
                val draft = active.copy(
                    signed = user.copy(profiles = user.profiles + (me.account to profile)),
                    images = images, profileDraft = ProfileDraft(name = selected))
                EditProfile(activity, draft, model) {}
            }
        }
        compose.onNodeWithText(label(R.string.loading_avatar)).assertIsDisplayed()
        capture("616-avatar-loading")
        release.complete(Unit)
        compose.waitUntil("Await a fresh directory after interrupted downloads", 6_000) {
            compose.onAllNodesWithText(label(R.string.avatar_retry)).fetchSemanticsNodes().isNotEmpty()
        }
        capture("617-avatar-waiting")
        compose.runOnIdle {
            check(attempts == 3)
            cache.retain(listOf(valid))
        }
        compose.waitUntil("Display the retried avatar", 5_000) {
            compose.onAllNodesWithContentDescription(label(R.string.avatar)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onNodeWithText(label(R.string.avatar_retry)).assertDoesNotExist()
        capture("618-avatar-recovered")
        compose.runOnIdle {
            check(attempts == 4)
            profile = invalid
            cache.retain(listOf(invalid))
        }
        compose.waitUntil("Invalid image instead of the previous revision", 5_000) {
            compose.onAllNodesWithText(label(R.string.avatar_invalid)).fetchSemanticsNodes().isNotEmpty()
        }
        compose.onAllNodesWithContentDescription(label(R.string.avatar)).assertCountEquals(0)
        compose.onNode(hasSetTextAction()).assertTextContains(selected)
        compose.onNodeWithText(label(R.string.remove_photo)).assertIsDisplayed().assertIsEnabled()
        capture("619-avatar-invalid-revision")
    }

    @Test fun profileEditsAndPairingReminders() {
        val image = activity.resources.openRawResource(R.drawable.ic_chirp_avatar).use { PreparedAvatar.prepare(it.readBytes()) }
        val changed = ProfileDraft(name = "海上来信", replacement = image)
        show("195-profile-photo") { EditProfile(activity, active.copy(profileDraft = changed), it) {} }
        back()
        capture("196-discard-profile")
        val hasPhoto = user.me.copy(avatarRevision = sha384(image.png).hex())
        val signed = active.copy(signed = user.copy(profiles = user.profiles + (me.account to hasPhoto)))
        show("197-remove-photo") { EditProfile(activity, signed.copy(images = rememberImages { image.png }), it) {} }
        show("198-photo-undo") { EditProfile(activity, signed.copy(profileDraft = ProfileDraft(removing = true)), it) {} }
        show("199-photo-retry") { EditProfile(activity, active.copy(profileDraft = changed.copy(nameSaved = true)), it) {} }
        val issued = listOf(devices[1].fingerprint, "cd".repeat(48))
        show("200-devices-waiting") { Devices(activity, active.copy(issued = issued.take(1)), it) {} }
        val inactive = devices[1].copy(revoked = true)
        val more = inactive.copy(id = "45".repeat(32), fingerprint = "74".repeat(48), revoked = false)
        show("201-devices-unregistered") {
            Devices(activity, active.copy(devices = listOf(devices[0], inactive, more), issued = issued), it) {}
        }
        scroll(R.string.site_devices).performClick()
        scroll(R.string.details).performClick()
        scroll(R.string.inactive_device)
        capture("202-devices-inactive")
        val lastDevice = compose.onAllNodesWithText(label(R.string.details)).onLast().performScrollTo()
        capture("203-devices-collapsed")
        lastDevice.performClick()
        frameAction(R.string.revoke)
        capture("204-devices-revoke")
        home("205-in-call-entry", active.copy(issued = issued), call)
        tap(R.string.my_tab)
        capture("206-in-call-account")
        scroll(R.string.audio_settings)
        capture("207-audio-entry")
    }

    @Test fun permissionExplanationsAndLinks() {
        val next = mutableStateOf(ready)
        show("208-settings-start") { ChirpApp(activity, next.value, CallState(), it) }
        icon(R.string.settings)
        compose.runOnIdle { next.value = ready.copy(proposed = site) }
        capture("209-settings-new-link")
        tap(R.string.check_site)
        capture("210-review-link")
        var index = 211
        for (permission in ChirpPermission.entries) {
            if (permission == ChirpPermission.LocalNetwork && Build.VERSION.SDK_INT < 37) continue
            for (stage in PermissionPrompt.entries) {
                show("${index++}-${permission.name}-${stage.name}") {
                    PermissionDialog(permission, stage, {}, {})
                }
            }
        }
        home("220-microphone-settings", active.copy(failure = ClientFailure("MICROPHONE_PERMISSION")), call)
    }

    @Test fun cameraAndPhotoSource() {
        // The test runner must explicitly grant the camera on an emulator using a virtual scene.
        assumeTrue(activity.checkSelfPermission(android.Manifest.permission.CAMERA) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED)
        compose.runOnIdle { scene = { ChirpApp(activity, ready, CallState(), it) } }
        fun scan(name: String, choose: String, title: Int) {
            tap(if (title == R.string.scan_site) R.string.scan_connection_qr else R.string.scan_qr)
            compose.waitUntil(15_000) {
                compose.onAllNodesWithText(label(R.string.camera_preparing)).fetchSemanticsNodes().isEmpty() &&
                    compose.onAllNodesWithText(label(R.string.scan_camera_hint)).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithText(label(title)).assertIsDisplayed()
            capture(name)
            compose.onAllNodesWithText(label(R.string.pair_choose_image)).onLast().performClick()
            compose.onNodeWithText(label(R.string.choose_photo_file)).assertIsDisplayed()
            capture(choose)
        }
        scan("221-virtual-camera", "222-scanner-source", R.string.scan_site)
        compose.runOnIdle { scene = { Devices(activity, active.copy(devices = devices.take(2)), it) {} } }
        scan("470-device-camera", "471-device-import", R.string.scan_device)
    }

    @Test fun administrationMembersAndRequests() {
        manage(AdminPage.Members)
        tap("Cirrus")
        frameAction(R.string.ban_device)
        capture("223-admin-device-actions")
        manage(AdminPage.Members)
        tap("听雨")
        frameAction(R.string.reset_name)
        capture("224-revoked-device")
        compose.onNodeWithText(label(R.string.ban_device)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.ban_account)).assertIsDisplayed()
        val rows = devices.map { if (it.account == other.account) it.copy(banned = true) else it }
        manage(AdminPage.Members, admin.copy(adminData = adminData.copy(devices = rows)))
        compose.onNodeWithText(label(R.string.own_account), substring = true).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.banned), substring = true).assertIsDisplayed()
        capture("596-account-and-device-status")
        tap("Cirrus")
        frameAction(R.string.reset_name).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.ban_account)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.ban_device)).assertDoesNotExist()
        capture("597-banned-account")
        manage(AdminPage.Members)
        input(R.string.search_devices, "unlisted")
        capture("225-no-devices")
        manage(AdminPage.Requests, admin.copy(adminData = adminData.copy(requests = emptyList(), open = false)))
        capture("226-closed-registration")
        manage(AdminPage.Requests, admin.copy(adminData = null))
        capture("227-admin-unavailable")
        val row = adminData.requests.first().copy(kind = "recover")
        val approval = AdminAction.Decision(row, true)
        val recovery = admin.copy(adminData = adminData.copy(requests = listOf(row)))
        fun confirm(action: AdminAction, state: MainState = recovery, end: Long = deadline()) =
            state.copy(intent = Administration.Intent(action, byteArrayOf(), "ce".repeat(32), end))
        home("228-review-recovery", confirm(approval))
        scroll(R.string.checked_request).performClick()
        assertPinnedDeadline()
        capture("229-checked-recovery")
        home("230-expired-approval", confirm(approval, end = 0))
        home("231-request-changed", confirm(approval, admin))
        home("232-ban-self", confirm(AdminAction.Member(devices[0], AdminAction.Member.Operation.Ban)))
        home("233-ban-local-device", confirm(AdminAction.Member(devices[0], AdminAction.Member.Operation.BanDevice)))
        home("234-open-registration", confirm(AdminAction.Registration(true), admin.copy(adminData = adminData.copy(open = false))))
    }

    @Test fun administrationRoomEditors() {
        val edits = mapOf("" to RoomDraft(name = "夜航"),
            studio.id to RoomDraft(name = "海岸录音室", description = "周末即兴录音，欢迎来听。"))
        manage(AdminPage.Rooms, admin.copy(roomDrafts = edits))
        capture("235-new-room-ready")
        tap(studio.name)
        scroll(R.string.save_description)
        capture("236-admin-room-draft")
        scroll(R.string.room_password).performClick()
        frameAction(R.string.repeat_room_password)
        capture("237-password-editor")
        input(R.string.room_password, "room example")
        focusField(R.string.repeat_room_password)
        input(R.string.repeat_room_password, "different")
        aboveKeyboard(R.string.set_password)
        capture("238-password-different")
        input(R.string.repeat_room_password, "room example")
        aboveKeyboard(R.string.set_password)
        capture("239-password-ready")
        frameAction(R.string.delete_room)
        capture("240-room-deletion")
        manage(AdminPage.Rooms)
        tap(lobbyRoom.name)
        compose.onAllNodesWithText(label(R.string.kick)).onLast().performScrollTo()
        capture("241-kick-controls")
        val stale = admin.copy(signed = admin.signed!!.copy(lobby = lobby.copy(
            rooms = rooms.map { if (it.id == studio.id) it.copy(name = "改名中") else it })))
        manage(AdminPage.Rooms, stale)
        tap(studio.name)
        scroll(R.string.rename_room)
        capture("242-room-changed")
    }

    @Test fun administrationMaintenance() {
        manage(AdminPage.Site)
        focusField(R.string.duration_minutes)
        input(R.string.duration_minutes, "1441")
        aboveKeyboard(R.string.maintenance_start)
        capture("243-maintenance-invalid")
        val off = Maintenance(3, true, nowSeconds() - 900, nowSeconds() - 30)
        val state = admin.copy(adminData = adminData.copy(maintenance = off),
            signed = admin.signed!!.copy(lobby = lobby.copy(maintenance = off)))
        manage(AdminPage.Site, state)
        capture("244-maintenance-overdue")
        compose.onNodeWithText(site.rootFingerprint).performScrollTo()
        capture("245-admin-site-info")
        val intent = Administration.Intent(AdminAction.Window(off.revision, 0), byteArrayOf(), "ce".repeat(32), deadline())
        home("246-maintenance-end", state.copy(intent = intent))
    }

    private fun builtInOutputs(): List<CallEndpointCompat> =
        listOf("Earpiece" to CallEndpointCompat.TYPE_EARPIECE, "Speaker" to CallEndpointCompat.TYPE_SPEAKER)
            .map { (label, type) -> CallEndpointCompat(label, type, android.os.ParcelUuid(java.util.UUID.randomUUID())) }

    @Test fun stageDetailsAndRoutes() {
        val routes = builtInOutputs()
        val stage = call.copy(endpoints = routes, endpoint = routes.first(), files = FilePanel(), chat = ChatState())
        room("247-earpiece", stage)
        compose.onNodeWithContentDescription(label(R.string.audio_use_speaker)).performTouchInput { longClick() }
        capture("248-hold-route-menu")
        room("249-speaker", stage.copy(endpoint = routes.last()))
        room("250-changing-output", stage.copy(routeChanging = true))
        room("251-microphone-on", stage.copy(micRequested = true, micOn = true))
        room("252-mic-starting", stage.copy(micRequested = true, micChanging = true))
        room("253-joining-media", stage.copy(phase = CallPhase.Securing, chatVisible = false,
            admitted = true, connectingMedia = true, speaking = emptySet()))
        room("254-leaving", CallState(room = stage.room, phase = CallPhase.Leaving, entryID = stage.entryID))
        room("255-solo", stage.copy(members = stage.members.take(1), speaking = emptySet()))
        tap(activity.getString(R.string.you_name, user.me.name))
        capture("256-my-identity")
        val entry = stage.members[1].person.entry
        room("257-custom-volume", stage.copy(volumes = mapOf(entry to 1.4f)), state = admin)
        tap("阿青")
        assertGain("140%")
        capture("258-reset-volume")
        scroll(R.string.kick)
        capture("259-member-entry")
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val rotation = Rotation(7, "scheduled_rotation", wall - 98000, wall - 85000, 180000, now + 82000, 3,
            null, null, 3, false, 0, 0, now, deadline())
        room("260-previous-key", stage.copy(keys = KeySchedule(rotation, ScheduleMode.Previous),
            phase = CallPhase.Securing, audience = null))
        icon(R.string.key_details)
        capture("261-previous-key-details")
        compose.onNodeWithText(label(R.string.room_id)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.room_description)).assertDoesNotExist()
    }

    @Test fun voiceStatesAndFeedback() {
        val input = AudioDevice(1, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_MIC)
        val options = AudioState(activation = true, inputs = listOf(input), actualInput = input, applied = true)
        for ((index, phase) in listOf(MicrophoneTestPhase.Starting, MicrophoneTestPhase.Playing,
            MicrophoneTestPhase.Stopping).withIndex()) {
            compose.runOnIdle {
                scene = { AudioSettingsForm(options.copy(test = phase, progress = .45f), CallState(), {}) }
            }
            val playing = phase == MicrophoneTestPhase.Playing
            frameAction(if (playing) R.string.microphone_stop_playback else R.string.microphone_test_stop)
            compose.onNodeWithText(label(R.string.microphone_test_start)).assertDoesNotExist()
            if (playing) compose.onNodeWithText(label(R.string.microphone_test_discard)).assertIsDisplayed()
            capture("${263 + index}-test-${phase.name}")
        }
        val routes = builtInOutputs()
        val live = call.copy(endpoints = routes, endpoint = routes.last(), micOn = true, micRequested = true)
        show("266-chosen-preset") {
            AudioSettingsForm(options.copy(preset = AudioPreset.WebRTC, fellBack = true), live, {})
        }
        scroll(R.string.audio_output).performClick()
        scroll(R.string.membership_sounds)
        capture("267-call-output")
        scroll(R.string.microphone_test_leave)
        capture("268-call-test-blocked")
        show("269-muted-settings") { AudioSettingsForm(options, call, {}) }
        scroll(R.string.voice_activation).performScrollTo()
        scroll(R.string.audio_threshold_help)
        capture("270-muted-meter")
        show("271-revoked-mic") { AudioSettingsForm(options.copy(error = "MICROPHONE_PERMISSION"), CallState(), {}) }
        frameAction(R.string.permission_settings)
        capture("272-grant-mic")
        val measuring = options.copy(reading = CaptureReading(-57f, open = false, processing = true, preset = AudioPreset.RNNoise))
        show("273-below-threshold") { AudioSettingsForm(measuring, live, {}) }
        scroll(R.string.audio_threshold_help)
        capture("274-noise-gate")
        show("275-resuming") { AudioSettingsForm(options, call.copy(held = true, resumingAudio = true), {}) }
        scroll(R.string.resuming_audio)
        capture("276-resuming-call")
    }

    @Test fun chatControls() {
        val sample = call.copy(chat = call.chat.copy(unread = 0), files = FilePanel())
        val failed = sample.chat.messages.first { it.own && it.attachment == null }.copy(delivery = Delivery.Failed)
        val last = sample.chat.messages.last()
        room("277-cleared-file", sample, true)
        tap("阿青")
        capture("278-message-author")
        room("279-delivery-failed", sample.copy(chat = ChatState(listOf(failed))), true)
        room("280-restore-disabled", sample.copy(chat = ChatState(listOf(failed), draft = "刚才的海浪声很合适")), true)
        room("281-chat-held", sample.copy(held = true), true)
        room("282-chat-microphone-on", sample.copy(micOn = true, micRequested = true), true)
        room("283-chat-rekey", sample.copy(phase = CallPhase.Securing, audience = null), true)
        compose.onNodeWithContentDescription(label(R.string.send)).assertIsNotEnabled()
        val solo = sample.copy(members = call.members.take(1), chat = ChatState())
        room("285-chat-alone", solo, true)
        icon(R.string.attach)
        compose.onNodeWithText(label(R.string.attachment_needs_member)).assertIsDisplayed()
        capture("286-attachment-alone")
        room("287-chat-maintenance", sample.copy(maintenance = true), true)
        room("288-chat-rejected", sample.copy(chat = sample.chat.copy(rejected = true, draft = "今晚的节目单\n".repeat(8))), true)
        val thread = List(26) { i ->
            last.copy(id = "message-$i", text = if (i == 25) last.text else "第 ${i + 1} 首 · 旅途中的风景")
        }
        room("289-chat-continuation", sample.copy(chat = ChatState(thread, unread = 3)), true)
        compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(12)
        capture("290-chat-jump")
        tap(activity.getString(R.string.unread_count, 3))
        capture("291-chat-latest")
    }

    @Test fun securityTasksAndOriginalAudience() {
        val (state, sample) = previewCall()
        val guest = sample.verificationTargets.last()
        val invite = Invitation("6a".repeat(32), guest.peer.account, guest.peer.id, guest.peer.fingerprint, guest.incoming)
        val account = checkNotNull(state.signed)
        val invited = state.copy(signed = account.copy(lobby = account.lobby.copy(invitations = listOf(invite))))
        room("623-invited", sample, state = invited)
        val details = label(R.string.security_details)
        compose.onNode((hasText(details) or hasContentDescription(details)) and hasClickAction()).performClick()
        val review = compose.onNode(hasText(label(R.string.sas_review)) and hasAnyAncestor(isDialog()))
        review.assertIsDisplayed().assertIsEnabled()
        compose.onNodeWithText(label(R.string.sas_accept)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.sas_again)).assertDoesNotExist()
        capture("624-invited-first")
        tap(activity.getString(R.string.security_completed, 1))
        scroll(R.string.sas_again).assertIsEnabled()
        capture("625-verified-expanded")
        scroll(R.string.security_others).performClick()
        scroll(R.string.pair_incomplete)
        capture("626-read-only-pairs")
        var current by mutableStateOf(invited)
        show("626-incoming") { model ->
            RoomScreen(activity, current, sample, model, false, {}, {},
                reviewVerification = { current = current.withRoomReview(it) })
        }
        tap("小满")
        review.performScrollTo().assertIsEnabled()
        capture("626-review-invitation")
        review.performClick()
        compose.onNodeWithText(label(R.string.sas_accept)).assertIsEnabled()
        tap(R.string.sas_later)
        compose.onNodeWithText(label(R.string.sas_review)).assertIsDisplayed()
        val (strangers, unverified) = previewCall(verified = false)
        room("626-unverified", unverified, state = strangers)
        val prefix = checkNotNull(unverified.members[1].author.fingerprint).take(12)
        compose.onNode(hasText(prefix, substring = true) and hasClickAction()).performScrollTo().performClick()
        scroll(R.string.sas_start).assertIsEnabled()
        capture("626-start-verification")
        room("627-live-member", sample, state = state)
        tap("阿青")
        compose.onNodeWithText(label(R.string.sas_again)).assertDoesNotExist()
        capture("628-same-device")
        scroll(R.string.member_identity).performClick()
        scroll(R.string.sas_again).assertIsEnabled()
        frameAction(R.string.entry_id)
        capture("628-expanded-identity")
        val received = sample.chat.messages.first()
        room("629-authored-message", sample.copy(chat = ChatState(listOf(received)), files = FilePanel()), true, state)
        icon(R.string.message_details)
        capture("630-original-folded")
        scroll(R.string.sas_again).assertIsEnabled()
        tap(activity.getString(R.string.message_recipients, received.scope.recipients.size))
        capture("631-original-recipients")
    }

    @Test fun verificationOverChatAndCompletedProgress() {
        val (state, sample) = previewCall()
        val own = sample.chat.messages.first { it.own }.scope
        val received = sample.chat.messages.first()
        val chat = ChatState(listOf(
            received,
            ChatMessage(received.scope, "海边录的那段声音", Delivery.Received),
            ChatMessage(received.scope, "还在吗？", Delivery.Received),
            ChatMessage(own, "还在。", Delivery.Sent),
            ChatMessage(own, "先听听海浪的声音。", Delivery.Sent),
            ChatMessage(own, "听到远处的海鸥了吗？", Delivery.Sent),
        ))
        val live = sample.copy(chat = chat, files = FilePanel())
        val choice = state.roomChoices(live).first()
        val guest = choice.target
        val offer = Invitation("6a".repeat(32), guest.peer.account, guest.peer.id, guest.peer.fingerprint, guest.incoming)
        val signed = checkNotNull(state.signed)
        val invited = state.copy(signed = signed.copy(lobby = signed.lobby.copy(invitations = listOf(offer))))
        room("632-consecutive", live, true, state)
        room("633-send-invite", live, true, state.copy(roomReview = choice))
        var current by mutableStateOf(invited)
        show("633-incoming-notice") { model ->
            RoomScreen(activity, current, live, model, true, {}, {},
                reviewVerification = { current = current.withRoomReview(it) })
        }
        tap(R.string.sas_review)
        capture("634-receive-invite")
        tap(R.string.sas_later)
        compose.onNodeWithText(label(R.string.sas_review)).assertIsDisplayed().assertIsEnabled()
        capture("634-after-later")
        tap(R.string.security_limited)
        val review = compose.onNode(hasText(label(R.string.sas_review)) and hasAnyAncestor(isDialog()))
        review.assertIsDisplayed().assertIsEnabled()
        capture("634-pending-details")
        review.performClick()
        compose.onNodeWithText(label(R.string.sas_accept)).assertIsEnabled()
        compose.runOnIdle { check(current.roomReview?.invitation == offer) }
        val comparison = state.previewComparison(live)
        val shown = checkNotNull(comparison.comparison)
        room("635-waiting", live, true, state.copy(comparison = shown.copy(code = null, step = ComparisonStep.Waiting)))
        room("636-compare", live, true, comparison)
        room("637-confirming", live, true, state.copy(comparison = shown.copy(step = ComparisonStep.Confirming)))
        val complete = live.security.copy(level = SecurityLevel.Verified,
            others = live.security.others.map { it.copy(status = PairStatus.Complete) })
        room("638-verified", live.copy(security = complete), true, state)
        tap(R.string.security_verified)
        tap(activity.getString(R.string.security_completed, 2))
        capture("639-verified-expanded")
    }

    @Test fun roomRiskAndVerificationStayAboveTheKeyboard() {
        val (session, sample) = previewCall(longName = true)
        val live = sample.copy(micOn = true, micRequested = true, files = FilePanel())
        var stage by mutableStateOf(live)
        var state by mutableStateOf(session.previewComparison(live))
        var chat by mutableStateOf(false)
        compose.runOnIdle {
            scene = { model ->
                RoomScreen(activity, state, stage, model, chat, { chat = it == Page.Chat }, {},
                    editComparison = { shown, note, hide ->
                        state = state.copy(comparison = shown.copy(note = note, minimized = hide))
                    })
            }
        }
        capture("616-sas-long-name")
        for (digits in listOf("0 0 4 2", "0 9 0 0", "0 0 0 7"))
            compose.onNodeWithContentDescription(digits, substring = true).performScrollTo().assertIsDisplayed()
        focusField(R.string.private_label)
        aboveKeyboard(R.string.security_limited)
        aboveKeyboard(label(R.string.mute), hasContentDescription(label(R.string.mute)))
        aboveKeyboard(R.string.minimize_verification)
        aboveKeyboard(label(R.string.private_label), hasSetTextAction())
        capture("617-sas-note-ime")
        tap(R.string.minimize_verification)
        capture("618-sas-minimized")
        icon(R.string.room_chat)
        compose.onNode(hasSetTextAction()).performClick()
        aboveKeyboard(R.string.security_limited)
        compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
        aboveKeyboard(label(R.string.send), hasContentDescription(label(R.string.send)))
        aboveKeyboard(R.string.sas_resume)
        capture("619-chat-risk-ime")
        compose.runOnIdle { stage = live.copy(security = RoomSecurity.Pending.copy(rosterChanged = true)) }
        aboveKeyboard(R.string.security_changed)
        capture("620-chat-members-changed")
        tap(R.string.sas_resume)
        compose.onNodeWithContentDescription("0 0 4 2", substring = true).assertIsDisplayed()
        capture("621-sas-resumed")
        tap(R.string.security_changed)
        capture("622-pending-progress")
    }

    @Test fun chatKeyboard() {
        fun edit() {
            compose.onNode(hasSetTextAction()).performClick()
            compose.waitUntil("Show keyboard controls", 6_000) {
                compose.onAllNodesWithContentDescription(label(R.string.hide_keyboard)).fetchSemanticsNodes().isNotEmpty()
            }
        }
        val sample = call.copy(chat = call.chat.copy(draft = "我来录一下开头，大家先听听？", draftFor = call.audience),
            files = FilePanel())
        room("292-compose", sample, true)
        edit()
        capture("293-keyboard-muted")
        icon(R.string.hide_keyboard)
        compose.onNode(hasSetTextAction()).assertIsNotFocused()
        capture("294-keyboard-hidden")
        room("295-compose-live", sample.copy(micOn = true, micRequested = true), true)
        edit()
        compose.onNodeWithContentDescription(label(R.string.microphone_on)).assertIsDisplayed().assertHasNoClickAction()
        capture("296-keyboard-live")
        icon(R.string.hide_keyboard)
        capture("297-live-hidden")
        fun dismissByDrag(empty: Boolean) {
            edit()
            aboveKeyboard(label(R.string.write_message), hasSetTextAction())
            val field = compose.onNode(hasSetTextAction())
            if (empty) {
                val label = compose.onNodeWithText(label(R.string.first_message)).fetchSemanticsNode().boundsInWindow
                val input = field.fetchSemanticsNode().boundsInWindow
                dragTranscript(label.center.x, label.center.y, input.top - 24f)
            } else {
                val list = compose.onNode(hasScrollToIndexAction()).fetchSemanticsNode().boundsInWindow
                dragTranscript(list.center.x, list.top + list.height * .08f, list.bottom - list.height * .08f)
            }
            compose.waitUntil("Dismiss keyboard by dragging the transcript", 5_000) {
                compose.runOnUiThread {
                    activity.window.decorView.rootWindowInsets?.isVisible(android.view.WindowInsets.Type.ime()) == false
                } && compose.onAllNodesWithContentDescription(label(R.string.hide_keyboard)).fetchSemanticsNodes().isEmpty()
            }
            field.assertIsNotFocused().assertTextContains(sample.chat.draft)
        }
        dismissByDrag(empty = false)
        compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
        compose.runOnIdle {
            scene = { model ->
                val empty = sample.copy(chat = sample.chat.copy(messages = emptyList(), unread = 0))
                RoomScreen(activity, inRoom, empty, model, true, {}, {})
            }
        }
        dismissByDrag(empty = true)
    }

    private fun dragTranscript(x: Float, from: Float, to: Float) {
        // imeNestedScroll acquires control of the keyboard asynchronously from
        // the system. Deliver a real-time drag with frames between move events.
        val start = SystemClock.uptimeMillis()
        val fingers = arrayOf(MotionEvent.PointerProperties().apply {
            toolType = MotionEvent.TOOL_TYPE_FINGER
            id = 0
        })
        for (step in 0..15) {
            if (step != 0) SystemClock.sleep(16)
            val action = when (step) {
                0 -> MotionEvent.ACTION_DOWN
                15 -> MotionEvent.ACTION_UP
                else -> MotionEvent.ACTION_MOVE
            }
            val y = from + (to - from) * step / 15
            val coords = MotionEvent.PointerCoords().also {
                it.x = x
                it.y = y
                it.pressure = if (step < 15) 1f else 0f
            }
            val motion = MotionEvent.obtain(start, SystemClock.uptimeMillis(), action, 1, fingers,
                arrayOf(coords), 0, 0, 1f, 1f, 0, 0, InputDevice.SOURCE_TOUCHSCREEN, 0)
            try {
                check(instrument.uiAutomation.injectInputEvent(motion, true))
            } finally {
                motion.recycle()
            }
        }
    }

    @Test fun transferStates() {
        val base = checkNotNull(call.files.upload)
        val sample = call.copy(files = FilePanel(), chat = ChatState())
        fun row(index: Int, name: String, phase: TransferPhase, outgoing: Boolean = false): TransferState {
            val scope = if (outgoing) outgoingScope else incomingScope
            return TransferState(base.info.copy(id = index.toString(16).padStart(32, '0'), name = name,
                sender = scope.author.entry), scope, phase)
        }
        fun panel(name: String, vararg rows: TransferState, policy: AttachmentPolicy = AttachmentPolicy.Normal) {
            val value = sample.copy(files = FilePanel(rows.reversed().associateBy { it.info.id }, policy = policy))
            show(name) { TransferList(value, it.calls, {}, {}, {}) { _, _ -> } }
        }
        room("298-empty-transfers", sample, true)
        compose.onNodeWithContentDescription(label(R.string.transfers)).assertDoesNotExist()
        room("300-preparing", sample.copy(files = FilePanel(senderBusy = true)), true)
        icon(R.string.transfers)
        capture("301-cancel-preparation")
        room("302-exporting", sample.copy(exporting = true), true)
        panel("303-cancelling",
            row(1, "演出海报.pdf", TransferPhase.Cancelling, true).copy(error = "CLIENT_NETWORK_TIMEOUT", remote = FileState.uploading),
            row(2, "合奏录音.wav", TransferPhase.Cancelling, true).copy(remote = FileState.uploading),
            row(3, "原始音轨.zip", TransferPhase.Cancelled, true).copy(remote = FileState.cancelled))
        panel("304-pending-receipt",
            row(4, "吉他谱.pdf", TransferPhase.Retryable).copy(progress = 100, cached = true, pendingReceipt = true,
                error = "CLIENT_NETWORK_TIMEOUT", remote = FileState.completed),
            row(5, "演奏笔记.txt", TransferPhase.Verifying).copy(progress = 99, remote = FileState.completed))
        panel("305-expired",
            row(6, "开场录音.wav", TransferPhase.Expired).copy(remote = FileState.expired),
            row(7, "无损音轨.zip", TransferPhase.Failed).copy(error = "DOCUMENT_UNAVAILABLE"),
            row(8, "调音台参数.pdf", TransferPhase.Waiting))
        panel("306-retry-upload",
            row(9, "新乐谱.pdf", TransferPhase.Retryable, true).copy(unpublished = true, cached = true,
                remote = FileState.reserved, error = "CLIENT_NETWORK_TIMEOUT"),
            row(10, "录音包.zip", TransferPhase.Retryable, true).copy(progress = 43, remote = FileState.paused))
        panel("307-paused-transfer",
            row(11, "试音记录.txt", TransferPhase.Reserving, true),
            row(12, "现场录制.wav", TransferPhase.Downloading).copy(progress = 34), policy = AttachmentPolicy.Paused)
        room("308-slow-transfer", call.copy(files = call.files.copy(policy = AttachmentPolicy.Constrained)), true)
        icon(R.string.transfers)
        capture("309-slow-panel")
        val selection = AttachmentSelection(java.util.UUID.randomUUID(), base.info.audience, base.info.sender)
        val track = SelectedDocument(Uri.parse("content://example.org/track"), "新年音乐会.wav", 4_321_000, "audio/wav")
        val review = sample.copy(selecting = selection, selectedFiles = listOf(track.uri))
        fun checkFile(name: String, value: CallState) {
            show(name) { FileReview(value, selection, Result.success(listOf(track)), true, {}, {}) }
            compose.onNode(hasText(label(R.string.send)) and hasClickAction()).assertIsNotEnabled()
        }
        checkFile("310-review-queued", review.copy(files = call.files.copy(policy = AttachmentPolicy.Paused)))
        checkFile("311-review-maintenance", review.copy(maintenance = true))
        checkFile("312-review-alone", review.copy(members = call.members.take(1)))
        checkFile("313-review-key-change", review.copy(phase = CallPhase.Securing, audience = null))
        checkFile("314-review-quota", review.copy(files = FilePanel(reserved = CACHE_LIMIT)))
    }

    @Test fun friendActions() {
        friends()
        tap("阿青")
        tap(R.string.edit_note)
        focusField(R.string.private_label)
        input(R.string.private_label, "阿青 · 吉他手")
        aboveKeyboard(R.string.save)
        capture("317-rename-keyboard")
        tap(R.string.cancel)
        tap(R.string.edit_note)
        capture("318-rename-reset")
        input(R.string.private_label, "云".repeat(80))
        capture("319-long-account-note")
        input(R.string.private_label, "云".repeat(81))
        compose.onNodeWithText(label(R.string.save)).assertIsNotEnabled()
        capture("320-invalid-account-note")
    }

    @Test fun accountContinuations() {
        val paired = saved.copy(attempt = PairingAttempt(me.account, me.id))
        show("326-saved-device") { NewDevice(paired, it) {} }
        scroll(R.string.clear_reminder_action).performClick()
        capture("327-forget-reminder")
        show("328-pairing-incomplete") { NewDevice(connected.copy(attempt = paired.attempt), it) {} }
        scroll(R.string.reviewed).performClick()
        capture("329-reviewed-previous")
        val blocked = pending.copy(accounts = pending.accounts + saved.accounts.last(), selected = other.account,
            receipts = emptyMap(), failure = ClientFailure("ACTIVATION_REQUIRED"), pendingApplication = slot)
        home("330-pending-account", blocked)
        home("331-review-pending-id", blocked.copy(selected = me.account, failure = null, pendingApplication = null))
        val comparison = Comparison("fe".repeat(32), ComparisonKind.Request, deadline(),
            qr = "chirp://pair?v=6&example=1")
        home("332-pair-clock", connected.copy(comparison = comparison, clock = ClockReading(ClockStatus.Unavailable)))
        val more = listOf(devices[1].fingerprint, "4b".repeat(48), "c9".repeat(48))
        show("333-multiple-approved") { Devices(activity, active.copy(issued = more, devices = devices.take(2)), it) {} }
        manage(AdminPage.Requests, admin.copy(busy = Operation.Loading))
        capture("334-refresh-requests")
    }

    @Test fun additionalAudioControls() {
        val reading = CaptureReading(-24f, open = true, processing = true, preset = AudioPreset.RNNoise)
        val measure = AudioState(applied = true, activation = true, test = MicrophoneTestPhase.Measuring,
            progress = .36f, reading = reading)
        show("335-no-route") { AudioSettingsForm(AudioState(), call, {}) }
        scroll(R.string.audio_output).performClick()
        scroll(R.string.membership_sounds)
        capture("336-output-pending")
        var sample by mutableStateOf(AudioState(applied = true, activation = true))
        compose.runOnIdle {
            scene = { AudioSettingsForm(sample, CallState(), {}, startTest = { sample = measure }) }
        }
        scroll(R.string.microphone_test_start)
        capture("337-mic-sample")
        tap(R.string.microphone_test_start)
        for (id in listOf(R.string.microphone_test_listen, R.string.microphone_test_stop)) {
            val node = compose.onNode(hasText(label(id)) and hasClickAction()).assertIsDisplayed().fetchSemanticsNode()
            check(node.boundsInWindow.height >= node.size.height - 1) { "Recording controls are clipped" }
        }
        capture("338-recording-level")
        val mic = call.copy(micRequested = true, micOn = true)
        show("339-applying-in-call") {
            androidx.compose.foundation.layout.Column {
                androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                    AudioSettingsForm(AudioState(changingPreset = true), mic, {})
                }
                ReturnToCall(mic, bottom = true, navigationEnabled = false) {}
            }
        }
        home("340-muted-while-rekeying", inRoom, mic.copy(micOn = false, phase = CallPhase.Securing, audience = null))
        home("341-held-during-call", inRoom, mic.interrupted())
    }

    @Test fun artworkAndKeyStates() {
        val title = "海上日出与远方灯塔的声音".repeat(7).take(80)
        val large = lobbyRoom.copy(name = title, description = "周末一起录制沿岸的自然声音，记得带上耳机。".repeat(16).take(280))
        val directory = active.copy(signed = user.copy(lobby = lobby.copy(rooms = listOf(large, studio))))
        home("343-long-room", directory)
        tap(title)
        capture("344-long-room-details")
        scroll(R.string.join_room)
        capture("345-long-room-join")
        room("346-long-call", call.copy(room = large), state = directory)
        icon(R.string.key_details)
        capture("347-long-call-details")
        room("348-no-key", call.copy(keys = null))
        icon(R.string.key_details)
        capture("349-key-unavailable")
        val own = request.copy(applicant = call.members[0].person.copy(admitted = false, alias = null),
            pairs = listOf(WaitingPair(call.members[1].person, null, TrustResult.eligible)))
        room("350-checking-devices", CallState(lobbyRoom, CallPhase.Securing, call.entryID, waiting = listOf(own)))
        icon(R.string.key_details)
        capture("351-key-pending")
        room("352-before-audio", CallState(lobbyRoom, CallPhase.Joining, call.entryID))
        icon(R.string.key_details)
        capture("353-key-establishing")
        val admission = Admission(lobbyRoom.id, requireNotNull(call.entryID))
        val changed = RoomSwitch(admission, studio.copy(name = "录音棚"))
        home("354-updated-room", active.copy(switching = changed), call)
    }

    @Test fun applicationAndOperationFeedback() {
        val stored = pending.copy(accounts = pending.accounts + saved.accounts.last(), selected = other.account,
            receipts = emptyMap(), failure = ClientFailure("STAGED_NOT_SELECTED"), pendingApplication = slot)
        home("355-stored-application", stored)
        val recoverSlot = slot.copy(application = application.copy(name = null), device = devices[1].id,
            fingerprint = devices[1].fingerprint)
        val recoverKey = checkNotNull(ReceiptKey.forSlot(site, recoverSlot))
        home("356-stored-account", stored.copy(selected = me.account, failure = null,
            pendingApplication = null, receipts = mapOf(recoverKey to receipt.copy(state = "approved", kind = "recover",
                fingerprint = devices[1].fingerprint)),
            accounts = listOf(AccountChoice(me.account, saved.choice?.active, recoverSlot)) + saved.accounts.last()))
        home("357-check-admin-change", admin.copy(failure = ClientFailure("RESTORED_CHANGE_UNKNOWN")))
        home("358-return-admin", admin.copy(notice = Success.LoginRestored))
    }

    @Test fun storageAndTaskCover() {
        var enabled by mutableStateOf(true)
        show("359-budget") {
            StorageSettingsForm(CACHE_LIMIT / 3, 7 * CACHE_LIMIT / 10 to 24, false, enabled, { error("Unexpected clear") }, {})
        }
        tap(R.string.cache_clear)
        capture("360-clear-budget")
        val clear = compose.onNode(hasText(label(R.string.cache_clear)) and hasClickAction() and hasAnyAncestor(isDialog()))
        clear.assertIsEnabled()
        compose.runOnIdle { enabled = false }
        clear.assertIsNotEnabled()
        capture("621-cache-busy")
        compose.runOnIdle { enabled = true }
        clear.assertIsEnabled()
        tap(R.string.cancel)
        show("361-all-reserved") { StorageSettingsForm(0L, CACHE_LIMIT to MAX_CHAT_ITEMS, false, true, {}, {}) }
        show("362-size-unavailable") { StorageSettingsForm(null, null, true, true, {}, {}) }
        home("363-clearing", active.copy(busy = Operation.ClearingFiles))
        home("364-before-cover", active)
        val cover = compose.runOnIdle {
            TaskPreview(activity.window.decorView, activity::setRecentsScreenshotEnabled).apply {
                setDark(theme == "dark")
                checkingOnWake(true)
            }
        }
        try {
            capture("365-task-cover")
            compose.runOnIdle { cover.checkingOnWake(false) }
            capture("366-after-cover")
            compose.onNodeWithText(lobbyRoom.name).assertIsDisplayed()
        } finally {
            compose.runOnUiThread { cover.close() }
        }
    }

    @Test fun feedbackAndInterruptedAudio() {
        val mic = call.copy(files = FilePanel(), micRequested = true, micOn = true)
        home("367-feedback-in-directory", active.copy(notice = Success.Updated), mic)
        home("368-feedback-in-call", active.copy(openedEntry = mic.entryID, notice = Success.Forgotten), mic)
        icon(R.string.room_chat)
        capture("369-feedback-in-chat")
        val newest = compose.onNodeWithText(mic.chat.messages.last().text).assertIsDisplayed().fetchSemanticsNode()
        val feedback = compose.onNodeWithText(label(R.string.forgotten_devices)).assertIsDisplayed().fetchSemanticsNode()
        check(newest.boundsInWindow.bottom < feedback.boundsInWindow.top)
        val paused = mic.interrupted()
        room("370-held", paused)
        room("371-chat-held", paused, chat = true)
        show("372-settings-held") { AudioSettingsForm(AudioState(), paused, {}) }
        frameAction(R.string.audio_resume_call)
        capture("373-settings-resume")
        room("374-resuming", mic.interrupted().copy(resumingAudio = true))
    }

    @Test fun systemAudioFeedback() {
        val routes = builtInOutputs()
        val id = android.os.ParcelUuid(java.util.UUID.randomUUID())
        val buds = CallEndpointCompat("Studio Buds", CallEndpointCompat.TYPE_BLUETOOTH, id)
        val twin = CallEndpointCompat(buds.name, buds.type, id)
        val connected = call.copy(endpoints = routes + listOf(buds, twin), endpoint = buds)
        room("375-headphones", connected)
        icon(R.string.audio_output_device)
        capture("376-ambiguous-output")
        val failed = call.copy(endpoint = routes.first(), endpoints = routes,
            failure = ClientFailure("AUDIO_ROUTE_UNAVAILABLE"))
        home("377-route-not-available", active, failed)
        val stage = active.copy(openedEntry = call.entryID)
        home("378-retry-route", stage, failed)
        compose.onNodeWithText(label(R.string.attention)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.audio_output_device)).assertIsDisplayed()
        home("379-silenced", stage, connected.copy(failure = ClientFailure(CAPTURE_SILENCED)))
        compose.onNodeWithText(label(R.string.attention)).assertIsDisplayed()
    }

    @Test fun delayedRouteAndMicrophone() {
        val awaitingMic = call.copy(micRequested = true, micOn = false, micChanging = true)
        room("380-mic-opening", awaitingMic)
        room("381-mic-opening-chat", awaitingMic, chat = true)
        home("382-mic-opening-banner", active, awaitingMic)
        val waiting = call.copy(endpoint = null, endpoints = emptyList())
        val speaker = AudioDevice(44, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)
        val audio = AudioState(outputs = listOf(speaker), output = speaker.id)
        show("383-managed-route") { AudioSettingsForm(audio, waiting, {}) }
        scroll(R.string.audio_output).performClick()
        scroll(R.string.membership_sounds)
        capture("384-managed-speaker")
        room("385-managed-room", waiting)
        icon(R.string.audio_output_device)
        capture("386-managed-sheet")
    }

    @Suppress("DEPRECATION") // Render Android's own expanded CallStyle template without posting a notification.
    @Test fun notificationActions() {
        val mic = call.copy(micRequested = true, micOn = true)
        val notices = listOf(call, mic,
            mic.copy(micOn = false, micChanging = true), mic.interrupted())
            .map { it.notification().build(activity, java.util.UUID.randomUUID().toString()) }
        try {
            val cards = notices.map { notice ->
                val builder = Notification.Builder.recoverBuilder(activity, notice)
                builder.createBigContentView() ?: builder.createContentView()
            }
            show("387-call-notifications") {
                Column(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    cards.forEach { card ->
                        Surface(shape = androidx.compose.foundation.shape.RoundedCornerShape(24.dp),
                            color = androidx.compose.material3.MaterialTheme.colorScheme.surfaceContainerHigh) {
                            AndroidView(factory = { ctx -> card.apply(ctx, android.widget.FrameLayout(ctx)) })
                        }
                    }
                }
            }
        } finally {
            notices.forEach { notice ->
                notice.contentIntent.cancel()
                notice.actions.forEach { it.actionIntent.cancel() }
            }
        }
    }

    @Test fun unnamedAudioDevices() {
        val bluetooth = CallEndpointCompat("", CallEndpointCompat.TYPE_BLUETOOTH,
            android.os.ParcelUuid(java.util.UUID.randomUUID()))
        val wired = CallEndpointCompat("", CallEndpointCompat.TYPE_WIRED_HEADSET,
            android.os.ParcelUuid(java.util.UUID.randomUUID()))
        val routes = builtInOutputs() + listOf(bluetooth, wired)
        val connected = call.copy(endpoints = routes, endpoint = bluetooth)
        room("388-bluetooth-fallback", connected)
        icon(R.string.audio_output_device)
        capture("389-unnamed-devices")
        val buds = AudioDevice(41, "Studio Buds", AudioDeviceInfo.TYPE_BLUETOOTH_SCO)
        val waiting = connected.copy(endpoint = routes.first())
        val audio = AudioState(outputs = listOf(buds), output = buds.id)
        show("390-headset-transition") { AudioSettingsForm(audio, waiting, {}) }
        scroll(R.string.audio_output).performClick()
        scroll(R.string.membership_sounds)
        capture("391-headset-options")
    }

    @Test fun connectionWithClockWarnings() {
        val drift = ClockReading(ClockStatus.OutOfSync, -16000L, true)
        val unavailable = ClockReading(ClockStatus.Unavailable, canRetry = true)
        home("392-saved-clock", ready.copy(site = site, clock = drift))
        home("393-unavailable-clock", ready.copy(clock = unavailable))
        home("394-checking-clock", ready.copy(clock = ClockReading(ClockStatus.Checking)))
        home("395-clock-and-accounts", saved.copy(clock = drift))
        home("396-clock-first-visit", connected.copy(clock = unavailable))
    }

    @Test fun browseBeforeJoining() {
        val full = lobbyRoom.copy(waiting = 10 - lobbyRoom.members.size)
        val seat = studio.copy(passwordRequired = false, waiting = 1, hasPlace = true)
        home("400-capacity", active.copy(signed = user.copy(lobby = lobby.copy(rooms = listOf(full, seat)))))
        tap(full.name)
        compose.onNodeWithText(label(R.string.join_room)).assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.room_full_help)).assertIsDisplayed()
        capture("401-full")
        back()
        tap(seat.name)
        compose.onNodeWithText(label(R.string.join_room)).assertIsEnabled()
        capture("402-reserved")
        home("403-new-admin", admin.copy(signed = user.copy(admin = true, lobby = lobby.copy(rooms = emptyList())),
            adminData = adminData.copy(rooms = emptyList())))
        tap(R.string.manage_rooms)
        capture("404-first-room")
        compose.runOnIdle { scene = { ChirpApp(activity, active, call, it) } }
        tap(studio.name)
        capture("405-switch-prompt")
        focusField(R.string.room_password)
        input(R.string.room_password, "demo")
        compose.onNodeWithText(label(R.string.join_room)).assertIsNotEnabled()
        aboveKeyboard(R.string.join_room)
        capture("406-invalid-password")
        input(R.string.room_password, "demo-room")
        icon(R.string.password_show)
        compose.onNodeWithContentDescription(label(R.string.password_hide)).assertIsDisplayed()
        capture("407-visible-password")
        icon(R.string.password_hide)
        compose.onNodeWithText(label(R.string.join_room)).assertIsEnabled()
        aboveKeyboard(R.string.join_room)
        capture("408-ready-to-switch")
        val pending = CallState(lobbyRoom, CallPhase.Joining, call.entryID)
        home("409-joining-elsewhere", active, pending)
        tap(studio.name)
        capture("410-already-joining")
    }

    @Test fun waitingActions() {
        val ownEntry = call.members.first().person.copy(admitted = false, alias = null)
        val pending = request.copy(applicant = ownEntry, pairs = listOf(WaitingPair(call.members[1].person, null, null)))
        val stage = CallState(lobbyRoom, CallPhase.Securing, call.entryID, waiting = listOf(pending))
        room("411-checking-authorization", stage)
        compose.onNodeWithText(label(R.string.place_expiry)).assertIsDisplayed()
        room("582-expired-place", stage.copy(waiting = listOf(pending.copy(expires = 0))))
        compose.onNodeWithText(label(R.string.place_elapsed)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.place_expiry)).assertDoesNotExist()
        val checking = pending.copy(pairs = pending.pairs.map { it.copy(memberResult = TrustResult.unavailable) })
        room("417-authorization", stage.copy(waiting = listOf(checking)))
        val kick = AdminAction.Kick(lobbyRoom.id, applicant.entry, RoomPerson(applicant.entry, applicant.account, "听雨"),
            AdminAction.Kick.WaitingTarget(requireNotNull(call.entryID), applicant.device))
        val intent = Administration.Intent(kick, byteArrayOf(), "ce".repeat(32), deadline())
        home("418-kick-waiting", admin.copy(intent = intent), awaiting)
        compose.onNode(hasText(label(R.string.remove_waiting)) and hasClickAction()).assertIsEnabled()
        home("419-expired-waiter", admin.copy(intent = intent), call)
        compose.onNode(hasText(label(R.string.remove_waiting)) and hasClickAction()).assertIsNotEnabled()
        val listing = request.copy(applicant = call.members[0].person.copy(admitted = false, alias = null),
            status = WaitingStatus.checking, pairs = emptyList())
        val own = CallState(lobbyRoom, CallPhase.Securing, call.entryID, waiting = listOf(listing))
        room("420-waiting-first", own)
        val pairs = listOf(WaitingPair(call.members[1].person, null, null))
        room("421-waiting-trust", own.copy(waiting = listOf(listing.copy(pairs = pairs))))
        room("422-preparing-again", own.copy(retrying = listing.id, waiting = listOf(listing.copy(
            status = WaitingStatus.preparing, pairs = listOf(WaitingPair(call.members[1].person,
                TrustResult.eligible, TrustResult.eligible))))))
    }

    @Test fun accountAndProgressDialogs() {
        compose.runOnIdle {
            scene = { ChirpApp(activity, active.copy(attempt = PairingAttempt(me.account, devices[1].id)), call, it) }
        }
        tap(R.string.my_tab)
        capture("423-review-last-device")
        scroll(R.string.logout).performClick()
        compose.onNodeWithText(label(R.string.logout_confirm)).assertIsDisplayed()
        capture("424-in-call-logout")
        val both = saved.copy(accounts = listOf(AccountChoice(me.account, saved.choice?.active,
            IdentitySlot(me.account, devices[1].id, devices[1].fingerprint, null, true))))
        compose.runOnIdle { scene = { ChirpApp(activity, both, CallState(), it) } }
        scroll(R.string.use_active)
        capture("425-use-current")
        tap(R.string.use_active)
        capture("426-use-current-confirm")
        home("427-recovered-clock", saved.copy(failure = ClientFailure("CLOCK_OFFSET")))
        home("428-busy-unlock", saved.copy(busy = Operation.Unlocking))
        home("429-check-room", active.copy(busy = Operation.CheckingRoom), call)
        home("430-switching", active.copy(busy = Operation.Switching))
        home("431-request-place", active.copy(busy = Operation.Joining))
        home("432-check-request", pending.copy(busy = Operation.Checking))
        home("433-submit-application", pending.copy(busy = Operation.Submitting))
        home("434-prepare-backup", connected.copy(busy = Operation.Backup))
        home("435-read-backup", connected.copy(busy = Operation.Reading))
        home("436-local-clear", saved.copy(busy = Operation.Clearing))
        home("437-logout", active.copy(busy = Operation.SigningOut))
        home("438-saving", active.copy(busy = Operation.Saving))
        home("439-preparing", active.copy(busy = Operation.Preparing))
        home("440-confirming", admin.copy(busy = Operation.Confirming))
    }

    @Test fun friendListsAndStorage() {
        friends(active.copy(signed = user.copy(allowed = user.allowed - other.id)))
        tap("阿青")
        capture("441-trust-expired")
        val second = other.copy(id = guest.id, fingerprint = guest.fingerprint)
        val rows = listOf(Friend(other, "Cloud", "android"), Friend(second, "Cloud", "windows"))
        friends(active.copy(signed = user.copy(friends = FriendList(1, rows))))
        tap("Cloud")
        capture("442-two-devices")
        compose.runOnIdle {
            scene = { model ->
                Friends(active, model, loadUsage = { it(TrustUsage(user.friends.version, 12288, emptyList())) }) {}
            }
        }
        tap(R.string.manage_seen)
        capture("443-nothing-to-forget")
        compose.runOnIdle { scene = { ChirpApp(activity, active, awaiting, it) } }
        tap(R.string.friends_tab)
        capture("446-pending-in-room")
    }

    @Test fun delayedVoiceAndPendingIdentity() {
        val entry = call.members[1].person.entry
        val now = SystemClock.elapsedRealtime()
        val track = TrackDiagnostic(entry, false, false, "POOR", null, null, null, null, null, true,
            subscriptionFailed = true, measuredAt = now)
        val sample = ReceptionSample("ed".repeat(32), now, setOf(entry), listOf(track), delayed = setOf(entry))
        val report = memberMonitor(call.copy(audioStartDelayed = true, speaking = emptySet()))
        report(sample)
        capture("447-retry-reception")
        compose.onNodeWithText(label(R.string.retry_voice)).assertIsDisplayed()
        report(sample)
        tap("阿青")
        assertGain("100%")
        capture("448-retry-member")
        report(sample)
        tap(R.string.call_diagnostics)
        compose.onAllNodesWithText(label(R.string.track_subscription_failed)).onFirst().assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.quality_now, label(R.string.quality_poor))).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.no_sample)).assertDoesNotExist()
        capture("449-track-failed")
        compose.runOnIdle { scene = { RoomScreen(activity, active, call.interrupted(), it, false, {}, {}) } }
        tap("阿青")
        capture("450-interrupted-volume")
        val waiting = call.members.toMutableList()
        waiting[1] = waiting[1].copy(author = RoomAuthor.unavailable(waiting[1].person), audio = null)
        room("451-identity-unknown", call.copy(members = waiting, speaking = emptySet(),
            phase = CallPhase.Securing, audience = null))
        tap(R.string.confirming_room_identity)
        capture("452-unknown-member")
        compose.onNodeWithText(label(R.string.mute_member)).assertDoesNotExist()
    }

    @Test fun memberReceptionStates() {
        val entry = call.members[1].person.entry
        val report = memberMonitor(call.copy(speaking = emptySet()))
        val now = SystemClock.elapsedRealtime()
        val track = TrackDiagnostic(entry, true, false, "GOOD", 6.2, 13.1, 0, 243, null, true, measuredAt = now)
        val sample = ReceptionSample("ed".repeat(32), now, setOf(entry), listOf(track))
        report(sample)
        tap("阿青")
        compose.onNodeWithText(label(R.string.call_diagnostics)).assertIsDisplayed()
        report(null) // The monitor clears expired samples while the sheet is visible.
        compose.onNodeWithText(label(R.string.no_sample)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.call_diagnostics)).assertDoesNotExist()
        capture("583-track-expired")
        fun status(value: ReceptionSample, title: Int, name: String) {
            report(value)
            compose.onAllNodesWithText(label(title)).onFirst().assertIsDisplayed()
            capture(name)
        }
        val quiet = sample.copy(tracks = emptyList())
        status(quiet.copy(participants = emptySet()), R.string.track_no_transport, "584-track-no-connection")
        status(quiet, R.string.track_not_published, "585-track-no-publication")
        fun checkTrack(value: TrackDiagnostic, title: Int, name: String) =
            status(sample.copy(tracks = listOf(value)), title, name)
        checkTrack(track.copy(quality = "LOST"), R.string.track_network_lost, "586-track-lost")
        checkTrack(track.copy(subscribed = false, playable = false), R.string.track_unsubscribed, "587-track-unsubscribed")
        checkTrack(track.copy(playable = false), R.string.track_not_playable, "588-track-not-ready")
        checkTrack(track.copy(decryptionFailed = true),
            R.string.track_decrypt_failed, "589-track-not-verified")
        checkTrack(track, R.string.track_waiting, "590-track-waiting")
        checkTrack(track.copy(muted = true), R.string.microphone_off, "591-track-muted")
        val first = track.copy(trackID = "a", quality = "EXCELLENT", received = 12345, averageJitterBufferMS = 12.3)
        val second = track.copy(trackID = "b", lastDecryptedAt = now - 50)
        val pair = sample.copy(tracks = listOf(second, first))
        report(pair)
        tap(R.string.call_diagnostics)
        val one = activity.getString(R.string.track_index, 1)
        val two = activity.getString(R.string.track_index, 2)
        compose.onNodeWithText(one).assertIsDisplayed()
        compose.onNodeWithText(activity.getString(R.string.quality_now, label(R.string.quality_excellent))).assertIsDisplayed()
        capture("592-tracks-expanded")
        report(pair)
        scroll(R.string.listening_limits)
        compose.onNodeWithText(two).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.no_verified_frame)).assertIsDisplayed()
        capture("593-tracks-ordered")
        report(null)
        compose.onNodeWithText(two).assertDoesNotExist()
        val quietCall = call.withMemberVolume(entry, 1.4f).withMemberVolume(entry, 0f)
        compose.runOnIdle { scene = { RoomScreen(activity, inRoom, quietCall, it, false, {}, {}) } }
        tap("阿青")
        assertGain("0%")
        compose.onNodeWithText(activity.getString(R.string.unmute_member, 140)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.reset_volume)).assertIsDisplayed()
        capture("594-muted-custom-gain")
        compose.runOnIdle { scene = { RoomScreen(activity, inRoom, call.withMemberVolume(entry, 2f), it, false, {}, {}) } }
        tap("阿青")
        assertGain("200%")
        capture("595-max-gain")
    }

    @Test fun memberSheetFollowsInterruptionAndDeparture() {
        val entry = call.members[1].person.entry
        var stage by mutableStateOf(call.withMemberVolume(entry, 1.4f))
        compose.runOnIdle { scene = { RoomScreen(activity, inRoom, stage, it, false, {}, {}) } }
        tap("阿青")
        assertGain("140%")
        compose.runOnIdle { stage = stage.copy(held = true, speaking = emptySet(), reception = null) }
        compose.onNodeWithText(label(R.string.local_voice)).assertIsDisplayed()
        compose.onAllNodesWithText(label(R.string.held_call)).onLast().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.call_diagnostics)).assertDoesNotExist()
        capture("599-member-held")
        compose.runOnIdle {
            stage = stage.copy(held = false, volumes = emptyMap(), lastAudibleVolumes = emptyMap(),
                members = stage.members.filterNot { it.person.entry == entry })
        }
        compose.onNodeWithText(label(R.string.local_voice)).assertDoesNotExist()
        compose.onNodeWithText("阿青").assertDoesNotExist()
        capture("600-member-departed")
    }

    @Test fun outgoingMessageAndHistory() {
        val chat = call.copy(files = FilePanel())
        room("453-control-character", chat.copy(chat = ChatState(draft = "试音\u0001片段")), true)
        compose.onNodeWithContentDescription(label(R.string.send)).assertIsNotEnabled()
        val outgoing = chat.chat.messages.first { it.own && it.attachment == null }.copy(delivery = Delivery.Sending)
        room("454-sending-text", chat.copy(chat = ChatState(listOf(outgoing), pending = true)), true)
        val message = chat.chat.messages.first()
        val messages = List(26) { i -> message.copy(id = "history-$i", text = "第 ${i + 1} 首 · 潮汐") }
        compose.runOnIdle { scene = { RoomScreen(activity, active, chat.copy(chat = ChatState(messages)), it, true, {}, {}) } }
        compose.onAllNodes(hasScrollToIndexAction()).onFirst().performScrollToIndex(12)
        capture("455-scroll-latest")
        tap(R.string.latest)
        compose.onNodeWithText(messages.last().text).assertIsDisplayed()
    }

    @Test fun keyReports() {
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val first = Rotation(1, "initial_connection", wall - 49000, wall - 49000, 180000, now + 131000, 3,
            null, null, 3, false, 0, 0, now, deadline())
        val next = first.copy(number = 2, reason = "recovery", switched = wall - 48000)
        val add = next.copy(candidate = "ee".repeat(32), kind = RoundKind.add, count = 4, ready = 1)
        val rotate = next.copy(candidate = "ef".repeat(32), kind = RoundKind.rotate, ready = 3)
        fun info(name: String, sample: Rotation, mode: ScheduleMode = ScheduleMode.Confirmed) = show(name) {
            CallInformation(call.copy(keys = KeySchedule(sample, mode))) {}
        }
        info("456-first-key", first)
        info("456-members-changed", first.copy(reason = "members_changed"))
        info("457-recovery-key", next)
        info("458-key-add", add)
        info("458-key-preparing", rotate.copy(reason = "scheduled_rotation", ready = 2))
        info("459-key-ready", rotate)
        info("460-key-confirming", rotate.copy(target = now, verifying = true, accepted = 1))
        info("461-key-complete", rotate.copy(target = now, verifying = true, accepted = 3))
        info("462-updating-reports", rotate, ScheduleMode.UpdatingReports)
        room("463-mic-after-rotation", call.copy(keys = KeySchedule(rotate, ScheduleMode.Previous), audience = null,
            micRequested = true, phase = CallPhase.Securing, speaking = emptySet()))
    }

    @Test fun loggingActions() {
        // Use a private test log. Never enable, export, or clear the application log.
        val name = "visual-log-${java.util.UUID.randomUUID()}"
        val directory = File(activity.noBackupFilesDir, name)
        val log = ClientLog(ChirpLogStore(directory), activity.getSharedPreferences(name, 0), emptySet())
        try {
            compose.runOnIdle { scene = { LogSettings(activity, log) {} } }
            tap(R.string.export_logs)
            fun result(id: Int, file: String) {
                compose.waitUntil(5000) { compose.onAllNodesWithText(label(id)).fetchSemanticsNodes().isNotEmpty() }
                capture(file)
            }
            result(R.string.logs_empty, "464-empty-logs")
            tap(R.string.log_recording)
            compose.waitUntil(5000) { log.enabled.value }
            capture("465-recording")
            tap(R.string.log_recording)
            compose.waitUntil(5000) { !log.enabled.value }
            tap(R.string.clear_logs)
            compose.onNode(hasText(label(R.string.clear_logs)) and hasClickAction() and hasAnyAncestor(isDialog())).performClick()
            result(R.string.logs_cleared, "466-logs-cleared")
        } finally {
            compose.runOnIdle { scene = {} }
            kotlinx.coroutines.runBlocking { log.clear() }
            log.close()
            check(!directory.exists() || directory.delete())
            activity.deleteSharedPreferences(name)
        }
    }

    @Test fun selectingBackupFiles() {
        // Return a synthetic SAF result. No provider, account or on-disk key is opened.
        val source = TestDocumentPicker { contract ->
            check(contract is ActivityResultContracts.OpenDocument)
            Uri.parse("content://example.org/Chirp.chirpkey")
        }
        val draft = SetupState(me, application, keyFile = keyFile, passwordFile = passFile, checked = false,
            needsManualReadBack = true)
        fun open(register: Boolean) = compose.runOnIdle {
            scene = { model ->
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides source) {
                    Setup(activity, register, connected.copy(setup = if (register) draft else null), model) {}
                }
            }
        }
        open(false)
        tap(R.string.choose_file)
        compose.onNodeWithText(label(R.string.choose_again)).assertIsDisplayed()
        capture("472-file-selected")
        input(R.string.backup_password, "chirp visual example")
        compose.onNode(hasText(label(R.string.backup_password)) and hasSetTextAction()).performImeAction()
        scroll(R.string.read_recovery).assertIsEnabled().assertIsDisplayed()
        capture("473-read-recovery")
        open(true)
        tap(R.string.choose_file)
        tap(R.string.enter_saved_password_instead)
        input(R.string.backup_password, "ABCDEFGHJKLMNPQRSTUV")
        scroll(R.string.check_file).assertIsEnabled().assertIsDisplayed()
        capture("474-read-again")
        compose.runOnIdle { scene = connectedSetup(true, SetupState(me, application)) }
        back()
        capture("475-discard-unsaved")
        val correction = slot.copy(application = application.copy(correcting = true))
        val state = pending.copy(receipts = emptyMap(), accounts = listOf(AccountChoice(me.account, null, correction)))
        compose.runOnIdle { scene = { ChirpApp(activity, state, CallState(), it) } }
        input(R.string.nickname, "海".repeat(81))
        compose.onNode(hasText(label(R.string.nickname)) and hasSetTextAction()).performImeAction()
        scroll(R.string.confirm_nickname).assertIsNotEnabled().assertIsDisplayed()
        capture("476-invalid-correction")
    }

    @Test fun maintenanceAndDescriptionChanges() {
        val planned = Maintenance(4, true, nowSeconds() - 60, nowSeconds() + 180)
        val current = admin.copy(adminData = adminData.copy(maintenance = planned),
            signed = admin.signed!!.copy(lobby = lobby.copy(maintenance = planned)))
        manage(AdminPage.Site, current)
        focusField(R.string.duration_minutes)
        input(R.string.duration_minutes, "0")
        aboveKeyboard(R.string.maintenance_end)
        compose.onNodeWithText(label(R.string.maintenance_end)).assertIsEnabled()
        compose.onNodeWithText(label(R.string.maintenance_update)).assertIsNotEnabled()
        capture("477-invalid-update")
        val intent = Administration.Intent(AdminAction.Window(planned.revision, 60), byteArrayOf(), "ce".repeat(32), deadline())
        home("478-update-duration", current.copy(intent = intent))
        compose.onNodeWithText(label(R.string.maintenance_update_effect)).assertIsDisplayed()
        manage(AdminPage.Site, current.copy(adminData = adminData))
        compose.onNodeWithText(label(R.string.maintenance_start)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.refresh_required)).assertIsDisplayed()
        capture("479-refresh-plans")
        val edits = mapOf("" to RoomDraft(name = "乐".repeat(81)), studio.id to RoomDraft(description = ""))
        manage(AdminPage.Rooms, admin.copy(roomDrafts = edits))
        scroll(R.string.create_room).assertIsNotEnabled()
        capture("480-long-room-title")
        tap(studio.name)
        scroll(R.string.save_description).assertIsEnabled()
        capture("481-reset-description")
        val clear = AdminAction.Room(studio, AdminAction.Room.Operation.Describe, "")
        home("482-clear-description", admin.copy(intent = Administration.Intent(clear, byteArrayOf(), "ce".repeat(32), deadline())))
        compose.onNodeWithText(label(R.string.default_description)).assertIsDisplayed()
        manage(AdminPage.Rooms, admin.copy(roomDrafts = mapOf(studio.id to RoomDraft(description = "周".repeat(281)))))
        tap(studio.name)
        scroll(R.string.save_description).assertIsNotEnabled()
        capture("483-long-description")
    }

    @Test fun checkingPendingIdentities() {
        compose.runOnIdle { scene = { ChirpApp(activity, pending, CallState(), it) } }
        scroll(R.string.check_status).assertIsDisplayed()
        capture("484-check-register")
        val old = IdentitySlot(me.account, devices[1].id, devices[1].fingerprint, null, false, name = "小云")
        val recovery = slot.copy(application = application.copy(name = null))
        val recKey = checkNotNull(ReceiptKey.forSlot(site, recovery))
        val choice = AccountChoice(me.account, old, recovery)
        val both = pending.copy(receipts = mapOf(recKey to receipt.copy(kind = "recover", state = "approved")),
            accounts = listOf(choice))
        home("485-recovery-check", both)
        scroll(R.string.unlock_sign_in).performClick()
        compose.onNodeWithText(label(R.string.active_identity_notice)).assertIsDisplayed()
        capture("486-recovery-choice")
        tap(R.string.cancel)
        scroll(R.string.use_active).performClick()
        compose.onNodeWithText(label(R.string.active_identity_notice)).assertDoesNotExist()
        capture("487-original-login")
        val attempt = PairingAttempt(me.account, me.id)
        val unreadable = both.copy(attempt = attempt).withoutAccountIndex()
        home("488-index-failed", unreadable)
        compose.onNodeWithText(label(R.string.check_pairing)).assertDoesNotExist()
        show("489-pair-reread") { NewDevice(unreadable, it) {} }
        compose.onNodeWithText(label(R.string.reread_accounts)).assertIsDisplayed()
        val draft = SetupState(me, application, keyFile = keyFile, passwordFile = passFile, checked = true)
        show("490-setup-reread") { Setup(activity, true, unreadable.copy(setup = draft), it) {} }
        val promoted = recovery.copy(pending = false)
        home("491-identity-saved", both.copy(accounts = listOf(AccountChoice(me.account, promoted, null)), promoted = promoted))
        compose.onNodeWithText(label(R.string.sign_in_saved_identity)).assertIsDisplayed()
        val partial = active.copy(issuedUnavailable = true, devices = devices.take(2))
        compose.runOnIdle { scene = { ChirpApp(activity, partial, CallState(), it) } }
        tap(R.string.my_tab)
        capture("492-reminder-status")
        tap(R.string.my_devices)
        scroll(R.string.issued_unavailable)
        capture("493-reminders-missing")
        scroll(R.string.site_devices).performClick()
        scroll(R.string.this_device).assertIsDisplayed()
    }

    @Test fun interruptedPreferencesAndPreview() {
        val selected = AudioState(preset = AudioPreset.RNNoise)
        var current by mutableStateOf(call.interrupted())
        compose.runOnIdle {
            scene = { AudioSettingsForm(selected, current, {}) }
        }
        frameAction(R.string.audio_resume_call)
        capture("495-interrupted-resume")
        scroll(R.string.preset_webrtc).performClick()
        scroll(R.string.apply_preset).assertIsEnabled()
        capture("496-preset-held")
        compose.runOnIdle { current = call.copy(phase = CallPhase.Securing) }
        scroll(R.string.apply_preset).assertIsNotEnabled()
        capture("497-preset-securing")
        compose.runOnIdle {
            scene = { AudioSettingsForm(selected.copy(test = MicrophoneTestPhase.PreparingPlayback), CallState(), {}) }
        }
        scroll(R.string.microphone_cancel_playback).assertIsEnabled()
        capture("498-cancel-playback")
        compose.runOnIdle { scene = { AudioSettingsForm(selected, CallState(), {}) } }
        scroll(R.string.preset_webrtc).performClick()
        scroll(R.string.test_apply_first)
        capture("499-apply-before-test")
        room("500-unconfirmed-audio", call.copy(phase = CallPhase.Securing, micRequested = true, speaking = setOfNotNull(call.entryID)))
        compose.onAllNodesWithText(label(R.string.audio_unknown)).onFirst().assertExists()
    }

    @Test fun attachmentsWhenUpdatingKeys() {
        val change = awaiting.copy(phase = CallPhase.Securing, files = FilePanel(), chat = ChatState(draft = "录音整理好了"))
        room("509-rekey-chat", change, true)
        compose.onNodeWithContentDescription(label(R.string.attach)).assertIsEnabled().performClick()
        compose.onNodeWithText(label(R.string.pick_photos)).assertIsEnabled()
        capture("510-rekey-select")
        val original = checkNotNull(call.files.upload).info
        val selection = AttachmentSelection(java.util.UUID.randomUUID(), original.audience, original.sender)
        val track = SelectedDocument(Uri.parse("content://example.org/track"), "周末录音.wav", 4_321_000, "audio/wav")
        val review = change.copy(selecting = selection, selectedFiles = listOf(track.uri))
        val comparing = active.copy(comparison = Comparison("cb".repeat(32), ComparisonKind.Authorize, deadline()))
        fun file(name: String, value: CallState) = show(name) {
            FileReview(value, selection, Result.success(listOf(track)), comparing.canUseChat(value, obscured = false), {}, {})
        }
        file("511-rekey-review", review)
        compose.onNodeWithText(label(R.string.send)).assertIsNotEnabled()
        file("512-minimized-review", review.copy(phase = CallPhase.Connected))
        compose.onNodeWithText(label(R.string.send)).assertIsEnabled()
        val picture = original.copy(id = "55".repeat(16), name = "海浪.jpg", mime = "image/jpeg", sender = call.members[1].person.entry)
        val download = TransferState(picture, incomingScope, TransferPhase.Waiting, remote = FileState.completed)
        val paused = download.copy(info = picture.copy(id = "76".repeat(16), name = "曲谱.jpg"), phase = TransferPhase.Paused)
        val upload = TransferState(original, outgoingScope, TransferPhase.Retryable, cached = true)
        val panel = FilePanel(listOf(upload, paused, download).associateBy { it.info.id }, policy = AttachmentPolicy.Paused)
        show("513-rekey-queue") { TransferList(change.copy(files = panel), it.calls, {}, {}, {}) { _, _ -> } }
        for (id in listOf(R.string.resume_download, R.string.retry_upload, R.string.save_after_download, R.string.preview_after_download))
            compose.onNodeWithText(label(id)).assertIsEnabled()
    }

    @Test fun cameraPreparationAndFallback() {
        val purpose = label(R.string.scan_site)
        var failed by mutableStateOf(true)
        var ready by mutableStateOf(false)
        var granted by mutableStateOf(true)
        var imported = false
        var closed = false
        show("514-camera-retry") {
            PairingCameraDialog(purpose, { closed = true }, { imported = true }, failed, ready,
                if (granted) ({ failed = false }) else null) {}
        }
        tap(R.string.scan_camera_retry)
        compose.onNodeWithText(label(R.string.scan_camera_hint)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.camera_preparing)).assertIsDisplayed()
        capture("515-camera-loading")
        compose.runOnIdle { ready = true }
        compose.onNodeWithText(label(R.string.pair_camera_help)).assertIsDisplayed()
        compose.mainClock.advanceTimeBy(5_100)
        compose.onNodeWithText(label(R.string.scan_camera_adjust)).assertIsDisplayed()
        compose.runOnIdle { ready = false }
        compose.onNodeWithText(label(R.string.scan_camera_adjust)).assertDoesNotExist()
        compose.runOnIdle { granted = false; failed = true }
        compose.onNodeWithText(label(R.string.scan_camera_retry)).assertDoesNotExist()
        capture("516-camera-import")
        tap(R.string.pair_choose_image)
        compose.runOnIdle { check(imported) }
        tap(R.string.cancel)
        compose.runOnIdle { check(closed) }
    }

    @Test fun savingAndImportingPairingCodes() = fixtureFile(".png") { document, uri ->
        val payload = site.pairingCode(me.id.unhex(), me.fingerprint.unhex(48))
        var source = uri
        var fail = false
        val registry = TestDocumentPicker { contract ->
            if (fail) throw android.content.ActivityNotFoundException()
            if (contract is ActivityResultContracts.CreateDocument) uri else source
        }
        fun wait(id: Int) {
            compose.waitUntil(8_000) { compose.onAllNodesWithText(label(id)).fetchSemanticsNodes().isNotEmpty() }
            compose.onAllNodesWithText(label(id)).onLast().assertIsDisplayed()
        }
        fun screen(body: @Composable (MainViewModel) -> Unit) = compose.runOnIdle {
            scene = { model ->
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) { body(model) }
            }
        }
        val request = Comparison("ff".repeat(32), ComparisonKind.Request, deadline(), qr = payload)
        screen { ChirpApp(activity, connected.copy(comparison = request), CallState(), it) }
        wait(R.string.save_qr)
        tap(R.string.save_qr)
        wait(R.string.pair_qr_saved)
        capture("517-code-saved")
        val png = checkNotNull(BitmapFactory.decodeFile(document.path))
        val pixels = IntArray(png.width * png.height)
        try {
            png.getPixels(pixels, 0, png.width, 0, 0, png.width, png.height)
            check(payload == readPixels(pixels, png.width, png.height))
        } finally {
            pixels.fill(0)
            png.recycle()
        }
        fail = true
        tap(R.string.save_qr)
        wait(R.string.qr_save_failed)
        compose.onNodeWithText(label(R.string.pair_qr_saved)).assertDoesNotExist()
        capture("518-save-qr-failed")
        fail = false
        val seen = java.util.concurrent.CopyOnWriteArrayList<String>()
        screen {
            SettingsPage(label(R.string.authorize_device)) {
                ScanButtons(activity, label(R.string.scan_device), true, { seen.add(it) })
            }
        }
        fun choose(button: Int = R.string.choose_photo_file) {
            tap(R.string.pair_choose_image)
            tap(button)
        }
        choose()
        compose.waitUntil(5_000) { seen.size == 1 }
        compose.runOnIdle { check(seen.single() == payload) }
        choose(R.string.pick_photo)
        compose.waitUntil(5_000) { seen.size == 2 }
        document.writeBytes(byteArrayOf(11, 2, 4, 42))
        choose()
        wait(R.string.qr_image_invalid)
        capture("519-not-a-code")
        java.io.RandomAccessFile(document, "rw").use { it.setLength(8 * 1024 * 1024L + 1) }
        choose()
        wait(R.string.qr_image_too_large)
        capture("520-code-image-too-large")
        source = Uri.parse("content://example.test/nonexistent")
        choose()
        wait(R.string.qr_image_unavailable)
        capture("521-read-code-failed")
        compose.runOnIdle { check(seen == listOf(payload, payload)) }
    }

    @Test fun logExportPickerResults() = fixtureFile(".chirplog") { file, uri ->
        val name = "review-logs-${java.util.UUID.randomUUID()}"
        val directory = File(activity.noBackupFilesDir, name)
        val log = ClientLog(ChirpLogStore(directory), activity.getSharedPreferences(name, 0), emptySet())
        var fail = true
        val registry = TestDocumentPicker { contract ->
            check(contract is ActivityResultContracts.CreateDocument)
            if (fail) throw android.content.ActivityNotFoundException()
            uri
        }
        try {
            log.start()
            log.setEnabled(true)
            compose.runOnIdle {
                scene = {
                    CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) { LogSettings(activity, log) {} }
                }
            }
            fun export(expected: Int, id: String) {
                tap(R.string.export_logs)
                compose.waitUntil(5000) { compose.onAllNodesWithText(label(expected)).fetchSemanticsNodes().isNotEmpty() }
                capture(id)
            }
            export(R.string.logs_export_failed, "522-log-picker-missing")
            fail = false
            export(R.string.logs_exported, "523-log-saved")
            check(file.length() > 0)
        } finally {
            compose.runOnIdle { scene = {} }
            kotlinx.coroutines.runBlocking { log.clear() }
            log.close()
            check(!directory.exists() || directory.delete())
            activity.deleteSharedPreferences(name)
        }
    }

    @Test fun localNetworkBeforeGrant() {
        // The runner selects this state on an isolated API 37 emulator before granting local access.
        if (Build.VERSION.SDK_INT < 37 || activity.hasLocalAccess()) return
        compose.runOnIdle { scene = { LocalPreferences(activity, connected, it, {}, {}) } }
        scroll(R.string.lan_explain).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.local_network)).assertIsEnabled()
        capture("525-local-network-optional")
    }

    @Test fun deviceRestrictionsAndProfileValidation() {
        val compare = Comparison("b1".repeat(32), ComparisonKind.Authorize, deadline())
        val value = active.copy(comparison = compare, devices = devices.take(2))
        home("526-check-device-in-room", value, awaiting)
        tap(R.string.minimize_verification)
        tap(R.string.my_tab)
        scroll(R.string.my_devices).performClick()
        compose.onNodeWithText(label(R.string.device_verification_pending)).assertIsDisplayed()
        capture("527-device-check-first")
        scroll(R.string.site_devices).performClick()
        compose.onAllNodesWithText(label(R.string.details)).onLast().performScrollTo().performClick()
        frameAction(R.string.revoke).assertIsNotEnabled()
        capture("528-revoke-later")
        show("529-profile-empty") { EditProfile(activity, active.copy(profileDraft = ProfileDraft(name = "")), it) {} }
        home("530-admin-keep-device", admin.copy(failure = ClientFailure("CLIENT_ADMIN_BAN_DENIED")))
    }

    @Test fun recoveringFromLocalNetworkDenial() {
        if (Build.VERSION.SDK_INT < 37) return
        val host = compose.runOnIdle { RationaleHost() }
        var attempts = 0
        val registry = DeniedPermission { attempts++ }
        val local = ready.copy(proposed = site.copy(origin = "https://voice.local"))
        fun tryOnce(button: Int) {
            tap(button)
            tap(R.string.continue_label)
            compose.onNodeWithText(label(R.string.permission_settings)).assertDoesNotExist()
        }
        compose.runOnIdle {
            scene = { model ->
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                    SettingsPage(label(R.string.connect_title)) { Connect(host, local, model) }
                }
            }
        }
        tryOnce(R.string.connect)
        compose.onNodeWithText(label(R.string.lan_connection_denied)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.connect)).assertIsEnabled()
        capture("531-connect-lan-denied")
        compose.runOnIdle {
            scene = {
                CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                    SettingsPage(label(R.string.settings)) {
                        SettingsGroup(label(R.string.settings_general_login)) { LocalNetworkRow(host) }
                    }
                }
            }
        }
        tryOnce(R.string.local_network)
        compose.onNodeWithText(label(R.string.lan_retry)).assertIsDisplayed()
        capture("532-lan-retry")
        tap(R.string.local_network)
        tap(R.string.cancel)
        compose.runOnIdle { check(attempts == 2) }
    }

    @Test fun audioAndUploadLabelsDescribePendingOperations() {
        val audio = AudioState()
        val preset = label(audio.preset.label())
        val pending = call.copy(micOn = false, micRequested = true, micChanging = true)
        fun settings(sample: CallState, expected: Int, title: String) {
            compose.runOnIdle { scene = { AudioSettingsForm(audio, sample, {}) } }
            compose.onNodeWithText(activity.getString(expected, preset)).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(activity.getString(R.string.preset_selected_muted, preset)).assertDoesNotExist()
            capture(title)
        }
        settings(pending, R.string.preset_applying, "533-preset-opening")
        settings(pending.copy(phase = CallPhase.Securing), R.string.preset_pending_audio, "534-preset-pending")
        val item = checkNotNull(call.files.upload).copy(phase = TransferPhase.Retryable)
        val sample = call.copy(files = FilePanel(mapOf(item.info.id to item)))
        compose.runOnIdle { scene = { TransferList(sample, it.calls, {}, {}, {}) { _, _ -> } } }
        tap(R.string.stop_upload)
        compose.onNodeWithText(label(R.string.back)).assertIsDisplayed()
        capture("535-return-to-upload")
        tap(R.string.back)
        compose.onNodeWithText(label(R.string.cancel_upload_effect)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.retry_upload)).assertIsEnabled()
        capture("536-retry-interrupted-upload")
    }

    @Test fun joinCancellationPasswordRetryAndWaitingExit() {
        var session by mutableStateOf(active)
        var stage by mutableStateOf(CallState())
        compose.runOnIdle { scene = { ChirpApp(activity, session, stage, it) } }
        tap(studio.name)
        input(R.string.room_password, "demo-room")
        icon(R.string.password_show)
        val attempt = active.copy(busy = Operation.Joining, ticket = OperationTicket(studio))
        compose.runOnIdle { session = attempt }
        capture("537-reserving")
        compose.runOnIdle { session = attempt.copy(cancellingJoin = true) }
        compose.onNodeWithText(label(R.string.cancelling_join)).assertIsDisplayed()
        compose.onNode(hasText(label(R.string.cancel)) and hasClickAction()).assertDoesNotExist()
        capture("538-cancelling")
        compose.runOnIdle { session = attempt.copy(busy = null, failure = ClientFailure("CLIENT_ROOM_ENTRY_DENIED")) }
        compose.onNodeWithText(label(R.string.attention)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.password_show)).assertIsDisplayed()
        scroll(R.string.join_room)
        capture("539-retry-password")
        compose.runOnIdle { session = active }
        input(R.string.room_password, "fixed-password")
        capture("540-edited-password")
        val applying = CallState(studio, CallPhase.Joining, applicant.entry)
        compose.runOnIdle { session = active.copy(openedEntry = applying.entryID); stage = applying }
        compose.onNodeWithContentDescription(label(R.string.key_details)).assertIsDisplayed()
        compose.runOnIdle { session = active; stage = applying.leaving() }
        capture("541-withdrawing")
        compose.runOnIdle { stage = CallState(leftRoom = applying.leaving().leftRoom) }
        compose.onNodeWithText(label(R.string.join_room)).assertIsNotEnabled()
        capture("542-restored-preview")
        compose.runOnIdle { stage = call; session = inRoom.copy(openedEntry = call.entryID) }
        icon(R.string.key_details)
        capture("543-in-call-encryption")
        compose.runOnIdle { session = active; stage = CallState() }
        compose.onNodeWithText(label(R.string.audio_presets)).assertDoesNotExist()
        compose.onNodeWithText(lobbyRoom.name).assertExists()
        capture("544-after-call")
    }

    @Test fun releaseFeedbackAndBackgroundAudio() {
        val scenario = inRoom.copy(openedEntry = call.entryID)
        var session by mutableStateOf(scenario)
        var stage by mutableStateOf(call)
        compose.runOnIdle { scene = { ChirpApp(activity, session, stage, it) } }
        compose.onNodeWithContentDescription(label(R.string.key_details)).assertIsDisplayed()
        compose.runOnIdle { session = inRoom; stage = call.leaving() }
        compose.onNodeWithContentDescription(label(R.string.key_details)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.audio_settings)).assertDoesNotExist()
        capture("545-leave-progress")
        tap(R.string.return_to_directory)
        compose.onAllNodesWithText(label(R.string.leaving_room)).assertCountEquals(2)
        capture("546-leave-in-background")
        compose.runOnIdle { session = active; stage = CallState(failure = ClientFailure("ROOM_RELEASE_UNKNOWN")) }
        capture("547-no-release-receipt")
        compose.runOnIdle { stage = CallState(failure = ClientFailure("LEAVE_FAILED")) }
        capture("548-switch-stopped")
        compose.runOnIdle { stage = CallState(failure = ClientFailure("RESERVATION_RELEASE_UNKNOWN")) }
        capture("549-reservation-uncertain")
        compose.runOnIdle { stage = call; session = inRoom }
        tap(R.string.my_tab)
        scroll(R.string.audio_settings).performClick()
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertIsDisplayed()
        compose.runOnIdle { stage = CallState(); session = active }
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertDoesNotExist()
        scroll(R.string.local_test).assertIsDisplayed()
        capture("550-after-audio-account")
    }

    @Test fun beforeVoiceAndDuringWithdrawal() {
        val connecting = CallState(call.room, CallPhase.Securing, call.entryID, admitted = true, connectingMedia = true)
        var stage by mutableStateOf(connecting)
        compose.runOnIdle { scene = { ChirpApp(activity, inRoom, stage, it) } }
        compose.onNodeWithText(label(R.string.connecting_media)).assertIsDisplayed()
        capture("551-admitted-strip")
        tap(studio.name)
        compose.onNodeWithText(label(R.string.connecting_media)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.switch_wait_for_audio)).assertIsDisplayed()
        capture("552-connecting-from-detail")
        compose.runOnIdle { stage = call }
        input(R.string.room_password, "valid password")
        compose.onNodeWithText(label(R.string.join_room)).assertIsEnabled()
        compose.runOnIdle { stage = call.leaving() }
        compose.onNodeWithText(label(R.string.finish_request_first)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.switch_wait_for_release)).assertIsDisplayed()
        capture("553-old-place-leaving")
        compose.runOnIdle { stage = CallState() }
        compose.onNodeWithText(label(R.string.join_room)).assertIsNotEnabled()
        capture("554-destination-after-leave")
        compose.runOnIdle { stage = connecting }
        tap(R.string.my_tab)
        scroll(R.string.audio_settings).performClick()
        scroll(R.string.audio_output).performClick()
        scroll(R.string.output_pending_detail)
        capture("555-awaiting-endpoints")
        compose.runOnIdle { stage = connecting.leaving() }
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertDoesNotExist()
        scroll(R.string.audio_settings).assertIsNotEnabled()
        capture("556-audio-closing")
        room("557-accepted-before-voice", connecting.leaving())
    }

    @Test fun openingAndCompletionMessages() {
        show("558-opening") { ResumeContent(false, true, false) {} }
        show("559-opening-saved-site") { ResumeContent(true, true, true) {} }
        show("560-restoring-without-action") { ResumeContent(true, false, false) {} }
        home("561-device-saved", saved.copy(notice = Success.Paired))
        home("562-signed-out", saved.copy(notice = Success.SignedOut))
        home("563-local-accounts-cleared", ready.copy(notice = Success.Cleared))
        home("564-room-file-saved", inRoom.copy(openedEntry = call.entryID, notice = Success.Exported), call)
        var session by mutableStateOf(active.copy(devices = devices.take(2)))
        compose.runOnIdle { scene = { ChirpApp(activity, session, CallState(), it) } }
        tap(R.string.my_tab)
        scroll(R.string.my_devices).performClick()
        compose.runOnIdle { session = session.copy(notice = Success.Issued) }
        compose.onNodeWithText(label(R.string.device_issued)).assertIsDisplayed()
        capture("565-device-issued")
        compose.runOnIdle { session = session.copy(devices = listOf(devices[0], devices[1].copy(revoked = true)),
            notice = Success.Revoked) }
        compose.onNodeWithText(label(R.string.revoked_done)).assertIsDisplayed()
        capture("566-device-revoked")
        compose.runOnIdle { session = active; scene = { ChirpApp(activity, session, CallState(), it) } }
        tap(R.string.my_tab)
        scroll(R.string.storage_cache).performClick()
        compose.runOnIdle { session = active.copy(notice = Success.FilesCleared) }
        compose.onNodeWithText(label(R.string.cache_cleared)).assertIsDisplayed()
        capture("567-files-cleared")
        compose.runOnIdle { session = admin; scene = { ChirpApp(activity, session, CallState(), it) } }
        tap(R.string.admin_tab)
        compose.runOnIdle { session = admin.copy(notice = Success.Submitted) }
        compose.onNodeWithText(label(R.string.admin_done)).assertIsDisplayed()
        capture("568-admin-submitted")
    }

    @Test fun wallpaperColorsKeepTheGullAndTheActiveScreen() {
        val settings = (activity.application as ChirpApplication).settings
        val previous = runBlocking { settings.dynamicColorFlow.first() }
        val routes = builtInOutputs()
        var session by mutableStateOf(active)
        var stage by mutableStateOf(CallState())
        lateinit var actual: MainViewModel
        compose.runOnIdle {
            scene = { model ->
                val observed by model.state.collectAsState()
                SideEffect { actual = model }
                ChirpTheme(darkTheme = theme == "dark", dynamicColor = observed.dynamicColor) {
                    ChirpApp(activity, session.copy(dynamicColor = observed.dynamicColor), stage, model)
                }
            }
        }
        compose.waitForIdle()
        fun waitForColor(enabled: Boolean) {
            compose.waitUntil(5_000) { actual.state.value.dynamicColor == enabled }
            val control = scroll(R.string.dynamic_color).assertIsDisplayed()
            if (enabled) control.assertIsOn() else control.assertIsOff()
        }
        try {
            tap(R.string.my_tab)
            waitForColor(previous)
            if (previous) {
                tap(R.string.dynamic_color)
                waitForColor(false)
            }
            val palette = scroll(R.string.dynamic_color)
            val row = palette.fetchSemanticsNode().boundsInWindow
            val language = scroll(R.string.language).fetchSemanticsNode().boundsInWindow
            check(row.left == language.left && row.right == language.right)
            // The leading palette icon must be part of the same switch.
            scroll(R.string.dynamic_color).performTouchInput { click(androidx.compose.ui.geometry.Offset(36.dp.toPx(), centerY)) }
            waitForColor(true)
            capture("569-wallpaper-settings")
            compose.runOnIdle { session = ready }
            capture("570-wallpaper-welcome")
            compose.runOnIdle { session = active }
            capture("571-wallpaper-rooms")
            tap(studio.name)
            capture("572-wallpaper-preview")
            compose.runOnIdle {
                stage = call.copy(endpoints = routes, endpoint = routes.first())
                session = inRoom.copy(openedEntry = call.entryID)
            }
            compose.onNodeWithContentDescription(label(R.string.audio_use_speaker)).assertIsEnabled()
            capture("573-wallpaper-call")
            icon(R.string.key_details)
            capture("574-wallpaper-keys")
        } finally {
            runBlocking { settings.saveDynamicColor(previous) }
        }
    }

    @Test fun keyboardKeepsRoomReturnAndPendingChecksInReach() {
        val mic = call.copy(micOn = true, micRequested = true)
        fun checkReturn() {
            aboveKeyboard(R.string.back_to_room)
            compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.unmute)).assertDoesNotExist()
        }
        compose.runOnIdle {
            val draft = inRoom.copy(profileDraft = ProfileDraft(name = "晚风"))
            scene = { ChirpApp(activity, draft, mic, it) }
        }
        tap(R.string.my_tab)
        tap(R.string.edit_profile)
        focusField(R.string.nickname)
        aboveKeyboard(R.string.save)
        checkReturn()
        capture("607-live-profile-keyboard")

        compose.runOnIdle { scene = { ChirpApp(activity, inRoom, mic, it) } }
        tap(studio.name)
        focusField(R.string.room_password)
        input(R.string.room_password, "demo-room")
        aboveKeyboard(R.string.join_room)
        compose.onNode(hasText(studio.name) and !hasAnyAncestor(hasScrollAction())).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.join_room)).assert(hasStateDescription(studio.name))
        checkReturn()
        capture("608-live-switch-keyboard")

        var current by mutableStateOf(mic)
        compose.runOnIdle { scene = { ChirpApp(activity, inRoom, current, it) } }
        tap(R.string.friends_tab)
        tap("阿青")
        tap(R.string.edit_note)
        focusField(R.string.private_label)
        checkReturn()
        capture("609-live-friend-keyboard")
        compose.runOnIdle { current = mic.copy(micOn = false) }
        checkReturn()
        capture("610-starting-friend-keyboard")

        val request = Comparison("ca".repeat(32), ComparisonKind.Authorize, deadline())
        compose.runOnIdle { scene = { ChirpApp(activity, active.copy(comparison = request), CallState(), it) } }
        tap(R.string.minimize_verification)
        tap(studio.name)
        focusField(R.string.room_password)
        aboveKeyboard(R.string.verification_pending)
        capture("611-check-room-keyboard")
    }

    @Test fun composingDuringAnUploadAndVerificationLeavesRoomForTheLatestMessage() {
        val session = Comparison("c7".repeat(32), ComparisonKind.Authorize, deadline())
        val draft = "前奏留两拍\n从海浪声开始\n第二遍加入和声\n再听一遍尾奏\n周末见！"
        val live = awaiting.copy(micOn = true, micRequested = true,
            chat = call.chat.copy(draft = draft, draftFor = call.audience))
        var state by mutableStateOf(inRoom.copy(comparison = session))
        var current by mutableStateOf(live)
        compose.runOnIdle { scene = { ChirpApp(activity, state, current, it) } }
        tap(R.string.minimize_verification)
        tap(R.string.back_to_room)
        icon(R.string.room_chat)
        compose.onNode(hasSetTextAction()).performClick()
        fun checkChat(name: String, ready: Boolean = true) {
            aboveKeyboard(label(R.string.send), hasContentDescription(label(R.string.send)))
            compose.onNode(hasSetTextAction()).assertIsFocused().assertTextContains(draft)
            compose.onNodeWithContentDescription(label(R.string.leave_action)).assertDoesNotExist()
            compose.onNodeWithContentDescription(label(R.string.send)).apply {
                if (ready) assertIsEnabled() else assertIsNotEnabled()
            }
            capture(name)
            val last = compose.onNodeWithText(live.chat.messages.last().text).assertIsDisplayed().fetchSemanticsNode()
            check(last.boundsInWindow.height >= last.size.height - 1) { "Last message clipped in $name" }
        }
        aboveKeyboard(R.string.verification_pending)
        checkChat("612-compose-during-verification")
        compose.runOnIdle {
            current = live.copy(files = live.files.copy(policy = AttachmentPolicy.Paused))
        }
        compose.onNodeWithText(label(R.string.file_paused_audio)).assertIsDisplayed()
        checkChat("613-compose-paused-upload")
        compose.runOnIdle {
            state = inRoom.copy(notice = Success.Forgotten)
            current = live
        }
        compose.onNodeWithText(label(R.string.forgotten_devices)).assertIsDisplayed()
        checkChat("614-compose-check-finished")
        compose.runOnIdle {
            state = inRoom
            current = live.copy(waiting = emptyList(),
                phase = CallPhase.Securing, audience = null)
        }
        checkChat("615-compose-key-rotation", ready = false)
    }

    @Test fun keyboardLeavesTheCurrentFormActionVisible() {
        compose.runOnIdle { scene = { ChirpApp(activity, ready.copy(siteInput = ""), CallState(), it) } }
        focusField(R.string.connection_code)
        aboveKeyboard(R.string.check_site)
        capture("575-keyboard-connection")

        compose.runOnIdle { scene = { EditProfile(activity, active.copy(profileDraft = ProfileDraft(name = "新昵称")), it) {} } }
        focusField(R.string.nickname)
        aboveKeyboard(R.string.save)
        capture("576-keyboard-profile")

        val draft = RoomDraft(name = "新房间名称", description = "海边的声音。".repeat(24))
        manage(AdminPage.Rooms, admin.copy(roomDrafts = mapOf(studio.id to draft)))
        tap(studio.name)
        focusField(R.string.room_name)
        aboveKeyboard(R.string.rename_room)
        capture("578-keyboard-rename")
        focusField(R.string.room_description)
        aboveKeyboard(R.string.save_description)
        capture("579-keyboard-description")
    }

    @Test fun an15SettingsAudioAdminAndLicenses() {
        val minTouchPx = with(compose.density) { 48.dp.toPx() } - 1f
        // 1. Account hero actions & grouped settings
        compose.runOnIdle { scene = { ChirpApp(activity, admin, CallState(), it) } }
        tap(R.string.my_tab)
        val editBtn = compose.onNode(hasText(label(R.string.edit_profile)) and hasClickAction()).assertIsDisplayed()
        val authBtn = compose.onNode(hasText(label(R.string.authorize_device)) and hasClickAction()).assertIsDisplayed()
        check(editBtn.fetchSemanticsNode().size.height >= minTouchPx) { "Edit profile button < 48 dp" }
        check(authBtn.fetchSemanticsNode().size.height >= minTouchPx) { "Authorize device button < 48 dp" }
        compose.onNode(hasText(label(R.string.account_admin_badge)) and !hasClickAction()).assertIsDisplayed()
        capture("632-account-hero-actions")

        // 2. Theme picker dialog & grouped preference headings
        scroll(R.string.settings_general_login).assertIsDisplayed()
        scroll(R.string.theme).performClick()
        compose.onNode(hasText(label(R.string.theme_system)) and isSelectable()).assertIsDisplayed()
        compose.onNode(hasText(label(R.string.theme_light)) and isSelectable()).assertIsDisplayed()
        compose.onNode(hasText(label(R.string.theme_dark)) and isSelectable()).assertIsDisplayed()
        capture("633-theme-picker")
        tap(R.string.cancel)
        scroll(R.string.settings_support).assertIsDisplayed()
        scroll(R.string.open_source_licenses).performClick()

        // 3. Third-party licenses viewer loads every bundled notice from APK assets
        for ((index, pair) in listOf(
            R.string.license_rust to "ChirpMLS",
            R.string.license_livekit to "Apache License",
            R.string.license_rnnoise to "Jean-Marc Valin",
            R.string.license_android to "Chirp for Android",
        ).withIndex()) {
            tap(pair.first)
            compose.waitUntil("Load license ${pair.second}", 5_000) {
                compose.onAllNodesWithText(pair.second, substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            capture("${634 + index}-licenses-${index}")
        }

        // 4. Device defaults, local test, room alerts and processing.
        val audio = AudioState(
            inputs = listOf(AudioDevice(1, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_MIC)),
            outputs = listOf(AudioDevice(2, "Pixel 7", AudioDeviceInfo.TYPE_BUILTIN_SPEAKER)),
            output = 2,
        )
        show("638-audio-devices") { AudioSettingsForm(audio, CallState(), {}) }
        compose.onNodeWithText(label(R.string.audio_default)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.audio_speaker)).assertIsDisplayed()
        scroll(R.string.microphone_test_start).assertIsEnabled()

        val activeCall = call.copy(micOn = true, micRequested = true)
        compose.runOnIdle { scene = { AudioSettingsForm(audio, activeCall, {}) } }
        scroll(R.string.audio_section_playback).assertIsDisplayed()
        scroll(R.string.membership_sounds).assertIsDisplayed()
        capture("639-room-alerts")
        scroll(R.string.audio_section_processing).assertIsDisplayed()
        scroll(R.string.audio_presets).assertIsDisplayed()
        scroll(R.string.preset_echo).assertIsDisplayed()
        capture("640-audio-processing-chain")

        // 5. Admin search (Requests & Rooms), duplicate room IDs, default room non-deletable & Site certificate card
        manage(AdminPage.Requests)
        input(R.string.search_admin_requests, "小云")
        compose.onNode(hasText("小云") and !hasSetTextAction()).assertIsDisplayed()
        capture("641-admin-requests-search")

        val twinA = studio.copy(id = "studio-east", name = "合奏室")
        val twinB = studio.copy(id = "studio-west", name = "合奏室")
        val twinAdmin = admin.copy(
            adminData = adminData.copy(rooms = listOf(lobbyRoom, twinA, twinB)),
            signed = admin.signed!!.copy(
                certificateExpiry = nowSeconds() + 90 * 86_400L,
                lobby = lobby.copy(rooms = listOf(lobbyRoom, twinA, twinB)),
            ),
        )
        manage(AdminPage.Rooms, twinAdmin)
        input(R.string.search_admin_rooms, "studio-west")
        compose.onNode(hasText("studio-west", substring = true) and !hasSetTextAction()).assertIsDisplayed()
        compose.onNode(hasText("studio-east", substring = true) and !hasSetTextAction()).assertDoesNotExist()
        capture("642-admin-duplicate-rooms")

        manage(AdminPage.Site, twinAdmin)
        scroll(R.string.admin_certificate).assertIsDisplayed()
        scroll(R.string.admin_certificate_operator).assertIsDisplayed()
        capture("643-admin-site-certificate")
    }
}
