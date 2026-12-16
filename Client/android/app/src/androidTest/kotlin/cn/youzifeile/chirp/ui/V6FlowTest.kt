package cn.youzifeile.chirp.ui

import android.app.Activity
import android.app.Instrumentation
import android.content.Intent
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.input.rememberTextFieldState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.dp
import androidx.lifecycle.viewmodel.compose.viewModel
import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.BuildConfig
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test

/** Real screens with synthetic state. No servers, stored identities or microphone access required. */
class V6FlowTest {
    @get:Rule val compose = createAndroidComposeRule<ComponentActivity>()
    private val me = DeviceRef("01".repeat(32), "02".repeat(2592), "03".repeat(32), "04".repeat(48))
    private val peer = DeviceRef("05".repeat(32), "06".repeat(2592), "07".repeat(32), "08".repeat(48))
    private val profile = Profile(me.account, "Nimbus", 1, null)
    private val room = LobbyRoom("studio", "Studio", "Design review", true, false, emptyList(), 0, false)
    private val user = SignedIn(me, false, Lobby(profile, listOf(room), emptyList(), Maintenance.Off),
        mapOf(me.account to profile), mapOf(me.id to me, peer.id to peer), FriendList(), null)
    private val state = MainState(busy = null, signed = user, clock = ClockReading(ClockStatus.Ready))

    private fun display(screen: @Composable (ComponentActivity, MainViewModel) -> Unit) {
        val activity = compose.activity
        val app = activity.application as ChirpApplication
        compose.setContent {
            val model = viewModel { MainViewModel(app) }
            ChirpTheme { screen(activity, model) }
        }
    }
    private fun label(id: Int) = compose.activity.getString(id)
    private fun button(id: Int) = compose.onNode(hasText(label(id)) and hasClickAction())

    @OptIn(ExperimentalTestApi::class)
    @Test fun aboutChirpOpensTheSameProjectInBothLanguagesBeforeAndAfterSignIn() {
        val session = mutableStateOf(state.copy(signed = null))
        val language = mutableStateOf("zh-CN")
        display { activity, model ->
            DeviceConfigurationOverride(DeviceConfigurationOverride.Locales(LocaleList(language.value))) {
                ChirpApp(activity, session.value, CallState(), model)
            }
        }
        val opened = mutableListOf<Intent>()
        val monitor = object : Instrumentation.ActivityMonitor() {
            override fun onStartActivity(intent: Intent): Instrumentation.ActivityResult? {
                if (intent.action != Intent.ACTION_VIEW) return null
                opened += intent
                return Instrumentation.ActivityResult(Activity.RESULT_OK, null)
            }
        }
        fun checkAbout(title: String, version: String, link: String, action: String) {
            compose.onNodeWithText(title).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(version).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText("${BuildConfig.VERSION_NAME} (${BuildConfig.CLIENT_BUILD})")
                .performScrollTo().assertIsDisplayed()
            val row = compose.onNode(hasText(link) and hasText("Chirp") and hasClickAction())
                .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            assertEquals(action, row.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            val before = opened.size
            // Tap the empty space between the text and the chevron.
            row.performTouchInput { click(center) }
            compose.runOnIdle {
                assertEquals(before + 1, opened.size)
                assertEquals("https://github.com/YouZiFeiLe/Chirp", opened.last().dataString)
                assertTrue(opened.last().hasCategory(Intent.CATEGORY_BROWSABLE))
            }
        }
        fun checkBothLanguages() {
            compose.runOnIdle { language.value = "zh-CN" }
            checkAbout("关于 Chirp", "Chirp 版本", "项目地址", "在 GitHub 上查看 Chirp")
            compose.runOnIdle { language.value = "en" }
            checkAbout("About Chirp", "Chirp version", "Project link", "View Chirp on GitHub")
        }
        val instrumentation = InstrumentationRegistry.getInstrumentation()
        instrumentation.addMonitor(monitor)
        try {
            compose.onNodeWithContentDescription("设置").performClick()
            checkBothLanguages()
            compose.runOnIdle {
                val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
                session.value = state.copy(connected = true, site = site)
            }
            compose.onNodeWithText("Account").performClick()
            checkBothLanguages()
        } finally {
            instrumentation.removeMonitor(monitor)
        }
    }

    @Test fun anIncomingSiteFromSettingsOffersReviewWithoutConnectingOrDiscardingTheCurrentScreen() {
        val before = MainState(busy = null, clock = ClockReading(ClockStatus.Ready))
        val example = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
        val session = mutableStateOf(before)
        display { activity, model -> ChirpApp(activity, session.value, CallState(), model) }
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.runOnIdle { session.value = before.copy(proposed = example) }
        compose.onNodeWithText(label(R.string.review_incoming_site)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.language)).assertExists()
        button(R.string.connect).assertDoesNotExist()
        button(R.string.check_site).performClick()
        compose.onNodeWithText(example.authority).assertExists()
        button(R.string.connect).assertIsEnabled()
        compose.onNodeWithText(label(R.string.review_incoming_site)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        compose.onNodeWithText(label(R.string.review_incoming_site)).assertDoesNotExist()
    }

    @Test fun openingPreferencesFromASitePreviewDoesNotAnnounceANewLinkOrDiscardThePreview() {
        val example = Site("https://fixture.test:443", "12".repeat(32), "13".repeat(48))
        val pending = MainState(busy = null, clock = ClockReading(ClockStatus.Ready), proposed = example)
        display { activity, model -> ChirpApp(activity, pending, CallState(), model) }
        val link = compose.onNodeWithText(label(R.string.review_incoming_site))
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        compose.onNodeWithText(example.authority).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
        link.assertDoesNotExist()
        button(R.string.log_management).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.log_recording)).assertExists()
        link.assertDoesNotExist()
        back.performClick()
        button(R.string.erase_all).performScrollTo().performClick()
        button(R.string.unlock_erase).assertIsNotEnabled()
        button(R.string.cancel).performClick()
        link.assertDoesNotExist()
        back.performClick()
        compose.onNodeWithText(example.authority).assertIsDisplayed()
        button(R.string.connect).assertIsEnabled()
    }

    @Test fun invitationPreviewNeedsAChoiceAndShowsTheExactLinkFingerprint() {
        val root = "A".repeat(64)
        val link = "chirp://connect?v=6&origin=https://fixture.test:443&sid=${"A".repeat(43)}&root=$root"
        lateinit var live: MainViewModel
        display { activity, model ->
            live = model
            val current = model.state.collectAsState().value
            Welcome(activity, current.copy(site = null, clock = ClockReading(ClockStatus.Ready)), model) {}
        }
        compose.waitUntil(5_000) { live.state.value.idle }
        compose.runOnIdle {
            val before = live.state.value
            live.receiveSiteLink("chirp://unrelated")
            check(live.state.value == before)
            live.receiveSiteLink(link)
            check(live.state.value.proposed == Site.parse(link) && !live.state.value.connected)
            live.receiveSiteLink(link.replace("fixture.test", "second.test"))
            check(live.state.value.proposed == Site.parse(link))
            live.cancelSite()
        }
        button(R.string.enter_site_code).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput("incomplete")
        compose.runOnIdle {
            live.receiveSiteLink(link)
            check(live.state.value.siteInput == "incomplete" && live.state.value.proposed == null)
        }
        compose.onNodeWithText(label(R.string.invalid_site_code)).assertExists()
        button(R.string.check_site).assertIsNotEnabled()
        compose.onNodeWithContentDescription(label(R.string.clear_input)).performClick()
        button(R.string.paste).assertExists()
        compose.onNode(hasSetTextAction()).assertIsFocused().performTextInput(link)
        button(R.string.check_site).performScrollTo().performClick()
        compose.onNodeWithText("fixture.test:443").assertExists()
        compose.onNodeWithText(root).assertDoesNotExist()
        button(R.string.check_root).performScrollTo().performClick()
        compose.onNodeWithText(root).performScrollTo().assertIsDisplayed()
        button(R.string.connect).assertIsEnabled()
        compose.runOnIdle { check(!live.state.value.connected) }
        button(R.string.change_connection_code).performScrollTo().performClick()
        button(R.string.enter_site_code).performScrollTo().performClick()
        compose.onNode(hasSetTextAction()).performTextInput("discard")
        button(R.string.cancel).performScrollTo().performClick()
        compose.runOnIdle { check(live.state.value.siteInput == null && live.state.value.proposed == null) }
        button(R.string.enter_site_code).performScrollTo().performClick()
        compose.runOnIdle { live.offerSite(link) }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { live.offerSite(link.replace("fixture.test", "second.test")) }
        compose.onNodeWithText("second.test:443").assertExists()
        compose.runOnIdle { check(!live.state.value.connected) }
    }

    @Test fun aSecondarySurfaceCanMuteWithoutNavigatingOrEnablingTheMic() {
        val call = mutableStateOf(CallState(room, CallPhase.Connected, "11".repeat(32), micRequested = true,
            listening = false, chatVisible = true, chat = ChatState(unread = 3)))
        var opened: Page? = null
        display { _, _ ->
            val mute: (() -> Unit)? = if (!call.value.wantsMic) null else ({
                call.value = call.value.copy(micRequested = false, micOn = false)
            })
            CompositionLocalProvider(LocalMuteCall provides mute) {
                ReturnToCall(call.value, bottom = false) { opened = it }
            }
        }
        compose.onNodeWithText(label(R.string.mic_starting_paused)).assertExists()
        compose.runOnIdle { call.value = call.value.copy(micOn = true) }
        compose.onNodeWithText(label(R.string.mic_still_on)).assertExists()
        compose.onNodeWithContentDescription(label(R.string.mute)).performClick()
        compose.runOnIdle { check(opened == null && !call.value.wantsMic) }
        compose.onNodeWithContentDescription(label(R.string.unmute)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.room_chat)).performClick()
        compose.runOnIdle { check(opened == Page.Chat) }
    }

    @Test fun emptyDirectoryAndSearchResultsOfferDifferentActions() {
        val session = mutableStateOf(state.copy(signed = user.copy(admin = true, lobby = user.lobby.copy(rooms = emptyList()))))
        var managed = false
        display { _, model -> Rooms(session.value, CallState(), model, manage = { managed = true }) {} }
        compose.onNodeWithText(label(R.string.rooms_empty)).assertExists()
        button(R.string.manage_rooms).performScrollTo().performClick()
        compose.runOnIdle {
            check(managed)
            val member = RoomPerson("ab".repeat(32), peer.account, "Swiftlet")
            session.value = state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = listOf(room.copy(members = listOf(member))))))
        }
        val filter = compose.onNode(hasSetTextAction() and hasText(label(R.string.search_rooms)))
        filter.performTextInput("swift")
        compose.onNodeWithText("Swiftlet").assertExists()
        filter.performTextReplacement("unknown")
        button(R.string.clear_search).performScrollTo().performClick()
        compose.onNodeWithText(room.name).assertExists()
    }

    @Test fun administrationAndItsRenewalBadgeFollowTheCurrentRoleAndCertificate() {
        val expiry = nowSeconds() + 7 * 86_400
        val session = mutableStateOf(user.copy(certificateExpiry = expiry))
        display { activity, model ->
            ChirpApp(activity, state.copy(signed = session.value), CallState(), model)
        }
        val admin = hasText(label(R.string.admin_tab))
        val badge = hasStateDescription(label(R.string.cert_renew))
        compose.onNode(admin).assertDoesNotExist()
        compose.runOnIdle { session.value = session.value.copy(admin = true) }
        compose.onNode(admin and badge).assertExists()
        compose.runOnIdle { session.value = session.value.copy(certificateExpiry = expiry + 30 * 86_400) }
        compose.onNode(admin).assertExists()
        compose.onNode(admin and badge).assertDoesNotExist()
        compose.runOnIdle { session.value = session.value.copy(admin = false) }
        compose.onNode(admin).assertDoesNotExist()
    }

    @Test fun maintenanceNoticeOnlyDisappearsAfterTheSiteEndsIt() {
        val now = nowSeconds()
        val window = mutableStateOf(Maintenance(1, true, now - 120, now - 1))
        display { _, _ -> MaintenanceNotice(window.value) }
        val compact = compose.onAllNodesWithContentDescription(label(R.string.maintenance_details), useUnmergedTree = true)
        if (compact.fetchSemanticsNodes().isNotEmpty()) {
            compose.onNode(hasText(label(R.string.maintenance)) and hasClickAction()).performClick()
            compose.onNodeWithText(label(R.string.maintenance_overdue)).assertExists()
            button(R.string.close).performClick()
        } else compose.onNodeWithText(label(R.string.maintenance_overdue)).assertExists()
        compose.runOnIdle { window.value = Maintenance.Off }
        compose.onNodeWithText(label(R.string.maintenance)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.maintenance_overdue)).assertDoesNotExist()
    }

    @Test fun searchPasswordAndMaintenanceGateEntry() {
        val session = mutableStateOf(state)
        display { _, model -> Rooms(session.value, CallState(), model) {} }
        val filter = compose.onNode(hasSetTextAction() and hasText(label(R.string.search_rooms)))
        filter.performTextInput("unknown")
        compose.onNodeWithText(label(R.string.no_rooms)).assertExists()
        filter.performTextReplacement("review")
        compose.onNodeWithText(room.name).performClick()
        button(R.string.join_muted).performScrollTo().assertIsNotEnabled()
        val password = compose.onNode(hasText(label(R.string.room_password)) and hasSetTextAction())
        password.performTextInput("short")
        button(R.string.join_muted).assertIsNotEnabled()
        password.performTextReplacement("valid password")
        button(R.string.join_muted).assertIsEnabled()
        compose.runOnIdle {
            session.value = state.copy(signed = user.copy(lobby = user.lobby.copy(
                maintenance = Maintenance(2, true, nowSeconds(), nowSeconds() + 120))))
        }
        button(R.string.join_muted).assertIsNotEnabled()
        password.assertDoesNotExist()
        fun changeRoom(value: LobbyRoom) {
            compose.runOnIdle { session.value = state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = listOf(value)))) }
        }
        changeRoom(room)
        button(R.string.join_muted).assertIsNotEnabled()
        password.performTextInput(" valid password ")
        button(R.string.join_muted).assertIsEnabled()
        changeRoom(room.copy(name = "Renamed"))
        button(R.string.join_muted).assertIsNotEnabled()
        password.performTextInput("another password")
        changeRoom(room.copy(name = "Renamed", waiting = 10))
        password.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.room_full_help)).assertExists()
        changeRoom(room.copy(name = "Renamed", waiting = 10, hasPlace = true))
        compose.onNodeWithText(label(R.string.room_full_help)).assertDoesNotExist()
        button(R.string.join_muted).assertIsNotEnabled()
        password.performTextInput("my reserved seat")
        button(R.string.join_muted).assertIsEnabled()
    }

    @Test fun anIssuerCanApproveAnUnsignedCandidateOnlyWithAgreementAndCheckedTime() {
        val comparison = Comparison("0a".repeat(32), ComparisonKind.Authorize, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Compare, code = "0682-0059-0712")
        val session = mutableStateOf(state.copy(comparison = comparison))
        display { _, model -> CompareDevices(session.value, model) }
        val confirm = button(R.string.approve_device)
        confirm.assertIsNotEnabled()
        button(R.string.numbers_match).performScrollTo().performClick()
        confirm.assertIsEnabled()
        compose.runOnIdle { session.value = session.value.copy(clock = ClockReading(ClockStatus.Unavailable)) }
        confirm.assertIsNotEnabled()
        compose.runOnIdle { session.value = state.copy(comparison = comparison.copy(deadline = 0L)) }
        button(R.string.numbers_match).assertIsOff().assertIsNotEnabled()
        confirm.assertIsNotEnabled()
    }

    @Test fun roomAgreementIsBoundToBothEntriesAndTheShorterReservationDeadline() {
        val now = SystemClock.elapsedRealtime()
        val mine = RoomMember("10".repeat(32), me.account, me.id, true, null)
        val theirs = RoomMember("11".repeat(32), peer.account, peer.id, false, null)
        val pending = WaitingRequest(theirs, WaitingStatus.verification,
            listOf(WaitingPair(mine, TrustResult.missing, TrustResult.trusted)), now + 30_000, true)
        val target = RoomVerification("12".repeat(32), 3, mine.entry, theirs.entry, peer)
        val comparison = Comparison("0b".repeat(32), ComparisonKind.Room, now + 120_000, room = target,
            step = ComparisonStep.Compare, code = "0682-0059-0712", peer = peer, labelDraft = "Blue jay")
        val initial = CallState(room, CallPhase.Connected, mine.entry, waiting = listOf(pending), targets = listOf(target))
        val live = mutableStateOf(initial)
        display { _, model -> CompareDevices(state.copy(comparison = comparison), model, call = live.value) }
        val match = button(R.string.numbers_match)
        val confirm = button(R.string.verify_save)
        match.performScrollTo().performClick()
        confirm.assertIsEnabled()
        compose.runOnIdle { live.value = initial.copy(waiting = listOf(pending.copy(applicant = theirs.copy(entry = "22".repeat(32))))) }
        confirm.assertIsNotEnabled()
        match.assertIsOff().assertIsNotEnabled()
        compose.runOnIdle { live.value = initial }
        match.assertIsOff().performScrollTo().performClick()
        confirm.assertIsEnabled()
        compose.runOnIdle { live.value = initial.copy(waiting = listOf(pending.copy(expires = now - 1))) }
        confirm.assertIsNotEnabled()
        match.assertIsOff().assertIsNotEnabled()
    }

    @Test fun approvalRequiresTheSameLiveRequestAndFreshConsentAfterRefresh() {
        val request = Receipt("dc".repeat(32), peer.account, "Blue jay", peer.fingerprint, "register", "pending")
        val data = AdminData(true, Maintenance.Off, listOf(request), emptyList(), listOf(room))
        val intent = Administration.Intent(AdminAction.Decision(request, true), byteArrayOf(), "ce".repeat(32),
            SystemClock.elapsedRealtime() + 120_000)
        val initial = state.copy(signed = user.copy(admin = true), adminData = data, intent = intent)
        val session = mutableStateOf(initial)
        display { _, model -> AdminConfirmation(intent, session.value, CallState(), model) }
        val confirm = button(R.string.approve)
        val checked = button(R.string.checked_request)
        confirm.assertIsNotEnabled()
        checked.performScrollTo().performClick()
        confirm.assertIsEnabled()
        compose.runOnIdle { session.value = initial.copy(adminData = data.copy(requests = listOf(request.copy(fingerprint = me.fingerprint)))) }
        confirm.assertIsNotEnabled()
        checked.assertIsOff().assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.admin_target_changed)).assertExists()
        compose.runOnIdle { session.value = initial }
        confirm.assertIsNotEnabled()
        checked.performScrollTo().performClick()
        confirm.assertIsEnabled()
        compose.runOnIdle { session.value = initial.copy(signed = user) }
        confirm.assertIsNotEnabled()
    }

    @Test fun fileReviewBindsTheSelectedUrisAndRecipientsUntilSend() {
        val sample = previewCall().second
        val audience = checkNotNull(sample.audience)
        val selection = AttachmentSelection(java.util.UUID.randomUUID(), audience)
        val uri = android.net.Uri.parse("content://example.test/1")
        val doc = SelectedDocument(uri, "sample.txt", 340, "text/plain")
        val initial = sample.copy(files = FilePanel(), selecting = selection, selectedFiles = listOf(uri))
        val live = mutableStateOf(initial)
        var delivered = emptyList<SelectedDocument>()
        display { _, _ -> FileReview(live.value, selection, Result.success(listOf(doc)), true, {}, { delivered = it }) }
        val send = button(R.string.send)
        send.assertIsEnabled()
        for (invalid in listOf(initial.copy(audience = null), initial.copy(maintenance = true),
            initial.copy(audience = audience.copy(roster = "ef".repeat(48))), initial.copy(selecting = null),
            initial.copy(selectedFiles = listOf(android.net.Uri.parse("content://example.test/2"))))) {
            compose.runOnIdle { live.value = invalid }
            send.assertIsNotEnabled()
        }
        compose.runOnIdle { live.value = initial.copy(held = true) }
        send.assertIsEnabled().performClick()
        compose.runOnIdle { check(delivered == listOf(doc)) }
    }

    @Test fun friendVerificationNeedsBothANoteAndExplicitAgreementForEachCode() {
        val comparison = Comparison("0a".repeat(32), ComparisonKind.Friend, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Compare, code = "0123-4567-8901", peer = peer)
        val session = mutableStateOf(state.copy(comparison = comparison))
        display { _, model -> CompareDevices(session.value, model) }
        val confirm = button(R.string.verify_save)
        confirm.assertIsNotEnabled()
        button(R.string.numbers_match).performScrollTo().performClick()
        confirm.assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextInput("Blue jay")
        confirm.assertIsEnabled()
        compose.runOnIdle {
            session.value = state.copy(comparison = comparison.copy(code = "0102-0304-0506"))
        }
        button(R.string.numbers_match).assertIsOff()
        confirm.assertIsNotEnabled()
        button(R.string.numbers_match).performScrollTo().performClick()
        compose.runOnIdle { session.value = session.value.copy(clock = ClockReading(ClockStatus.OutOfSync)) }
        // A friend comparison uses the exchange deadline, independent of the device-pairing clock.
        confirm.assertIsEnabled()
    }

    @Test fun changedRecipientsNeedReviewAndCannotChangeAgainUnderAnOpenDialog() {
        val before = RoomAudience("aa".repeat(32), "bb".repeat(32), "cc".repeat(48))
        val after = before.copy(roster = "dd".repeat(48))
        val friend = Friend(peer, "Blue jay")
        val person = RoomMember("10".repeat(32), peer.account, peer.id, true, null)
        val call = mutableStateOf(CallState(room, CallPhase.Connected, "11".repeat(32),
            members = listOf(MemberView(person, RoomAuthor(peer.account, friend), null)),
            chat = ChatState(draft = "a draft", draftFor = before), audience = after))
        val covered = mutableStateOf(true)
        display { _, model -> ChatPanel(state, call.value, model, null, obscured = covered.value) }
        compose.onNodeWithContentDescription(label(R.string.send)).assertIsNotEnabled()
        compose.runOnIdle { covered.value = false }
        compose.onNodeWithContentDescription(label(R.string.send)).performClick()
        compose.onNodeWithText(label(R.string.review_recipients)).assertExists()
        compose.onNodeWithText(friend.label).performScrollTo().assertIsDisplayed()
        val confirm = compose.onNode(hasText(label(R.string.send)) and hasClickAction() and hasAnyAncestor(isDialog()))
        confirm.assertIsEnabled()
        compose.runOnIdle { call.value = call.value.copy(audience = before) }
        confirm.assertIsNotEnabled()
    }

    @Test fun uploadCompletionDismissesTheConfirmationForThatFile() {
        val (session, sample) = previewCall()
        val live = mutableStateOf(sample)
        val row = checkNotNull(sample.files.upload)
        display { _, model -> ChatPanel(session, live.value, model, null) }
        button(R.string.transfers).performClick()
        val stop = compose.onNode(hasAnyAncestor(isDialog()) and hasClickAction() and hasText(label(R.string.stop_upload)))
        stop.performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.cancel_upload_effect)).assertExists()
        compose.runOnIdle {
            val completed = row.copy(phase = TransferPhase.Available, progress = 100)
            live.value = sample.copy(files = FilePanel(items = mapOf(row.info.id to completed)))
        }
        compose.onNodeWithText(label(R.string.cancel_upload_effect)).assertDoesNotExist()
        stop.assertDoesNotExist()
    }

    @Test fun savedIdentityRequiresConfirmationBeforeUnlocking() {
        val slot = IdentitySlot(me.account, me.id, me.fingerprint, null, false)
        val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
        val ready = state.copy(site = site, connected = true, signed = null,
            accounts = listOf(AccountChoice(me.account, slot, null)), selected = me.account)
        display { activity, model -> Welcome(activity, ready, model) {} }
        button(R.string.unlock_sign_in).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.sign_in_effect)).assertExists()
        button(R.string.cancel).performClick()
        compose.onNodeWithText(label(R.string.sign_in_effect)).assertDoesNotExist()
    }

    @Test fun aNewlineAndTypingWhileVerificationIsOpenNeverSubmitTheDraft() {
        val (session, sample) = previewCall()
        val chat = sample.copy(chat = ChatState(draft = "review me"), files = FilePanel())
        val covered = mutableStateOf(false)
        display { _, model -> ChatPanel(session, chat, model, {}, obscured = covered.value) }
        val field = compose.onNode(hasSetTextAction())
        val review = compose.onNodeWithText(label(R.string.review_recipients))
        for (key in listOf(Key.Enter, Key.NumPadEnter)) {
            field.performClick().performKeyInput { pressKey(key) }
            review.assertDoesNotExist()
            compose.runOnIdle { covered.value = true }
            field.performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(key) } }
            review.assertDoesNotExist()
            compose.runOnIdle { covered.value = false }
            for (modifier in listOf(Key.CtrlLeft, Key.MetaLeft)) {
                field.performClick().performKeyInput { withKeyDown(modifier) { pressKey(key) } }
                review.assertIsDisplayed()
                button(R.string.cancel).performClick()
            }
        }
    }

    @Test fun tappingTheEmptyTranscriptDismissesEditingWithoutChangingTheDraft() {
        val (session, sample) = previewCall()
        val chat = sample.copy(chat = ChatState(draft = "still here"), files = FilePanel())
        display { _, model -> ChatPanel(session, chat, model, {}) }
        val field = compose.onNode(hasSetTextAction())
        field.performClick().assertIsFocused()
        compose.onNodeWithText(label(R.string.first_message)).performTouchInput { click() }
        field.assertIsNotFocused().assertTextContains("still here")
        compose.onNodeWithText(label(R.string.review_recipients)).assertDoesNotExist()
    }

    @Test fun cancellingANoteDropsTheEditOnlyForThatFriend() {
        val session = previewCall().first.copy(site = Site("https://example.test", "12".repeat(32), "13".repeat(48)), connected = true)
        display { activity, model -> Friends(activity, session, model) }
        compose.onNode(hasText("阿青") and hasClickAction()).performClick()
        button(R.string.edit_note).performScrollTo().performClick()
        val input = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        val save = button(R.string.save)
        save.assertIsNotEnabled()
        input.performTextReplacement("new note")
        save.assertIsEnabled()
        button(R.string.cancel).performClick()
        button(R.string.edit_note).performScrollTo().performClick()
        input.assertTextContains("阿青")
        save.assertIsNotEnabled()
    }

    @Test fun aLongNicknameIsOfferedInFullButMustBeShortenedBeforeSaving() {
        val name = "云".repeat(22)
        val comparison = Comparison("0a".repeat(32), ComparisonKind.Friend, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Compare, code = "0682-0059-0712", peer = peer)
        val session = state.copy(comparison = comparison,
            signed = user.copy(profiles = user.profiles + (peer.account to Profile(peer.account, name, 1, null))))
        display { _, model -> CompareDevices(session, model) }
        button(R.string.numbers_match).performScrollTo().performClick()
        button(R.string.use_nickname).performScrollTo().performClick()
        val input = compose.onNode(hasSetTextAction())
        input.assertTextContains(name)
        compose.onNodeWithText(label(R.string.shorten_private_note)).assertExists()
        button(R.string.verify_save).assertIsNotEnabled()
        input.performTextReplacement(name.dropLast(1))
        button(R.string.verify_save).assertIsEnabled()
    }

    @Test fun waitingForThePeerKeepsAllDigitsAndPreventsDuplicateConfirmation() {
        val comparison = Comparison("0a".repeat(32), ComparisonKind.Friend, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Confirming, code = "0682-0059-0712", peer = peer)
        display { _, model -> CompareDevices(state.copy(comparison = comparison, busy = Operation.Confirming), model) }
        listOf("0 6 8 2", "0 0 5 9", "0 7 1 2").forEachIndexed { index, digits ->
            val group = compose.activity.getString(R.string.sas_group, index + 1)
            compose.onNodeWithContentDescription("$group, $digits").assertIsDisplayed()
        }
        button(R.string.numbers_match).assertDoesNotExist()
        button(R.string.verify_save).assertDoesNotExist()
        button(R.string.cancel).assertIsEnabled()
    }

    @Test fun changingAnAudioPresetLocksNavigationButNeverTakesAwayMute() {
        val sample = previewCall().second.copy(micOn = true, micRequested = true)
        val changing = mutableStateOf(true)
        var exits = 0
        var muted = 0
        display { _, _ ->
            CompositionLocalProvider(LocalMuteCall provides { muted++ }) {
                Column {
                    androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                        AudioSettingsForm(AudioState(changingPreset = changing.value), sample, { exits++ })
                    }
                    ReturnToCall(sample, true, navigationEnabled = !changing.value) { exits++ }
                }
            }
        }
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        val chat = compose.onNodeWithContentDescription(label(R.string.room_chat))
        val title = compose.onNode(hasText(checkNotNull(sample.room).name) and hasClickAction())
        back.assertIsNotEnabled()
        chat.assertIsNotEnabled()
        title.assertIsNotEnabled()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.onNodeWithContentDescription(label(R.string.mute)).assertIsEnabled().performClick()
        compose.runOnIdle { check(exits == 0 && muted == 1); changing.value = false }
        chat.assertIsEnabled()
        title.assertIsEnabled()
        back.assertIsEnabled().performClick()
        compose.runOnIdle { check(exits == 1) }
    }

    @Test fun pullToRefreshAndTheKeyboardShortcutRespectPendingOperations() {
        val live = mutableStateOf(state)
        var actions = 0
        display { _, _ ->
            SettingsPage("Devices", refresh = PageRefresh(live.value) { actions++ }) {
                BasicTextField(rememberTextFieldState("Filter"), Modifier.fillMaxWidth())
                repeat(64) { Detail("Device $it") }
            }
        }
        val field = compose.onNode(hasSetTextAction())
        val page = compose.onNode(hasScrollAction() and hasAnyDescendant(hasText("Device 0")))
        fun shortcut() = field.performClick().performKeyInput { withKeyDown(Key.CtrlLeft) { pressKey(Key.R) } }
        page.performTouchInput { swipeDown() }
        compose.runOnIdle { check(actions == 1) }
        shortcut()
        compose.runOnIdle { check(actions == 2); live.value = state.copy(busy = Operation.Saving) }
        shortcut()
        page.performTouchInput { swipeDown() }
        compose.runOnIdle { check(actions == 2) }
    }

    @Test fun storedApplicationReturnsToAccountPickerOnlyForTheSameDeviceAndRequest() {
        val application = ApplicationRecord("1a".repeat(32), "Nimbus")
        val form = SetupState(me, application, exported = true, checked = true, replacing = null)
        val existing = AccountChoice(peer.account, IdentitySlot(peer.account, peer.id, peer.fingerprint, null, false), null)
        val staged = IdentitySlot(me.account, me.id, me.fingerprint, application, true)
        val ready = state.copy(signed = null, accounts = listOf(existing), selected = existing.id)
        val page = mutableStateOf(ready.copy(setup = form))
        var exits = 0
        display { activity, model -> Setup(activity, true, page.value, model) { exits++ } }
        compose.onNodeWithText(label(R.string.backup_verified)).assertExists()
        fun publish(slot: IdentitySlot) = compose.runOnIdle {
            page.value = ready.copy(accounts = listOf(existing, AccountChoice(slot.account, null, slot)))
        }
        publish(staged.copy(application = application.copy(id = "2b".repeat(32))))
        compose.runOnIdle { check(exits == 0) }
        publish(staged.copy(fingerprint = "1b".repeat(48)))
        compose.runOnIdle { check(exits == 0) }
        publish(staged)
        compose.runOnIdle { check(exits == 1 && page.value.selected == existing.id) }
    }

    @Test fun longRoomNameRemainsFullyReadableInThePreview() {
        val name = "海鸥与我们在海边的录音".repeat(8).take(80)
        val rooms = listOf(room.copy(name = name))
        display { _, model ->
            Rooms(state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = rooms))), CallState(), model) {}
        }
        compose.onNodeWithText(name).performClick()
        val layouts = mutableListOf<androidx.compose.ui.text.TextLayoutResult>()
        compose.onNodeWithText(name).performSemanticsAction(androidx.compose.ui.semantics.SemanticsActions.GetTextLayoutResult) { it(layouts) }
        check(layouts.single().let { it.lineCount > 2 && !it.hasVisualOverflow })
        button(R.string.join_muted).performScrollTo().assertIsDisplayed()
    }

    @Test fun feedbackKeepsNavigationCallControlsAndTheComposerReachable() {
        val (home, sample) = previewCall()
        val active = sample.copy(files = FilePanel())
        val state = mutableStateOf(home.copy(notice = Success.LoginRestored))
        display { activity, model -> ChirpApp(activity, state.value, active, model) }
        fun checkAbove(text: Int, action: SemanticsNodeInteraction) {
            val message = compose.onNodeWithText(label(text)).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val button = action.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            check(message.bottom < button.top) { "Feedback $message covers controls $button" }
        }
        checkAbove(R.string.login_restored, compose.onNodeWithContentDescription(label(R.string.room_chat)))
        checkAbove(R.string.login_restored, compose.onNodeWithText(label(R.string.friends_tab)))
        compose.runOnIdle { state.value = home.copy(openedEntry = active.entryID, notice = Success.FriendSaved) }
        checkAbove(R.string.saved_friend, compose.onNodeWithContentDescription(label(R.string.leave_action)))
        compose.onNodeWithContentDescription(label(R.string.room_chat)).performClick()
        compose.runOnIdle { state.value = home.copy(openedEntry = active.entryID, notice = Success.Updated) }
        checkAbove(R.string.updated, compose.onNodeWithContentDescription(label(R.string.send)))
        val newest = compose.onNodeWithText(active.chat.messages.last().text).assertIsDisplayed().fetchSemanticsNode()
        val feedback = compose.onNodeWithText(label(R.string.updated)).fetchSemanticsNode()
        check(newest.boundsInRoot.bottom < feedback.boundsInRoot.top) { "Feedback obscures the latest message" }
    }

    @Test fun restoringCallAudioExplainsWhenListeningWillStayPaused() {
        val (home, sample) = previewCall()
        val call = mutableStateOf(sample.copy(listening = false).interrupted())
        display { activity, model -> RoomScreen(activity, home, call.value, model, false, {}, {}) }
        compose.onNodeWithText(label(R.string.resume_keeps_paused)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.resume_explain)).assertDoesNotExist()
        compose.runOnIdle { call.value = sample.copy(listening = true).interrupted() }
        compose.onNodeWithText(label(R.string.resume_explain)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.resume_keeps_paused)).assertDoesNotExist()
    }

    // The real activity hosts Compose. Only permission checks use this in-memory
    // rationale fixture, so no OS permission is requested or changed by the test.
    @Test fun aRationaleRetainsTheFirstGestureAndCancelAllowsANewOne() {
        val host = compose.runOnIdle { RationaleHost() }
        val target = mutableStateOf(1)
        val activated = mutableListOf<Int>()
        display { _, _ ->
            val version = target.value
            val open = rememberPermission(host, ChirpPermission.Microphone) { activated.add(version) }
            androidx.compose.material3.Button(open) { androidx.compose.material3.Text("Attempt") }
        }
        compose.onNodeWithText("Attempt").performClick()
        button(R.string.cancel).performClick()
        compose.runOnIdle { target.value = 2 }
        compose.onNodeWithText("Attempt").performClick()
        compose.runOnIdle { target.value = 3; host.granted = true }
        button(R.string.continue_label).performClick()
        compose.runOnIdle { check(activated == listOf(2)) }
    }

    @Test fun aSystemMuteOrHoldDismissesTheOriginalMicrophoneExplanation() {
        val host = compose.runOnIdle { RationaleHost() }
        val (session, sample) = previewCall()
        val value = mutableStateOf(sample)
        display { _, model -> RoomScreen(host, session, value.value, model, false, {}, {}) }
        for (interrupt in listOf<(CallState) -> CallState>(
            { it.withSystemMute(true).withSystemMute(false) }, { it.interrupted().copy(held = false) },
        )) {
            compose.onNodeWithContentDescription(label(R.string.unmute)).assertIsEnabled().performClick()
            button(R.string.continue_label).assertIsDisplayed()
            compose.runOnIdle { value.value = interrupt(value.value) }
            button(R.string.continue_label).assertDoesNotExist()
        }
    }

    @Test fun directoryAndCallStripTrackTheSameAdmission() {
        val entry = "aa".repeat(32)
        val current = mutableStateOf(CallState(room, CallPhase.Joining, entry))
        display { activity, model -> ChirpApp(activity, state, current.value, model) }
        compose.onAllNodesWithText(label(R.string.entry_joining)).assertCountEquals(2)
        compose.onNodeWithText(label(R.string.back_to_room)).assertDoesNotExist()
        compose.runOnIdle { current.value = current.value.copy(phase = CallPhase.Connected, chatVisible = true) }
        compose.onNodeWithText(label(R.string.back_to_room)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.entry_joining)).assertDoesNotExist()
        compose.runOnIdle { current.value = CallState(room, CallPhase.Leaving, entry) }
        compose.onAllNodesWithText(label(R.string.leaving_room)).assertCountEquals(2)
        compose.onNodeWithText(label(R.string.entry_joining)).assertDoesNotExist()
    }

    @Test fun invitationChoiceNeverOffersAcceptanceWithoutOneMatchingDevice() {
        val request = VerificationRequest(PeerTarget(peer.account))
        val first = Invitation("11".repeat(32), peer.account, peer.id, peer.fingerprint)
        val second = first.copy(id = "12".repeat(32), device = "13".repeat(32), fingerprint = "14".repeat(48))
        val matches = mutableStateOf(emptyList<Invitation>())
        display { activity, model ->
            ChirpApp(activity, state.copy(conflict = InvitationConflict(request, matches.value)), CallState(), model)
        }
        button(R.string.invite_again).assertIsDisplayed()
        button(R.string.accept_invitation).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.no_matching_invitation)).assertIsDisplayed()
        compose.runOnIdle { matches.value = listOf(first, second) }
        button(R.string.invite_again).assertIsDisplayed()
        button(R.string.accept_invitation).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.multiple_invitations)).assertIsDisplayed()
        compose.runOnIdle { matches.value = listOf(first) }
        button(R.string.accept_invitation).assertIsDisplayed()
        button(R.string.invite_again).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.matching_invitation)).assertIsDisplayed()
        compose.onNodeWithText(first.fingerprint.groupedID()).assertIsDisplayed()
        compose.onNodeWithText(first.id.groupedID()).assertIsDisplayed()
    }

    @Test fun aRequestCanBeCheckedWithoutSigningInAndConditionalLoginExplainsReplacement() {
        val site = Site("https://example.org", "12".repeat(32), "13".repeat(48))
        val old = IdentitySlot(me.account, me.id, me.fingerprint, null, false)
        val form = ApplicationRecord("dc".repeat(32), null)
        val slot = IdentitySlot(me.account, peer.id, peer.fingerprint, form, true)
        val request = state.copy(signed = null, site = site, connected = true,
            accounts = listOf(AccountChoice(me.account, old, slot)), selected = me.account)
        val current = mutableStateOf(request)
        display { activity, model -> Welcome(activity, current.value, model) {} }
        button(R.string.check_original).performScrollTo().assertIsEnabled()
        button(R.string.check_and_sign_in).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.check_recovery_effect)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.active_identity_notice)).assertExists()
        button(R.string.cancel).performClick()
        button(R.string.use_active).performScrollTo().assertIsEnabled()
        compose.runOnIdle { current.value = request.copy(missing = slot) }
        button(R.string.check_and_sign_in).assertDoesNotExist()
        button(R.string.retry_original).performScrollTo().assertIsEnabled()
        compose.runOnIdle { current.value = request.copy(accountsUnavailable = true, attempt = PairingAttempt(me.account, peer.id)) }
        button(R.string.reread_accounts).performScrollTo().assertIsEnabled()
        button(R.string.use_active).assertDoesNotExist()
        button(R.string.account_actions).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.check_pairing)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.first_visit)).assertDoesNotExist()
    }

    @Test fun aReminderFailureStillShowsTheVerifiedDeviceListAndAllowsReview() {
        val own = RegisteredDevice(me.account, "Nimbus", me.id, me.fingerprint, false, false)
        val second = own.copy(id = peer.id, fingerprint = peer.fingerprint)
        val value = state.copy(devices = listOf(own, second), issuedUnavailable = true)
        display { activity, model -> Devices(activity, value, model) {} }
        compose.onNodeWithText(label(R.string.issued_unavailable)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.this_device)).performScrollTo().assertIsDisplayed()
        button(R.string.details).performScrollTo().performClick()
        button(R.string.revoke).performScrollTo().assertIsEnabled()
    }

    @Test fun aHoldAllowsListeningPreferencesAndAMutedPresetWithoutChangingTheRoute() {
        val call = mutableStateOf(previewCall().second.interrupted())
        val audio = mutableStateOf(AudioState(preset = AudioPreset.RNNoise))
        val changes = mutableListOf<AudioPreset>()
        display { _, _ ->
            AudioSettingsForm(audio.value, call.value, {}, change = { preset, _, _ -> changes.add(preset) },
                listen = { call.value = call.value.chooseListening(it) })
        }
        val listening = compose.onNodeWithText(label(R.string.receiving_audio))
        listening.performScrollTo().assertIsOn().assertIsEnabled().performClick()
        compose.onNodeWithText(label(R.string.resume_keeps_paused)).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            check(call.value.held && !call.value.listening && !call.value.wantsMic)
            check(!call.value.canChangeOutput)
        }
        listening.performScrollTo().assertIsOff().performClick()
        compose.runOnIdle { check(call.value.held && call.value.listening && !call.value.wantsMic) }
        compose.onNodeWithText(label(R.string.preset_webrtc)).performScrollTo().performClick()
        button(R.string.apply_preset).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            check(changes == listOf(AudioPreset.WebRTC))
            call.value = call.value.copy(phase = CallPhase.Securing, held = false)
        }
        button(R.string.apply_preset).assertIsNotEnabled()
        compose.runOnIdle { call.value = call.value.copy(phase = CallPhase.Leaving) }
        listening.performScrollTo().assertIsNotEnabled()
    }

    @Test fun playingAMicrophoneSampleOffersOnlyStopPlayback() {
        val taps = mutableListOf<Boolean>()
        display { _, _ ->
            AudioSettingsForm(AudioState(test = MicrophoneTestPhase.Playing), CallState(), {},
                stopTest = { taps.add(it) })
        }
        button(R.string.microphone_test_listen).assertDoesNotExist()
        button(R.string.microphone_cancel_playback).assertDoesNotExist()
        button(R.string.microphone_test_stop).assertDoesNotExist()
        button(R.string.microphone_stop_playback).assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { check(taps == listOf(false)) }
    }

    @Test fun preparingATestClipCanBeCancelledWithoutRequestingAnotherRecording() {
        val taps = mutableListOf<Boolean>()
        display { _, _ ->
            AudioSettingsForm(AudioState(test = MicrophoneTestPhase.PreparingPlayback), CallState(), {},
                stopTest = { taps.add(it) })
        }
        button(R.string.microphone_test_listen).assertDoesNotExist()
        button(R.string.microphone_cancel_playback).assertIsDisplayed().assertIsEnabled().performClick()
        compose.runOnIdle { check(taps == listOf(false)) }
    }

    @Test fun aRetryableMicrophoneDenialExplainsTheResultOnceAndDoesNotLaunchAgain() {
        val host = compose.runOnIdle { RationaleHost() }
        var requests = 0
        var notices = 0
        val registry = DeniedPermission { requests++ }
        display { _, _ ->
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                val request = rememberPermission(host, ChirpPermission.Microphone, onRetryableDenial = { notices++ }) {
                    error("Denied microphone must never turn on")
                }
                androidx.compose.material3.Button(request) { androidx.compose.material3.Text("Try mic") }
            }
        }
        compose.onNodeWithText("Try mic").performClick()
        button(R.string.continue_label).performClick()
        button(R.string.continue_label).assertDoesNotExist()
        button(R.string.permission_settings).assertDoesNotExist()
        compose.runOnIdle { check(requests == 1 && notices == 1) }
        compose.onNodeWithText("Try mic").performClick()
        button(R.string.cancel).performClick()
        compose.runOnIdle { check(requests == 1 && notices == 1) }
    }

    @Test fun aMinimizedRoomComparisonCanBeResumedFromFriendsUntilThePlaceExpires() {
        val mine = RoomMember("10".repeat(32), me.account, me.id, true, null)
        val theirs = RoomMember("11".repeat(32), peer.account, peer.id, false, null)
        val deadline = SystemClock.elapsedRealtime() + 90_000
        val request = WaitingRequest(theirs, WaitingStatus.verification,
            listOf(WaitingPair(mine, TrustResult.missing, TrustResult.trusted)), deadline, true)
        val target = RoomVerification("12".repeat(32), 3, mine.entry, theirs.entry, peer)
        val check = Comparison("0b".repeat(32), ComparisonKind.Room, deadline, target.target, target)
        val session = state.copy(connected = true, site = Site("https://example.test", "12".repeat(32), "13".repeat(48)),
            comparison = check)
        val call = CallState(room, CallPhase.Connected, mine.entry, waiting = listOf(request), targets = listOf(target))
        val shown = mutableStateOf(call)
        display { activity, model -> ChirpApp(activity, session, shown.value, model) }
        button(R.string.minimize_verification).performClick()
        button(R.string.friends_tab).performClick()
        button(R.string.start_comparison).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.invitation_sent)).assertIsDisplayed()
        button(R.string.cancel_verification).assertIsDisplayed()
        button(R.string.continue_verification).assertIsEnabled().performClick()
        button(R.string.minimize_verification).assertIsDisplayed().performClick()
        compose.runOnIdle { shown.value = call.copy(waiting = listOf(request.copy(expires = 0))) }
        button(R.string.continue_verification).assertIsNotEnabled()
        button(R.string.cancel_verification).assertIsEnabled()
        compose.onNodeWithText(label(R.string.verification_ended)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.verification_pending)).assertDoesNotExist()
        button(R.string.close).assertIsEnabled()
        compose.runOnIdle { shown.value = call.copy(phase = CallPhase.Leaving) }
        button(R.string.continue_verification).assertIsNotEnabled()
    }

    @Test fun aFailedCodeDoesNotCloseTheFriendEditorOrReuseItsContentsForTheNextComparison() {
        val session = state.copy(connected = true, site = Site("https://example.test", "12".repeat(32), "13".repeat(48)))
        val current = mutableStateOf(session)
        display { activity, model -> ChirpApp(activity, current.value, CallState(), model) }
        button(R.string.friends_tab).performClick()
        compose.onNodeWithContentDescription(label(R.string.add_friend)).performClick()
        val input = compose.onNode(hasSetTextAction() and hasText(label(R.string.paste_friend)))
        val original = "chirp://unrelated"
        input.performTextReplacement(original)
        button(R.string.start_comparison).performScrollTo().performClick()
        compose.runOnIdle { current.value = session.copy(failure = ClientFailure("INVALID_FRIEND_CODE")) }
        compose.runOnIdle { current.value = session }
        input.assertTextContains(original)
        compose.runOnIdle {
            current.value = session.copy(comparison = Comparison("cc".repeat(32), ComparisonKind.Friend,
                SystemClock.elapsedRealtime() + 90_000, target = PeerTarget(peer.account)))
        }
        button(R.string.minimize_verification).assertIsDisplayed()
        input.assertDoesNotExist()
        compose.runOnIdle { current.value = session }
        input.assertDoesNotExist()
    }

    @Test fun aReviewIsAllowedBehindAMinimizedComparisonButNeverBehindTheDialogOrWithoutAPermit() {
        val (session, sample) = previewCall()
        val verification = Comparison("ca".repeat(32), ComparisonKind.Room, SystemClock.elapsedRealtime() + 120_000)
        val home = mutableStateOf(session.copy(comparison = verification))
        val activity = compose.activity
        val directory = java.io.File(activity.cacheDir, "android-protocol").apply { mkdirs() }
        val doc = java.io.File.createTempFile("review-", ".txt", directory)
        try {
            doc.writeText("Example")
            val uri = androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.test-files", doc)
            val audience = checkNotNull(sample.audience)
            val selection = AttachmentSelection(java.util.UUID.randomUUID(), audience)
            val chosen = sample.copy(files = FilePanel(), selecting = selection, selectedFiles = listOf(uri))
            val current = mutableStateOf(chosen)
            val showing = mutableStateOf(false)
            display { host, model -> RoomScreen(host, home.value, current.value, model, true, {}, {}, comparing = showing.value) }
            val send = hasText(label(R.string.send)) and hasClickAction()
            compose.waitUntil(5000) { compose.onAllNodes(send and isEnabled()).fetchSemanticsNodes().isNotEmpty() }
            compose.runOnIdle { showing.value = true }
            compose.onNode(send).assertIsNotEnabled()
            compose.runOnIdle { showing.value = false; current.value = chosen.copy(phase = CallPhase.Securing) }
            compose.onNode(send).assertIsNotEnabled()
            compose.onNode(hasText(label(R.string.paused_for_keys)) and hasAnyAncestor(isDialog())).assertExists()
            compose.runOnIdle { current.value = chosen; home.value = session.copy(busy = Operation.Confirming) }
            compose.onNode(send).assertIsNotEnabled()
            compose.runOnIdle { home.value = session.copy(comparison = verification) }
            compose.onNode(send).assertIsEnabled()
        } finally { doc.delete() }
    }

    @Test fun deviceAuthorizationAndRevocationShareTheSameGateWhenVerificationIsMinimized() {
        val own = RegisteredDevice(me.account, "Nimbus", me.id, me.fingerprint, false, false)
        val other = own.copy(id = peer.id, fingerprint = peer.fingerprint)
        val initial = state.copy(devices = listOf(own, other))
        val comparison = Comparison("ff".repeat(32), ComparisonKind.Friend, SystemClock.elapsedRealtime() + 90_000)
        val value = mutableStateOf(initial.copy(comparison = comparison))
        display { activity, model -> Devices(activity, value.value, model) {} }
        compose.onNodeWithText(label(R.string.device_verification_pending)).assertIsDisplayed()
        button(R.string.refresh).assertIsEnabled()
        button(R.string.scan_qr).assertIsNotEnabled()
        button(R.string.details).performScrollTo().performClick()
        button(R.string.revoke).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { value.value = initial }
        button(R.string.revoke).performScrollTo().assertIsEnabled().performClick()
        compose.onNodeWithText(label(R.string.revoke_consequence)).assertIsDisplayed()
        compose.runOnIdle { value.value = initial.copy(devices = listOf(own, other.copy(revoked = true))) }
        button(R.string.revoke).assertIsNotEnabled()
        button(R.string.cancel).performClick()
        button(R.string.revoke).assertDoesNotExist()
    }

    @Test fun initialReadWaitsForThePreviousCommandOnceAndIsCancelledWhenLeaving() {
        val live = mutableStateOf(state.copy(busy = Operation.Loading))
        val open = mutableStateOf(true)
        val pages = mutableListOf<Long>()
        display { _, _ ->
            if (open.value) {
                val snapshot = live.value
                RefreshOnEntry(snapshot.sessionId, PageRefresh(snapshot) { pages.add(snapshot.sessionId) })
            }
        }
        compose.runOnIdle { check(pages.isEmpty()); live.value = state }
        compose.waitForIdle()
        compose.runOnIdle { check(pages == listOf(0L)); live.value = state.copy(busy = Operation.Loading) }
        compose.runOnIdle { live.value = state }
        compose.runOnIdle { check(pages == listOf(0L)); live.value = state.copy(sessionId = 1, busy = Operation.Loading) }
        compose.runOnIdle { open.value = false }
        compose.runOnIdle { live.value = state.copy(sessionId = 1) }
        compose.runOnIdle { check(pages == listOf(0L)); open.value = true }
        compose.waitForIdle()
        compose.runOnIdle { check(pages == listOf(0L, 1L)) }
    }

    @Test fun aBackGestureNeverAbandonsTheSessionBehindTheWakeCheck() {
        var manual = 0
        display { activity, _ -> ResumeScreen(activity, true, { manual++ }) }
        val instrument = androidx.test.platform.app.InstrumentationRegistry.getInstrumentation()
        fun back() {
            instrument.sendKeyDownUpSync(android.view.KeyEvent.KEYCODE_BACK)
            instrument.waitForIdleSync()
            compose.runOnIdle { check(manual == 0) }
        }
        compose.onNodeWithText(label(R.string.app_name)).assertIsDisplayed()
        back()
        compose.waitUntil(6_000) { compose.onAllNodesWithText(label(R.string.manual_login)).fetchSemanticsNodes().isNotEmpty() }
        back()
        button(R.string.manual_login).assertIsEnabled().performClick()
        compose.runOnIdle { check(manual == 1) }
    }

    @Test fun slowOpeningNeverMovesTheBrandOrExposesActionsBeforeTheyAreAvailable() {
        val delayed = mutableStateOf(false)
        val cancellable = mutableStateOf(false)
        display { _, _ -> ResumeContent(delayed.value, cancellable.value, true) {} }
        val brand = compose.onNodeWithText(label(R.string.app_name))
        val position = brand.fetchSemanticsNode().boundsInRoot
        button(R.string.manual_login).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.connecting_site)).assertDoesNotExist()
        compose.runOnIdle { delayed.value = true }
        compose.onNodeWithText(label(R.string.connecting_site)).assertIsDisplayed()
        button(R.string.manual_login).assertDoesNotExist()
        compose.runOnIdle { cancellable.value = true }
        button(R.string.manual_login).assertIsDisplayed().assertIsEnabled()
        check(brand.fetchSemanticsNode().boundsInRoot == position)
    }

    @Test fun thePersonalProfileExplainsAnEmptyNameBeforeSaving() {
        display { activity, model -> EditProfile(activity, state.copy(profileDraft = ProfileDraft(name = "")), model) {} }
        compose.onNodeWithText(label(R.string.nickname_invalid)).performScrollTo().assertIsDisplayed()
        button(R.string.save).performScrollTo().assertIsNotEnabled()
    }

    @Test fun retryKeepsThePasswordPrivateAndDismissesOnlyItsOwnRejection() {
        val session = mutableStateOf(state)
        display { activity, model -> ChirpApp(activity, session.value, CallState(), model) }
        compose.onNodeWithText(room.name).performClick()
        val password = compose.onNode(hasText(label(R.string.room_password)) and hasSetTextAction())
        val join = button(R.string.join_muted)
        password.performScrollTo().performTextInput("correct-this")
        compose.onNodeWithContentDescription(label(R.string.password_show)).performClick()
        join.performScrollTo().performClick()
        val request = state.copy(ticket = OperationTicket(room), busy = Operation.Joining)
        compose.runOnIdle { session.value = request }
        compose.onNodeWithText(label(R.string.requesting_place)).assertIsDisplayed()
        button(R.string.cancel).assertIsEnabled()
        compose.runOnIdle { session.value = request.copy(cancellingJoin = true) }
        compose.onNodeWithText(label(R.string.cancelling_join)).assertIsDisplayed()
        button(R.string.cancel).assertDoesNotExist()
        compose.runOnIdle { session.value = request.copy(busy = null) }
        join.assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.password_show)).assertIsEnabled()
        val denied = request.copy(busy = null, failure = ClientFailure("CLIENT_ROOM_ENTRY_DENIED"))
        val message = compose.activity.resources.getStringArray(R.array.client_error_messages)
            .single { it.startsWith("CLIENT_ROOM_ENTRY_DENIED=") }.substringAfter('=')
        compose.runOnIdle { session.value = denied }
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.attention)).assertDoesNotExist()
        join.assertIsEnabled()
        compose.runOnIdle { session.value = denied.copy(failure = null) }
        compose.onNodeWithText(message).assertExists()
        password.performTextReplacement("corrected")
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.runOnIdle { session.value = denied.copy(ticket = OperationTicket(room.copy(id = "another"))) }
        compose.onNodeWithText(label(R.string.attention)).assertIsDisplayed()
        compose.runOnIdle { session.value = state }
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.onNodeWithText(room.name).performClick()
        button(R.string.join_muted).assertIsNotEnabled()
    }

    @Test fun theEndOfAWaitingRequestReturnsToPreviewAndTheEndOfALiveCallClosesItsSettings() {
        val waiting = CallState(room, CallPhase.Joining, "11".repeat(32))
        val call = mutableStateOf(waiting)
        val session = mutableStateOf(state.copy(openedEntry = waiting.entryID))
        display { activity, model -> ChirpApp(activity, session.value, call.value, model) }
        compose.onNodeWithContentDescription(label(R.string.audio_settings)).assertIsDisplayed()
        compose.runOnIdle {
            session.value = state
            call.value = waiting.leaving()
        }
        compose.onNodeWithContentDescription(label(R.string.audio_settings)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.room_details)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.cancelling_join)).assertIsDisplayed()
        button(R.string.return_to_directory).assertIsEnabled()
        compose.runOnIdle { call.value = CallState(leftRoom = waiting.leaving().leftRoom) }
        compose.onNodeWithText(label(R.string.room_details)).assertExists()
        button(R.string.join_muted).assertIsNotEnabled()
        val joined = waiting.copy(phase = CallPhase.Connected, entryID = "22".repeat(32), chatVisible = true)
        compose.runOnIdle { call.value = joined; session.value = state.copy(openedEntry = joined.entryID) }
        compose.onNodeWithContentDescription(label(R.string.audio_settings)).performClick()
        compose.onNodeWithText(label(R.string.audio_presets)).assertIsDisplayed()
        compose.runOnIdle { session.value = state; call.value = joined.leaving() }
        compose.onNodeWithText(label(R.string.audio_presets)).assertDoesNotExist()
        button(R.string.return_to_directory).assertIsDisplayed()
        compose.runOnIdle { call.value = CallState(leftRoom = joined.leaving().leftRoom) }
        compose.onNodeWithText(label(R.string.audio_presets)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.room_details)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.search_rooms)).assertExists()
    }

    @Test fun anEndedCallDoesNotPullTheUserOutOfTheirChosenTabOrOpenALocalTest() {
        val call = mutableStateOf(CallState(room, CallPhase.Connected, "21".repeat(32), chatVisible = true))
        val connected = state.copy(site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48)), connected = true)
        display { activity, model -> ChirpApp(activity, connected, call.value, model) }
        compose.onNodeWithText(label(R.string.my_tab)).performClick()
        compose.onNodeWithText(label(R.string.audio_settings)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.audio_presets)).assertIsDisplayed()
        compose.runOnIdle { call.value = call.value.leaving() }
        compose.onNodeWithText(label(R.string.audio_presets)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.audio_settings)).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { call.value = CallState() }
        compose.onNodeWithText(label(R.string.audio_presets)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_test)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.search_rooms)).assertDoesNotExist()
        compose.runOnIdle { call.value = CallState(leftRoom = room.id) }
        compose.onNodeWithText(label(R.string.room_details)).assertDoesNotExist()
        button(R.string.my_tab).assertIsSelected()
    }

    @Test fun leavingAnotherRoomDoesNotInvalidateTheDestinationPassword() {
        val origin = room.copy(id = "friends", name = "Friends", passwordRequired = false)
        val source = CallState(origin, CallPhase.Connected, "51".repeat(32), admitted = true, chatVisible = true)
        val stage = mutableStateOf(source)
        val session = mutableStateOf(state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = listOf(origin, room)))))
        display { activity, model -> ChirpApp(activity, session.value, stage.value, model) }
        compose.onNodeWithText(room.name).performClick()
        val password = compose.onNode(hasText(label(R.string.room_password)) and hasSetTextAction())
        password.performScrollTo().performTextInput("a-passphrase")
        button(R.string.switch_room).performScrollTo().assertIsEnabled().assert(hasStateDescription(room.name))
        compose.runOnIdle { stage.value = source.leaving() }
        password.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.finish_request_first)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.leaving_room)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.switch_wait_for_release)).assertIsDisplayed()
        compose.runOnIdle { stage.value = CallState() }
        compose.onNodeWithText(label(R.string.switch_wait_for_release)).assertDoesNotExist()
        button(R.string.join_muted).performScrollTo().assertIsEnabled().assert(hasStateDescription(room.name))
        compose.runOnIdle {
            session.value = session.value.copy(signed = user.copy(lobby = user.lobby.copy(
                rooms = listOf(origin, room.copy(name = "New studio")))))
        }
        button(R.string.join_muted).assertIsNotEnabled()
    }

    @Test fun anAdmittedCallerLeavesTheRoomEvenBeforeTheFirstAudioPermit() {
        val entry = "52".repeat(32)
        val connecting = CallState(room, CallPhase.Securing, entry, admitted = true, connectingMedia = true)
        val stage = mutableStateOf(connecting)
        display { activity, model -> RoomScreen(activity, state, stage.value, model, false, {}, {}) }
        button(R.string.leave_action).assertIsEnabled()
        button(R.string.cancel_request).assertDoesNotExist()
        compose.runOnIdle { stage.value = connecting.copy(connectingMedia = false) }
        button(R.string.leave_action).assertIsEnabled()
        compose.runOnIdle { stage.value = connecting.leaving() }
        compose.onNodeWithText(label(R.string.leaving_room)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.cancelling_join)).assertDoesNotExist()
        compose.runOnIdle { check(stage.value.leftRoom == room.id) }
    }
}
