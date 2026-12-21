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
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import kotlinx.coroutines.flow.first
import androidx.compose.ui.Modifier
import androidx.compose.material3.adaptive.HingeInfo
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.compose.ui.text.intl.LocaleList
import androidx.compose.ui.unit.DpSize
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
    private fun label(id: Int, vararg args: Any) = if (args.isEmpty()) compose.activity.getString(id) else compose.activity.getString(id, *args)
    private fun button(id: Int) = compose.onNode(hasText(label(id)) and hasClickAction())

    @Test fun roomInvitationNeedsBothStreamsAndASeparateAcceptance() {
        val (original, sample) = previewCall()
        val guest = sample.verificationTargets.last()
        val offer = Invitation("6a".repeat(32), guest.peer.account, guest.peer.id, guest.peer.fingerprint, guest.incoming)
        val account = checkNotNull(original.signed)
        val invited = original.copy(signed = account.copy(lobby = account.lobby.copy(invitations = listOf(offer))))
        val live = mutableStateOf(invited)
        val call = mutableStateOf(sample.copy(verificationTargets = emptyList()))
        display { activity, model ->
            RoomScreen(activity, live.value, call.value, model, false, {}, {},
                reviewVerification = { live.value = live.value.withRoomReview(it) })
        }
        button(R.string.sas_review).assertDoesNotExist()
        compose.runOnIdle { call.value = sample }
        button(R.string.sas_review).assertIsDisplayed()
        button(R.string.sas_accept).assertDoesNotExist()
        button(R.string.sas_review).performClick()
        button(R.string.sas_accept).assertIsEnabled()
        button(R.string.sas_decline).assertIsEnabled()
        button(R.string.sas_later).assertIsEnabled().performClick()
        button(R.string.sas_accept).assertDoesNotExist()
        button(R.string.sas_review).assertIsDisplayed().performClick()
        compose.runOnIdle { assertEquals(offer, live.value.roomReview?.invitation) }
        button(R.string.sas_later).performClick()
        button(R.string.security_limited).performClick()
        val review = compose.onNode(hasText(label(R.string.sas_review)) and hasAnyAncestor(isDialog()))
        review.assertIsDisplayed().assertIsEnabled()
        button(R.string.sas_accept).assertDoesNotExist()
        button(R.string.sas_again).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.security_all_mine)).assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.security_completed, 1)).performScrollTo().performClick()
        button(R.string.sas_again).performScrollTo().assertIsEnabled()
        review.performScrollTo().performClick()
        compose.runOnIdle { assertEquals(offer, live.value.roomReview?.invitation) }
        button(R.string.sas_accept).assertIsDisplayed()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        button(R.string.sas_review).assertIsDisplayed()
        compose.runOnIdle { live.value = original }
        button(R.string.sas_review).assertDoesNotExist()
        button(R.string.sas_accept).assertDoesNotExist()
    }

    @Test fun newInvitationTakesPriorityWithoutLosingAPostponedOne() {
        val (state, sample) = previewCall()
        val account = checkNotNull(state.signed)
        val offers = sample.verificationTargets.mapIndexed { index, target ->
            Invitation(if (index == 0) "6a".repeat(32) else "6b".repeat(32),
                target.peer.account, target.peer.id, target.peer.fingerprint, target.incoming)
        }
        fun MainState.pending(items: List<Invitation>) = copy(signed = account.copy(lobby = account.lobby.copy(invitations = items)))
        var live by mutableStateOf(state.pending(offers.take(1)))
        display { activity, model ->
            RoomScreen(activity, live, sample, model, true, {}, {},
                reviewVerification = { live = live.withRoomReview(it) })
        }
        button(R.string.sas_review).performClick()
        button(R.string.sas_later).performClick()
        compose.runOnIdle { live = live.pending(offers) }
        button(R.string.sas_review).performClick()
        compose.runOnIdle { assertEquals(offers.last(), live.roomReview?.invitation) }
        button(R.string.sas_later).performClick()
        compose.runOnIdle { live = live.pending(offers.take(1)) }
        button(R.string.sas_review).performClick()
        compose.runOnIdle { assertEquals(offers.first(), live.roomReview?.invitation) }
        compose.runOnIdle { live = live.pending(emptyList()) }
        button(R.string.sas_review).assertDoesNotExist()
        button(R.string.sas_accept).assertDoesNotExist()
    }

    @Test fun friendComparisonPreservesZerosAndDisablesConfirmationUntilRebuilt() {
        val (original, sample) = previewCall()
        val check = original.roomChoices(sample).first()
        val shown = Comparison("6b".repeat(32), ComparisonKind.Friend, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Compare, code = "0042-0900-0007", peer = check.target.peer,
            room = check, note = "Private")
        val live = mutableStateOf(original.copy(comparison = shown))
        val call = mutableStateOf(sample)
        display { activity, model -> ChirpApp(activity, live.value, call.value, model) }
        button(R.string.sas_match).assertDoesNotExist()
        compose.runOnIdle { live.value = live.value.copy(openedEntry = sample.entryID) }
        button(R.string.sas_match).assertIsEnabled()
        for ((index, digits) in listOf("0042", "0900", "0007").withIndex()) {
            val group = compose.activity.getString(R.string.sas_group, index + 1)
            compose.onNodeWithContentDescription(group + ", " + digits.toList().joinToString(" ")).assertExists()
        }
        button(R.string.sas_mismatch).assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.sas_cancel)).assertIsEnabled()
        compose.runOnIdle { call.value = sample.copy(verificationTargets = emptyList(), security = RoomSecurity.Pending) }
        button(R.string.sas_match).assertIsNotEnabled()
        compose.onNodeWithContentDescription("0 0 4 2", substring = true).assertDoesNotExist()
        compose.runOnIdle {
            call.value = sample
            live.value = live.value.copy(comparison = shown.copy(note = " "))
        }
        button(R.string.sas_match).assertIsNotEnabled()
        compose.runOnIdle { live.value = live.value.copy(comparison = shown.copy(minimized = true)) }
        button(R.string.sas_match).assertDoesNotExist()
        button(R.string.sas_resume).assertIsDisplayed()
    }

    @Test fun hideAndResumeRetainsTheExactComparisonAndEditedNoteDuringChat() {
        val (session, sample) = previewCall()
        val call = mutableStateOf(sample.copy(micOn = true, micRequested = true, files = FilePanel()))
        val state = mutableStateOf(session.previewComparison(sample))
        val chat = mutableStateOf(false)
        display { activity, model ->
            RoomScreen(activity, state.value, call.value, model, chat.value, { chat.value = it == Page.Chat }, {},
                editComparison = { shown, note, hide ->
                    state.value = state.value.copy(comparison = shown.copy(note = note, minimized = hide))
                })
        }
        val digits = hasContentDescription("0 0 4 2", substring = true)
        val original = checkNotNull(state.value.comparison)
        compose.onNode(digits).assertIsDisplayed()
        compose.onNodeWithText("Windows").assertIsDisplayed()
        compose.onNode(hasSetTextAction()).performScrollTo().performTextReplacement("New note")
        button(R.string.minimize_verification).performClick()
        compose.onNode(digits).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.room_chat)).performClick()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        button(R.string.sas_resume).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
        button(R.string.security_details).performClick()
        compose.onNode(hasText(label(R.string.sas_resume)) and hasAnyAncestor(isDialog())).assertIsEnabled()
        compose.onNodeWithContentDescription(label(R.string.close)).performClick()
        button(R.string.sas_resume).performClick()
        compose.onNode(digits).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertTextContains("New note")
        compose.runOnIdle {
            assertEquals(original.copy(note = "New note"), state.value.comparison)
            call.value = call.value.copy(security = RoomSecurity.Unsafe)
        }
        compose.onNode(digits).assertDoesNotExist()
        button(R.string.security_unsafe).assertIsDisplayed().performClick()
        button(R.string.leave_action).performClick()
        compose.onNodeWithText(label(R.string.leave_room)).assertIsDisplayed()
    }

    @Test fun chatHidesCallControlsAndBothBackActionsRestoreTheVoiceRoom() {
        val (session, sample) = previewCall()
        val live = sample.copy(micOn = true, micRequested = true, files = FilePanel(),
            chat = sample.chat.copy(draft = "先留着", draftFor = sample.audience))
        display { activity, model -> ChirpApp(activity, session, live, model) }
        fun action(id: Int) = compose.onNode(hasContentDescription(label(id)) and hasClickAction())
        fun voiceRoom() {
            compose.onNodeWithText(label(R.string.room_members)).assertIsDisplayed()
            action(R.string.mute).assertIsDisplayed().assertIsEnabled()
            action(R.string.audio_output_device).assertIsDisplayed()
            action(R.string.room_chat).assertIsDisplayed()
            action(R.string.leave_action).assertIsDisplayed()
        }
        fun openChat() {
            action(R.string.room_chat).performClick()
            compose.onNode(hasSetTextAction()).assertIsDisplayed().assertTextContains("先留着")
            for (id in listOf(R.string.mute, R.string.unmute, R.string.audio_output_device,
                R.string.room_members, R.string.room_chat, R.string.leave_action)) {
                action(id).assertDoesNotExist()
            }
            compose.onNodeWithContentDescription(label(R.string.microphone_on)).assertIsDisplayed().assertHasNoClickAction()
            button(R.string.security_limited).assertIsDisplayed()
        }
        button(R.string.back_to_room).performClick()
        voiceRoom()
        openChat()
        action(R.string.back).performClick()
        voiceRoom()
        openChat()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        voiceRoom()
    }

    @OptIn(ExperimentalTestApi::class)
    @Test fun oneRiskBarAndCallDeckSurviveNarrowShortAndWideLayouts() {
        val (session, sample) = previewCall(longName = true)
        val size = mutableStateOf(DpSize(320.dp, 700.dp))
        val chat = mutableStateOf(false)
        val call = sample.copy(micOn = true, micRequested = true, files = FilePanel())
        display { activity, model ->
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(size.value)) {
                RoomScreen(activity, session, call, model, chat.value, {}, {})
            }
        }
        fun fixed() {
            val risk = button(R.string.security_limited).assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val mute = compose.onNodeWithContentDescription(label(R.string.mute))
                .assertIsDisplayed().assertIsEnabled().fetchSemanticsNode().boundsInRoot
            check(mute.top >= risk.bottom)
            compose.onNodeWithContentDescription(label(R.string.leave_action)).assertIsDisplayed()
        }
        fixed()
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(3)
        fixed()
        compose.runOnIdle { chat.value = true; size.value = DpSize(360.dp, 330.dp) }
        button(R.string.security_limited).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.leave_action)).assertDoesNotExist()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.runOnIdle { size.value = DpSize(900.dp, 590.dp) }
        fixed()
        compose.onNodeWithText(label(R.string.room_members)).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.hide_chat)).assertIsDisplayed()
    }

    @OptIn(ExperimentalTestApi::class, androidx.compose.material3.adaptive.ExperimentalMaterial3AdaptiveApi::class)
    @Test fun bookHingeSeparatesTheTranscriptWithoutSplittingTheCallDeck() {
        val (session, sample) = previewCall()
        lateinit var hinge: Rect
        display { activity, model ->
            DeviceConfigurationOverride(DeviceConfigurationOverride.ForcedSize(DpSize(850.dp, 650.dp))) {
                val bounds = with(LocalDensity.current) { Rect(400.dp.toPx(), 0f, 440.dp.toPx(), 650.dp.toPx()) }
                SideEffect { hinge = bounds }
                RoomScreen(activity, session, sample, model, false, {}, {},
                    hinges = listOf(HingeInfo(bounds, false, true, true, true)))
            }
        }
        val risk = button(R.string.security_limited).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        val leave = compose.onNodeWithContentDescription(label(R.string.leave_action)).assertIsDisplayed()
            .fetchSemanticsNode().boundsInWindow
        val field = compose.onNode(hasSetTextAction()).assertIsDisplayed().fetchSemanticsNode().boundsInWindow
        check(leave.right <= hinge.left && risk.right <= hinge.left && field.left >= hinge.right) {
            "Expected controls left of $hinge and chat right of it, got $leave, $risk and $field"
        }
        compose.onNodeWithText(label(R.string.room_members)).assertIsDisplayed()
    }

    @Test fun friendsExposeTheReturnActionWithoutAComparisonOrSecurityDetails() {
        val (session, sample) = previewCall()
        val state = session.previewComparison(sample, minimized = true)
        val call = sample.copy(micOn = true, micRequested = true)
        display { activity, model -> ChirpApp(activity, state, call, model) }
        button(R.string.friends_tab).performClick()
        button(R.string.back_to_room).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.sas_resume)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.security_limited)).assertDoesNotExist()
        compose.onNodeWithContentDescription("0 0 4 2", substring = true).assertDoesNotExist()
        button(R.string.back_to_room).performClick()
        compose.onNodeWithContentDescription(label(R.string.mute)).assertIsEnabled()
        button(R.string.sas_resume).assertIsDisplayed()
        button(R.string.security_limited).assertIsDisplayed()
    }

    @Test fun roomSecurityFollowsTheCurrentSnapshotOnMembersAndChat() {
        val (session, sample) = previewCall()
        val call = mutableStateOf(sample.copy(files = FilePanel(), chat = ChatState()))
        val chat = mutableStateOf(false)
        display { activity, model -> RoomScreen(activity, session, call.value, model, chat.value, {}, {}) }
        button(R.string.security_details).assertIsDisplayed()
        compose.onNodeWithText("2/3").assertDoesNotExist()
        button(R.string.security_limited).assertIsDisplayed().performClick()
        compose.onNodeWithText("2/3").assertIsDisplayed()
        compose.onNodeWithText(label(R.string.protected_call)).assertIsDisplayed()
        compose.runOnIdle { call.value = call.value.copy(permitUntil = SystemClock.elapsedRealtime() - 1) }
        compose.onNodeWithText(label(R.string.protected_call)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.security_all_mine)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.security_others_counts, 1, 0)).assertExists()
        compose.onNode(hasContentDescription(label(R.string.close)) and hasClickAction()).performClick()
        val progress = sample.security
        compose.runOnIdle {
            chat.value = true
            call.value = call.value.copy(security = progress.copy(level = SecurityLevel.Verified,
                others = progress.others.map { it.copy(status = PairStatus.Complete) }))
        }
        button(R.string.security_verified).assertIsDisplayed()
        compose.onNodeWithText("3/3").assertDoesNotExist()
        button(R.string.security_verified).performClick()
        compose.onNodeWithText("3/3").assertIsDisplayed()
        compose.onNode(hasContentDescription(label(R.string.close)) and hasClickAction()).performClick()
        compose.runOnIdle { call.value = call.value.copy(security = RoomSecurity.Pending) }
        button(R.string.security_pending).assertIsDisplayed()
        compose.onNodeWithText("3/3").assertDoesNotExist()
        compose.onNodeWithText(label(R.string.security_changed)).assertDoesNotExist()
        compose.runOnIdle { call.value = call.value.copy(security = RoomSecurity(SecurityLevel.Solo, memberCount = 1)) }
        button(R.string.security_solo).assertIsDisplayed()
        compose.onNodeWithText("0/0").assertDoesNotExist()
    }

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
            val url = "https://github.com/YouZiFeiLe/Chirp"
            val row = compose.onNode(hasText(link) and hasText(url) and hasClickAction())
                .performScrollTo().assertIsDisplayed().assertHeightIsAtLeast(48.dp)
            assertEquals(action, row.fetchSemanticsNode().config[SemanticsActions.OnClick].label)
            val before = opened.size
            // Tap the empty space between the text and the chevron.
            row.performTouchInput { click(center) }
            compose.runOnIdle {
                assertEquals(before + 1, opened.size)
                assertEquals(url, opened.last().dataString)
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
            compose.onNodeWithText("My account").performClick()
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
            Welcome(activity, current.copy(site = null, lastLogin = null, choosingSite = true,
                clock = ClockReading(ClockStatus.Ready)), model) {}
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
        button(R.string.scan_connection_qr).assertIsDisplayed().assertIsEnabled()
        button(R.string.pair_choose_image).assertIsDisplayed()
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        button(R.string.paste).assertDoesNotExist()
        button(R.string.enter_connection_code).performClick()
        val input = compose.onNode(hasSetTextAction() and hasAnyAncestor(isDialog()))
        input.assertIsDisplayed().performTextInput("discard")
        button(R.string.cancel).performClick()
        input.assertDoesNotExist()
        compose.runOnIdle { check(live.state.value.siteInput == null && live.state.value.proposed == null) }
        button(R.string.enter_connection_code).performClick()
        button(R.string.paste).assertExists()
        input.performTextInput("incomplete")
        compose.runOnIdle {
            live.receiveSiteLink(link)
            check(live.state.value.siteInput == "incomplete" && live.state.value.proposed == null)
        }
        compose.onNodeWithText(label(R.string.invalid_site_code)).assertExists()
        button(R.string.check_site).assertIsNotEnabled()
        compose.onNodeWithContentDescription(label(R.string.clear_input)).performClick()
        compose.runOnIdle { check(live.state.value.siteInput == "") }
        button(R.string.paste).assertExists()
        input.performTextInput(link)
        button(R.string.check_site).assertIsEnabled()
        compose.onNodeWithText("fixture.test:443").assertExists()
        compose.onNodeWithText(root).assertDoesNotExist()
        button(R.string.check_root).performScrollTo().performClick()
        compose.onNodeWithText(root).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            check(!live.state.value.connected && live.state.value.proposed == null)
            check(live.selectEnteredSite(link.replace("fixture.test", "stale.test")) == null)
            check(live.selectEnteredSite(link) == Site.parse(link))
            check(live.state.value.siteInput == null)
            live.cancelSite()
        }
        compose.runOnIdle { live.offerSite(link) }
        compose.onNode(hasSetTextAction()).assertDoesNotExist()
        compose.runOnIdle { live.offerSite(link.replace("fixture.test", "second.test")) }
        compose.onNodeWithText("second.test:443").assertExists()
        compose.runOnIdle { check(!live.state.value.connected) }
    }

    @Test fun returnShortcutOnlyNavigatesToTheRoom() {
        val sample = CallState(room, CallPhase.Connected, "11".repeat(32), micRequested = true, micOn = true,
            chatVisible = true, chat = ChatState(unread = 3))
        var opened = false
        display { _, _ -> ReturnToCall(sample, bottom = false) { opened = true } }
        compose.onNodeWithContentDescription(label(R.string.mute)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.unmute)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.room_chat)).assertDoesNotExist()
        button(R.string.back_to_room).assertIsEnabled().performClick()
        compose.runOnIdle { check(opened) }
    }

    @Test fun emptyDirectoryOffersManagementAndShowsNewRoomsAndMembersImmediately() {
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
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(label(R.string.rooms_empty)).assertDoesNotExist()
        compose.onNodeWithText("Swiftlet").assertExists()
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

    @Test fun passwordAndMaintenanceGateEntryWithoutShowingRoomIds() {
        val session = mutableStateOf(state)
        display { _, model -> Rooms(session.value, CallState(), model) {} }
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(room.name).performClick()
        compose.onNodeWithText(label(R.string.room_id)).assertDoesNotExist()
        compose.onNodeWithText(room.id).assertDoesNotExist()
        button(R.string.join_room).performScrollTo().assertIsNotEnabled()
        compose.onNodeWithText(label(R.string.join_microphone)).assertExists()
        val password = compose.onNode(hasText(label(R.string.room_password)) and hasSetTextAction())
        password.performTextInput("short")
        button(R.string.join_room).assertIsNotEnabled()
        password.performTextReplacement("valid password")
        button(R.string.join_room).assertIsEnabled()
        compose.runOnIdle {
            session.value = state.copy(signed = user.copy(lobby = user.lobby.copy(
                maintenance = Maintenance(2, true, nowSeconds(), nowSeconds() + 120))))
        }
        button(R.string.join_room).assertIsNotEnabled()
        password.assertDoesNotExist()
        fun changeRoom(value: LobbyRoom) {
            compose.runOnIdle { session.value = state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = listOf(value)))) }
        }
        changeRoom(room)
        button(R.string.join_room).assertIsNotEnabled()
        password.performTextInput(" valid password ")
        button(R.string.join_room).assertIsEnabled()
        changeRoom(room.copy(name = "Renamed"))
        button(R.string.join_room).assertIsNotEnabled()
        password.performTextInput("another password")
        changeRoom(room.copy(name = "Renamed", waiting = 10))
        password.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.room_full_help)).assertExists()
        changeRoom(room.copy(name = "Renamed", waiting = 10, hasPlace = true))
        compose.onNodeWithText(label(R.string.room_full_help)).assertDoesNotExist()
        button(R.string.join_room).assertIsNotEnabled()
        password.performTextInput("my reserved seat")
        button(R.string.join_room).assertIsEnabled()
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

    @Test fun aReservationNeverOffersVerificationOrAcceptsAnInvitation() {
        val mine = RoomMember("10".repeat(32), me.account, me.id, true, null)
        val theirs = RoomMember("11".repeat(32), peer.account, peer.id, false, null)
        val pending = WaitingRequest(theirs, WaitingStatus.checking,
            listOf(WaitingPair(mine, null, null)), SystemClock.elapsedRealtime() + 30_000, true)
        val call = CallState(room, CallPhase.Securing, theirs.entry, waiting = listOf(pending))
        display { _, _ -> WaitingCard(pending, call) }
        compose.onNodeWithText(label(R.string.checking_eligibility)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.waiting_isolation)).assertIsDisplayed()
        compose.onAllNodes(hasClickAction()).assertCountEquals(0)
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

    @Test fun lateDocumentResultsCannotConsumeAnotherChoiceOrCrossAnAdmission() {
        val sample = previewCall(verified = false).second
        val audience = checkNotNull(sample.audience)
        val entry = checkNotNull(sample.entryID)
        val choice = AttachmentSelection(java.util.UUID.randomUUID(), audience, entry)
        val choosing = sample.copy(selecting = choice)
        val docs = listOf("file", "photo").map { android.net.Uri.parse("content://fixture.test/$it") }
        assertTrue(choosing.picked("earlier", docs, audience) === choosing)
        val ready = choosing.copy(phase = CallPhase.Securing).picked(choice.id, docs, audience)
        assertEquals(docs, ready.selectedFiles)
        assertTrue(ready.picked(choice.id, docs.reversed(), audience) === ready)
        assertTrue(ready.discardSelection("earlier") === ready)
        assertTrue(!ready.canSendFile && ready.copy(phase = CallPhase.Connected, files = FilePanel()).canSendFile)
        val changed = audience.copy(roster = "dd".repeat(48))
        for (stale in listOf(choosing.leaving(), choosing.copy(entryID = "09".repeat(32)),
            choosing.copy(maintenance = true), choosing.copy(audience = null), choosing.copy(audience = changed),
            choosing.copy(selecting = null, cacheRevision = 1))) {
            val result = stale.picked(choice.id, docs, audience)
            assertTrue(result.selectedFiles.isEmpty() && result.selecting == null)
        }
        assertEquals("RECIPIENTS_CHANGED", choosing.picked(choice.id, docs, changed).failure?.code)
        val current = choosing.copy(selecting = choice.copy(id = "new-request"))
        assertTrue(current.picked(choice.id, docs, audience) === current)
        assertTrue(ready.leaving().selectedFiles.isEmpty())
    }

    @Test fun fileReviewBindsTheSelectedUrisAndRecipientsUntilSend() {
        val sample = previewCall().second
        val audience = checkNotNull(sample.audience)
        val selection = AttachmentSelection(java.util.UUID.randomUUID(), audience, checkNotNull(sample.entryID))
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

    @Test fun pairingAgreementIsNotReusedForAnotherCode() {
        val first = Comparison("0a".repeat(32), ComparisonKind.Authorize, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Compare, code = "0682-0059-0712")
        val session = mutableStateOf(state.copy(comparison = first))
        display { _, model -> CompareDevices(session.value, model) }
        button(R.string.numbers_match).performScrollTo().performClick()
        button(R.string.approve_device).assertIsEnabled()
        compose.runOnIdle { session.value = state.copy(comparison = first.copy(code = "0682-0059-0713")) }
        button(R.string.numbers_match).assertIsOff()
        button(R.string.approve_device).assertIsNotEnabled()
    }

    @Test fun emptyChatOnlyExplainsTheRecipientRequirementOnAnAttachmentRequest() {
        val (session, sample) = previewCall()
        val solo = sample.copy(members = sample.members.filter { it.author.own }, files = FilePanel(),
            chat = ChatState(), chatVisible = true)
        display { host, model -> RoomScreen(host, session, solo, model, true, {}, {}) }
        compose.onNodeWithText(label(R.string.first_message)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.chat_solo_visibility)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.recipient_list)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.transfers)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.attachment_needs_member)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.attach)).performClick()
        compose.onNodeWithText(label(R.string.attachment_needs_member)).assertIsDisplayed()
        button(R.string.choose_file).assertDoesNotExist()
    }

    @Test fun changedRecipientsNeedReviewAndCannotChangeAgainUnderAnOpenDialog() {
        val before = RoomAudience("aa".repeat(32), "bb".repeat(32), "cc".repeat(48))
        val friend = Friend(peer, "Blue jay")
        val place = Admission(room.id, "11".repeat(32))
        val people = listOf(RoomMember("10".repeat(32), peer.account, peer.id, true, null),
            RoomMember(place.entry, me.account, me.id, true, null))
        val roster = RoomRoster(before.sid, before.session, place, me, people, emptyMap(), FriendList(1, listOf(friend)),
            emptyMap()) { if (it.entry == place.entry) me else peer }
        val call = mutableStateOf(CallState(room, CallPhase.Connected, place.entry,
            members = people.zip(roster.authors).map { (p, author) -> MemberView(p, author, null) },
            chat = ChatState(draft = "a draft", draftFor = before), audience = roster.audience))
        val covered = mutableStateOf(true)
        display { host, model -> RoomScreen(host, state, call.value.copy(admitted = true, chatVisible = true), model, true, {}, {}, comparing = covered.value) }
        compose.onNodeWithContentDescription(label(R.string.send)).assertIsNotEnabled()
        compose.runOnIdle { covered.value = false }
        compose.onNodeWithContentDescription(label(R.string.send)).performClick()
        compose.onNodeWithText(label(R.string.review_recipients)).assertExists()
        compose.onNode(hasText(friend.label) and hasAnyAncestor(isDialog())).performScrollTo().assertIsDisplayed()
        val confirm = compose.onNode(hasText(label(R.string.send)) and hasClickAction() and hasAnyAncestor(isDialog()))
        confirm.assertIsEnabled()
        compose.runOnIdle { call.value = call.value.copy(audience = before) }
        // A stale confirmation is dismissed, even if its original audience returns.
        confirm.assertDoesNotExist()
        compose.runOnIdle { call.value = call.value.copy(audience = roster.audience) }
        confirm.assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.send)).performClick()
        confirm.assertIsEnabled()
    }

    @Test fun sameNicknameKeepsEachUnverifiedSpeakerListeningAndVolumeSeparate() {
        val (session, sample) = previewCall(verified = false)
        val first = sample.members[1].author
        val second = sample.members[2].author
        val stage = sample.copy(members = sample.members.map {
            if (it.author == second) it.copy(audio = RoomAudioStatus(false, false)) else it
        }).withMemberVolume(first.entry, 1.4f).withMemberVolume(second.entry, 0f)
        val live = mutableStateOf(stage)
        display { activity, model -> RoomScreen(activity, session, live.value, model, false, {}, {}) }
        fun remote(person: RoomAuthor) = hasText(checkNotNull(person.fingerprint).take(12), substring = true) and hasClickAction()
        val speaker = remote(first) and hasContentDescription(label(R.string.voice_activity)) and
            hasContentDescription(label(R.string.listening_on)) and hasText(compose.activity.getString(R.string.member_volume, 140), substring = true)
        val muted = remote(second) and hasContentDescription(label(R.string.listening_paused)) and
            hasText(label(R.string.member_muted), substring = true)
        compose.onNodeWithText(label(R.string.listening_on)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.listening_paused)).assertDoesNotExist()
        compose.onNode(muted).performScrollTo().assertIsDisplayed()
        compose.onNode(speaker).performScrollTo().performClick()
        compose.onNodeWithContentDescription(first.deviceName()).assertIsDisplayed()
        compose.onNodeWithText(first.entry.groupedID()).assertDoesNotExist()
        expandIdentity(first)
        compose.onNodeWithText(first.entry.groupedID()).performScrollTo().assertIsDisplayed()
        compose.runOnIdle {
            live.value = stage.copy(audience = null, phase = CallPhase.Securing, members = stage.members.map {
                it.copy(author = RoomAuthor.unavailable(it.person), audio = null)
            })
        }
        compose.onNodeWithText(label(R.string.identity_pending_note)).assertExists()
        compose.onNodeWithText(label(R.string.listen_volume)).assertDoesNotExist()
        compose.onNodeWithText(checkNotNull(first.fingerprint).groupedID()).assertDoesNotExist()
    }

    private fun expandIdentity(person: RoomAuthor) {
        val prefix = compose.activity.getString(R.string.fingerprint_prefix, checkNotNull(person.fingerprint).take(12))
        compose.onNode(hasText(prefix) and hasClickAction() and hasAnyAncestor(isDialog())).performScrollTo().performClick()
    }

    @Test fun unverifiedSenderDetailsKeepBothOriginalRecipientsAndDropStaleVolume() {
        val (session, sample) = previewCall(verified = false)
        val message = sample.chat.messages.first()
        val current = mutableStateOf(sample.copy(files = FilePanel(), chat = ChatState(listOf(message))))
        display { host, model -> RoomScreen(host, session, current.value, model, true, {}, {}) }
        compose.onNodeWithContentDescription(label(R.string.message_details)).performClick()
        compose.onNodeWithText(label(R.string.message_author)).assertExists()
        compose.onNodeWithText(label(R.string.current_playback)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.listen_volume)).assertExists()
        val sender = message.author
        val other = message.scope.recipients.single { it.remote }
        val owner = message.scope.recipients.single { it.own }
        val total = compose.activity.getString(R.string.message_recipients, 2)
        compose.onNodeWithText(other.entry.groupedID()).assertDoesNotExist()
        button(R.string.sas_start).performScrollTo().assertIsEnabled()
        compose.onNodeWithText(total).performScrollTo().assertIsDisplayed().performClick()
        for (person in listOf(sender, owner, other)) {
            expandIdentity(person)
            compose.onNodeWithText(person.entry.groupedID()).performScrollTo().assertIsDisplayed()
            compose.onNodeWithText(checkNotNull(person.fingerprint).groupedID()).assertExists()
        }
        val verified = previewCall().second
        compose.runOnIdle { current.value = current.value.copy(members = verified.members) }
        compose.onNodeWithText(label(R.string.current_playback)).assertExists()
        compose.onNode(hasText("阿青", substring = true) and hasAnyAncestor(isDialog())).assertDoesNotExist()
        compose.onNode(hasText("阿青", substring = true) and hasContentDescription(label(R.string.recipient_list))).assertDoesNotExist()
        val changed = verified.members.map { view ->
            if (view.author.entry != sender.entry) view else {
                val p = view.person.copy(entry = "45".repeat(32))
                val user = checkNotNull(session.signed)
                MemberView(p, RoomAuthor.resolve(p, user.allowed.getValue(p.device),
                    Admission(checkNotNull(sample.room).id, owner.entry), user.ref,
                    user.profiles[p.account], user.friends, false), null)
            }
        }
        compose.runOnIdle { current.value = current.value.copy(members = changed) }
        compose.onNodeWithText(label(R.string.current_playback)).assertDoesNotExist()
        button(R.string.sas_start).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.listen_volume)).assertDoesNotExist()
        compose.onNodeWithText(sender.entry.groupedID()).assertExists()
        compose.onNodeWithText(total).assertExists()
    }

    @Test fun sentAttachmentAndTransferListBothShowOriginalDevicesAfterMembersLeave() {
        val (session, sample) = previewCall(verified = false)
        val message = sample.chat.messages.single { it.attachment != null }
        val solo = sample.copy(members = sample.members.take(1), chat = ChatState(listOf(message)))
        display { host, model -> RoomScreen(host, session, solo, model, true, {}, {}) }
        val details = hasContentDescription(label(R.string.message_details))
        fun checkDetails() {
            compose.onNodeWithText(compose.activity.getString(R.string.message_recipients, 2)).performScrollTo().performClick()
            compose.onNodeWithText(label(R.string.current_playback)).assertDoesNotExist()
            for (recipient in message.scope.recipients) {
                expandIdentity(recipient)
                compose.onNodeWithText(recipient.entry.groupedID()).performScrollTo().assertIsDisplayed()
            }
            button(R.string.close).performClick()
        }
        compose.onNode(details).performClick()
        checkDetails()
        compose.onNodeWithContentDescription(label(R.string.transfers)).performClick()
        compose.onNode(details and hasAnyAncestor(isDialog())).performScrollTo().performClick()
        checkDetails()
    }

    @Test fun uploadCompletionDismissesTheConfirmationForThatFile() {
        val (session, sample) = previewCall()
        val live = mutableStateOf(sample)
        val row = checkNotNull(sample.files.upload)
        display { host, model -> RoomScreen(host, session, live.value, model, true, {}, {}) }
        compose.onNodeWithContentDescription(label(R.string.transfers)).performClick()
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
        val slot = IdentitySlot(me.account, me.id, me.fingerprint, null, false, name = "Nimbus")
        val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
        val ready = state.copy(site = site, connected = true, signed = null,
            accounts = listOf(AccountChoice(me.account, slot, null)), selected = me.account)
        display { activity, model -> Welcome(activity, ready, model) {} }
        button(R.string.unlock_sign_in).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.sign_in_effect)).assertExists()
        compose.onNodeWithText(label(R.string.auto_sign_in_next_time)).assertIsOn()
        button(R.string.cancel).performClick()
        compose.onNodeWithText(label(R.string.sign_in_effect)).assertDoesNotExist()
    }

    @Test fun chatBubblesWrapTheirTextAndAlignOnlyOnTheSenderSide() {
        val (session, sample) = previewCall()
        val own = sample.chat.messages.first { it.own }.scope
        val peer = sample.chat.messages.first { !it.own }.scope
        val received = listOf("听到了吗？", "听听这里的风声", "嗯").map { ChatMessage(peer, it, Delivery.Received) }
        val sent = listOf("海边的风", "海边的风吹过来了", "好").map { ChatMessage(own, it, Delivery.Sent) }
        val messages = received + sent
        val call = sample.copy(chat = ChatState(messages), files = FilePanel())
        display { host, model -> RoomScreen(host, session, call, model, true, {}, {}) }
        for (group in listOf(received, sent)) {
            val boxes = group.map { compose.onNodeWithText(it.text).assertIsDisplayed().fetchSemanticsNode().boundsInRoot }
            assertTrue(boxes[1].width > boxes[0].width && boxes[0].width > boxes[2].width)
            val edges = boxes.map { if (group.first().own) it.right else it.left }
            edges.drop(1).forEach { assertEquals(edges.first(), it, 1f) }
        }
        compose.onAllNodesWithText(label(R.string.sent)).assertCountEquals(1)
        compose.onNodeWithText(messages.last().text).performClick()
        compose.onNodeWithText(label(R.string.message_author)).assertIsDisplayed()
    }

    @Test fun verificationOverChatKeepsTheSameHistoryAndDraft() {
        val (session, sample) = previewCall()
        val own = sample.chat.messages.first { it.own }.scope
        val messages = List(40) { ChatMessage(own, "Post $it", Delivery.Sent) }
        val call = sample.copy(chat = ChatState(messages, draft = "Unsent", draftFor = sample.audience), files = FilePanel())
        var current by mutableStateOf(session)
        display { host, model ->
            RoomScreen(host, current, call, model, true, {}, {}, editComparison = { shown, note, hide ->
                current = current.copy(comparison = shown.copy(note = note, minimized = hide))
            })
        }
        compose.onNode(hasScrollToIndexAction()).performScrollToIndex(18)
        val anchor = compose.onNodeWithText(messages[21].text)
        val before = anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        compose.runOnIdle { current = session.copy(roomReview = session.roomChoices(call).first()) }
        button(R.string.sas_start).assertIsDisplayed()
        compose.onNodeWithText(messages[21].text, useUnmergedTree = true).assertExists()
        compose.runOnIdle { current = session.previewComparison(call) }
        button(R.string.sas_match).assertIsDisplayed()
        compose.onNodeWithText(messages[21].text, useUnmergedTree = true).assertExists()
        compose.onNode(hasSetTextAction()).assertTextContains("Private")
        button(R.string.minimize_verification).performClick()
        assertEquals(before, anchor.assertIsDisplayed().fetchSemanticsNode().boundsInRoot)
        compose.onNode(hasSetTextAction()).assertTextContains("Unsent")
    }

    @Test fun aNewlineAndTypingWhileVerificationIsOpenNeverSubmitTheDraft() {
        val (session, sample) = previewCall()
        val chat = sample.copy(chat = ChatState(draft = "review me"), files = FilePanel())
        val covered = mutableStateOf(false)
        display { host, model -> RoomScreen(host, session, chat, model, true, {}, {}, comparing = covered.value) }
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
        display { host, model -> RoomScreen(host, session, chat, model, true, {}, {}) }
        val field = compose.onNode(hasSetTextAction())
        field.performClick().assertIsFocused()
        compose.onNodeWithText(label(R.string.first_message)).performTouchInput { click() }
        field.assertIsNotFocused().assertTextContains("still here")
        compose.onNodeWithText(label(R.string.review_recipients)).assertDoesNotExist()
    }

    @Test fun cancellingANoteDropsTheEditOnlyForThatFriend() {
        val session = previewCall().first.copy(site = Site("https://example.test", "12".repeat(32), "13".repeat(48)), connected = true)
        display { _, model -> Friends(session, model) {} }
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

    @Test fun anAccountNoteAcceptsEightyCodePointsButRejectsInvalidLabels() {
        val friend = Friend(peer, "Blue jay")
        val session = state.copy(signed = user.copy(friends = FriendList(1, listOf(friend))))
        display { _, model -> Friends(session, model) {} }
        compose.onNodeWithText(friend.label).performClick()
        button(R.string.edit_note).performScrollTo().performClick()
        val input = compose.onNode(hasSetTextAction())
        for (invalid in listOf("", "云".repeat(81), "a\u2066")) {
            input.performTextReplacement(invalid)
            button(R.string.save).assertIsNotEnabled()
        }
        input.performTextReplacement("🍊".repeat(80))
        button(R.string.save).assertIsEnabled()
    }

    @Test fun waitingForThePeerKeepsAllDigitsAndPreventsDuplicateConfirmation() {
        val comparison = Comparison("0a".repeat(32), ComparisonKind.Authorize, SystemClock.elapsedRealtime() + 120_000,
            step = ComparisonStep.Confirming, code = "0682-0059-0712", peer = peer)
        display { _, model -> CompareDevices(state.copy(comparison = comparison, busy = Operation.Confirming), model) }
        listOf("0 6 8 2", "0 0 5 9", "0 7 1 2").forEachIndexed { index, digits ->
            val group = compose.activity.getString(R.string.sas_group, index + 1)
            compose.onNodeWithContentDescription("$group, $digits").assertIsDisplayed()
        }
        button(R.string.numbers_match).assertDoesNotExist()
        button(R.string.approve_device).assertDoesNotExist()
        button(R.string.cancel).assertIsEnabled()
    }

    @Test fun changingAnAudioPresetLocksBothWaysBack() {
        val sample = previewCall().second.copy(micOn = true, micRequested = true)
        val changing = mutableStateOf(true)
        var exits = 0
        display { _, _ ->
            Column {
                androidx.compose.foundation.layout.Box(Modifier.weight(1f)) {
                    AudioSettingsForm(AudioState(changingPreset = changing.value), sample, { exits++ })
                }
                ReturnToCall(sample, true, navigationEnabled = !changing.value) { exits++ }
            }
        }
        val back = compose.onNodeWithContentDescription(label(R.string.back))
        val shortcut = button(R.string.back_to_room)
        back.assertIsNotEnabled()
        shortcut.assertIsNotEnabled()
        compose.runOnIdle { compose.activity.onBackPressedDispatcher.onBackPressed() }
        compose.runOnIdle { check(exits == 0); changing.value = false }
        shortcut.assertIsEnabled()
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
        val keyFile = SavedBackupFile(android.net.Uri.parse("content://example.org/Nimbus.chirpkey"), "Nimbus_Android.chirpkey")
        val passFile = SavedBackupFile(android.net.Uri.parse("content://example.org/Nimbus.txt"), "Nimbus_Android.txt")
        val form = SetupState(me, application, keyFile = keyFile, passwordFile = passFile, checked = true, replacing = null)
        val existing = AccountChoice(peer.account, IdentitySlot(peer.account, peer.id, peer.fingerprint, null, false), null)
        val staged = IdentitySlot(me.account, me.id, me.fingerprint, application, true)
        val ready = state.copy(signed = null, accounts = listOf(existing), selected = existing.id)
        val page = mutableStateOf(ready.copy(setup = form))
        var exits = 0
        display { activity, model -> Setup(activity, true, page.value, model) { exits++ } }
        compose.onNodeWithText(label(R.string.backup_ready_title)).assertExists()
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
        button(R.string.join_room).performScrollTo().assertIsDisplayed()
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
        checkAbove(R.string.login_restored, button(R.string.back_to_room))
        checkAbove(R.string.login_restored, compose.onNodeWithText(label(R.string.friends_tab)))
        compose.runOnIdle { state.value = home.copy(openedEntry = active.entryID, notice = Success.Forgotten) }
        checkAbove(R.string.forgotten_devices, compose.onNodeWithContentDescription(label(R.string.leave_action)))
        compose.onNodeWithContentDescription(label(R.string.room_chat)).performClick()
        compose.runOnIdle { state.value = home.copy(openedEntry = active.entryID, notice = Success.Updated) }
        checkAbove(R.string.updated, compose.onNodeWithContentDescription(label(R.string.send)))
        val newest = compose.onNodeWithText(active.chat.messages.last().text).assertIsDisplayed().fetchSemanticsNode()
        val feedback = compose.onNodeWithText(label(R.string.updated)).fetchSemanticsNode()
        check(newest.boundsInRoot.bottom < feedback.boundsInRoot.top) { "Feedback obscures the latest message" }
    }

    @Test fun onlyASystemInterruptionOffersManualResume() {
        val (home, sample) = previewCall()
        val call = mutableStateOf(sample)
        display { activity, model -> RoomScreen(activity, home, call.value, model, false, {}, {}) }
        compose.onNodeWithContentDescription(label(R.string.resume_audio)).assertDoesNotExist()
        compose.runOnIdle { call.value = sample.interrupted() }
        compose.onNodeWithText(label(R.string.resume_explain)).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.resume_audio)).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { call.value = call.value.copy(resumingAudio = true) }
        compose.onNodeWithContentDescription(label(R.string.resume_audio)).assertIsNotEnabled()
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
        val value = mutableStateOf(CallState(phase = CallPhase.Connected))
        display { _, _ ->
            value.value.permission?.let { ticket ->
                androidx.compose.runtime.key(ticket) {
                    CallPermission(host, ticket, { value.value.permission === ticket }) { error("Obsolete result") }
                }
            }
        }
        for (interrupt in listOf<(CallState) -> CallState>(
            { it.withSystemMute(true).withSystemMute(false) }, { it.interrupted().copy(held = false) },
        )) {
            compose.runOnIdle { value.value = value.value.copy(permission = CallMicrophone.Permission("a", false)) }
            button(R.string.continue_label).assertIsDisplayed()
            compose.runOnIdle { value.value = interrupt(value.value) }
            button(R.string.continue_label).assertDoesNotExist()
        }
    }

    @Test fun aDelayedGrantCannotMoveToAnotherEntryAndDenialDoesNotLoop() {
        val host = compose.runOnIdle { RationaleHost().apply { rationale = false } }
        val registry = DelayedPermission()
        val first = CallMicrophone.Permission("a", true)
        val ticket = mutableStateOf<CallMicrophone.Permission?>(first)
        val results = mutableListOf<MicrophoneAccess>()
        display { _, _ ->
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides registry) {
                ticket.value?.let { active ->
                    androidx.compose.runtime.key(active) {
                        CallPermission(host, active, { ticket.value === active }) {
                            results.add(it)
                            ticket.value = null
                        }
                    }
                }
            }
        }
        compose.runOnIdle {
            check(registry.codes.size == 1)
            ticket.value = CallMicrophone.Permission("a", true)
        }
        compose.runOnIdle {
            check(registry.codes.size == 2 && registry.codes.distinct().size == 2)
            host.granted = true
            registry.activityResultRegistry.dispatchResult(registry.codes.first(), true)
        }
        compose.runOnIdle {
            check(results.isEmpty())
            host.granted = false
            host.rationale = true
            registry.activityResultRegistry.dispatchResult(registry.codes.last(), false)
        }
        compose.runOnIdle {
            check(results == listOf(MicrophoneAccess.Denied))
            ticket.value = CallMicrophone.Permission("b", true)
        }
        compose.runOnIdle {
            check(results.size == 2 && results.last() == MicrophoneAccess.Denied && registry.codes.size == 2)
            ticket.value = CallMicrophone.Permission("b", false)
        }
        button(R.string.continue_label).performClick()
        compose.runOnIdle {
            host.rationale = false
            registry.activityResultRegistry.dispatchResult(registry.codes.last(), false)
        }
        compose.runOnIdle {
            check(results.last() == MicrophoneAccess.Settings && registry.codes.size == 3)
            ticket.value = CallMicrophone.Permission("c", true)
        }
        compose.runOnIdle {
            host.granted = true
            registry.activityResultRegistry.dispatchResult(registry.codes.last(), true)
        }
        compose.runOnIdle { check(results.last() == MicrophoneAccess.Granted && registry.codes.size == 4) }
    }

    @Test fun waitingCanOnlyWithdrawAndFormalConnectionCanCancelTheOpening() {
        val (session, sample) = previewCall()
        val value = mutableStateOf(sample.copy(phase = CallPhase.Securing, admitted = false,
            chatVisible = false, micOn = false, micRequested = false))
        display { activity, model -> RoomScreen(activity, session, value.value, model, false, {}, {}) }
        button(R.string.cancel_request).assertIsDisplayed()
        compose.onNodeWithContentDescription(label(R.string.unmute)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.cancel_microphone)).assertDoesNotExist()
        compose.runOnIdle { value.value = value.value.copy(admitted = true, micRequested = true, connectingMedia = true) }
        compose.onNodeWithContentDescription(label(R.string.cancel_microphone)).assertIsDisplayed().assertIsEnabled()
        compose.runOnIdle { value.value = value.value.copy(micChanging = true, chatVisible = true) }
        compose.onNodeWithContentDescription(label(R.string.cancel_microphone)).assertIsEnabled()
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

    @Test fun emptyFriendsDuringACallOnlyOffersAReturnToTheRoom() {
        val call = CallState(room, CallPhase.Connected, "21".repeat(32), chatVisible = true)
        display { activity, model -> ChirpApp(activity, state, call, model) }
        button(R.string.friends_tab).performClick()
        compose.onNodeWithText(label(R.string.trust_in_room)).assertIsDisplayed()
        button(R.string.browse_rooms).assertDoesNotExist()
        button(R.string.back_to_room).assertIsEnabled()
    }

    @Test fun theFriendsTabNeverOffersInboxOrDirectoryActions() {
        val guest = Profile(peer.account, "Invisible member", 1, null)
        val context = SasRoomContext(room.id, "12".repeat(32), "10".repeat(32), "11".repeat(32),
            peer.fingerprint, me.fingerprint)
        val invitation = Invitation("15".repeat(32), peer.account, peer.id, peer.fingerprint, context)
        val session = state.copy(signed = user.copy(profiles = user.profiles + (peer.account to guest),
            lobby = user.lobby.copy(invitations = listOf(invitation))))
        display { activity, model -> ChirpApp(activity, session, CallState(), model) }
        button(R.string.friends_tab).performClick()
        compose.onNodeWithText(guest.name).assertDoesNotExist()
        compose.onNodeWithText("1").assertDoesNotExist()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(label(R.string.trust_explanation)).assertIsDisplayed()
        button(R.string.blacklist).performClick()
        compose.onNodeWithText(label(R.string.blacklist_empty)).assertIsDisplayed()
        button(R.string.verified_devices).performClick()
        button(R.string.browse_rooms).performClick()
        compose.onNodeWithText(label(R.string.browse_rooms)).assertDoesNotExist()
    }

    @Test fun aRequestCanBeCheckedWithoutSigningInAndConditionalLoginExplainsReplacement() {
        val site = Site("https://example.org", "12".repeat(32), "13".repeat(48))
        val old = IdentitySlot(me.account, me.id, me.fingerprint, null, false, name = "Nimbus")
        val form = ApplicationRecord("dc".repeat(32), null)
        val slot = IdentitySlot(me.account, peer.id, peer.fingerprint, form, true, name = "Nimbus")
        val approvedReceipt = Receipt(form.id, me.account, "Nimbus", peer.fingerprint, "recover", "approved")
        val key = checkNotNull(ReceiptKey.forSlot(site, slot))
        val request = state.copy(signed = null, site = site, connected = true,
            accounts = listOf(AccountChoice(me.account, old, slot)), selected = me.account)
        val current = mutableStateOf(request)
        display { activity, model -> Welcome(activity, current.value, model) {} }
        button(R.string.check_status).performScrollTo().assertIsEnabled()
        button(R.string.use_active).performScrollTo().assertIsEnabled()
        compose.runOnIdle { current.value = request.copy(receipts = mapOf(key to approvedReceipt)) }
        button(R.string.unlock_sign_in).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.active_identity_notice)).assertExists()
        button(R.string.cancel).performClick()
        compose.runOnIdle { current.value = request.copy(missing = slot) }
        button(R.string.retry_original).performScrollTo().assertIsEnabled()
        compose.runOnIdle { current.value = request.copy(accountsUnavailable = true, attempt = PairingAttempt(me.account, peer.id)) }
        button(R.string.reread_accounts).performScrollTo().assertIsEnabled()
        button(R.string.use_active).assertDoesNotExist()
        button(R.string.account_actions).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.check_pairing)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.add_account_title)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.first_visit_help)).assertDoesNotExist()
        button(R.string.register_new_account).assertDoesNotExist()
    }

    @Test fun aReminderFailureStillShowsTheVerifiedDeviceListAndAllowsReview() {
        val own = RegisteredDevice(me.account, "Nimbus", me.id, me.fingerprint, false, false)
        val second = own.copy(id = peer.id, fingerprint = peer.fingerprint)
        val value = state.copy(devices = listOf(own, second), issuedUnavailable = true)
        display { activity, model -> Devices(activity, value, model) {} }
        compose.onNodeWithText(label(R.string.issued_unavailable)).performScrollTo().assertIsDisplayed()
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onNodeWithText(label(R.string.this_device)).assertDoesNotExist()
        button(R.string.site_devices).performScrollTo().assert(hasStateDescription(label(R.string.settings_collapsed))).performClick()
        compose.onNodeWithText(label(R.string.this_device)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.device_fingerprint)).assertDoesNotExist()
        compose.onAllNodesWithText(label(R.string.details)).onLast().performScrollTo().performClick()
        button(R.string.revoke).performScrollTo().assertIsEnabled()
    }

    @Test fun aHoldAllowsManualResumeAndAMutedPresetWithoutChangingTheRoute() {
        val call = mutableStateOf(previewCall().second.interrupted())
        val audio = mutableStateOf(AudioState(preset = AudioPreset.RNNoise))
        val changes = mutableListOf<AudioPreset>()
        display { _, _ ->
            AudioSettingsForm(audio.value, call.value, {}, change = { preset, _, _ -> changes.add(preset) })
        }
        button(R.string.audio_resume_call).performScrollTo().assertIsEnabled()
        compose.runOnIdle { check(call.value.held && !call.value.wantsMic && !call.value.canChangeOutput) }
        compose.onNodeWithText(label(R.string.preset_webrtc)).performScrollTo().performClick()
        button(R.string.apply_preset).performScrollTo().assertIsEnabled().performClick()
        compose.runOnIdle {
            check(changes == listOf(AudioPreset.WebRTC))
            call.value = call.value.copy(phase = CallPhase.Securing, held = false)
        }
        button(R.string.apply_preset).assertIsNotEnabled()
        compose.runOnIdle { call.value = call.value.copy(phase = CallPhase.Leaving) }
        button(R.string.audio_resume_call).assertDoesNotExist()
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

    @Test fun freeSpaceKeepsEmptyResultsOverFriendsAndOpensTheListOnlyWhenEligible() {
        val row = SeenDevice(peer.account, peer.id, peer.fingerprint)
        var usage = TrustUsage(0, 2048, emptyList())
        display { _, model -> Friends(state, model, loadUsage = { it(usage) }) {} }
        button(R.string.manage_seen).performClick()
        val dialog = hasAnyAncestor(isDialog())
        compose.onNode(hasText(label(R.string.no_seen)) and dialog).assertIsDisplayed()
        compose.onNode(hasText("2 KiB") and dialog).assertIsDisplayed()
        compose.onNode(hasText("0 B") and dialog).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.verified_devices)).assertExists()
        compose.onNodeWithText(label(R.string.select_seen)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.close)).performClick()
        compose.runOnIdle { usage = TrustUsage(0, 2048, listOf(row), reclaimable = 174) }
        button(R.string.manage_seen).performClick()
        compose.onNode(isDialog()).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.select_seen)).assertIsDisplayed()
        compose.onNodeWithText("2 KiB").assertIsDisplayed()
        compose.onNodeWithText("174 B").assertIsDisplayed()
        compose.onNode(isToggleable()).assertIsOff()
    }

    @Test fun cleanupRequiresSelectionAndReviewAndDropsAnExpiredSelection() {
        val row = SeenDevice(peer.account, peer.id, peer.fingerprint)
        val usage = TrustUsage(0, 200, listOf(row), reclaimable = 174)
        val session = mutableStateOf(state)
        var submitted: ForgetPreview? = null
        val preview = ForgetPreview(0, listOf(row), 174, setOf(peer.account))
        display { _, _ ->
            ManageSeen(session.value, usage, { version, selection, show ->
                assertEquals(0L, version)
                assertEquals(listOf(row), selection)
                show(preview)
            }, { submitted = it }) {}
        }
        val confirm = compose.onNodeWithText(compose.activity.getString(R.string.confirm_forget, 1))
        val empty = compose.onNodeWithText(compose.activity.getString(R.string.review_seen, 0))
        val review = compose.onNodeWithText(compose.activity.getString(R.string.review_seen, 1))
        empty.assertIsNotEnabled()
        confirm.assertDoesNotExist()
        compose.onNode(isToggleable()).assertIsOff().performScrollTo().performClick()
        review.assertIsEnabled().performClick()
        compose.onNodeWithText(compose.activity.getString(R.string.released_bytes, 174)).assertIsDisplayed()
        compose.onNodeWithText(compose.activity.getString(R.string.forget_root, 1)).assertExists()
        assertTrue(submitted == null)
        compose.runOnIdle { session.value = state.copy(failure = ClientFailure("TRUST_CHANGED")) }
        confirm.assertDoesNotExist()
        compose.runOnIdle { session.value = state }
        empty.assertIsNotEnabled()
        compose.onNode(isToggleable()).assertIsOff().performClick()
        review.performClick()
        confirm.performClick()
        compose.runOnIdle { assertTrue(submitted === preview) }
    }

    @Test fun verifiedDevicesCollapseByAccountAndBlockedDevicesAreReadOnly() {
        val other = peer.copy(id = "42".repeat(32), fingerprint = "43".repeat(48))
        val note = "Private"
        val profile = Profile(peer.account, "Site name", 1, null)
        val session = state.copy(signed = user.copy(profiles = user.profiles + (peer.account to profile),
            friends = FriendList(5, listOf(Friend(peer, note, "android"), Friend(other, note, "windows"))),
            blocked = mapOf(other.id to BlockedDevice(other, false, true))))
        display { _, model -> Friends(session, model) {} }
        compose.onNodeWithText(compose.activity.getString(R.string.friend_count, 1, 2)).assertExists()
        compose.onNodeWithText("Android").assertDoesNotExist()
        compose.onNodeWithText(compose.activity.getString(R.string.site_nickname, profile.name)).assertExists()
        compose.onNodeWithText(note).performClick()
        compose.onNodeWithText("Android").performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.authorized)).assertExists()
        compose.onNode(hasScrollToIndexAction()).performScrollToNode(hasText(other.fingerprint.groupedID()))
        compose.onNodeWithText(other.fingerprint.groupedID()).assertIsDisplayed()
        button(R.string.blacklist).performClick()
        compose.onNodeWithText(profile.name).performClick()
        compose.onNodeWithText(note).assertDoesNotExist()
        button(R.string.remove_trust).assertDoesNotExist()
        button(R.string.edit_note).assertDoesNotExist()
        compose.onNodeWithText(other.fingerprint.groupedID()).performScrollTo().assertIsDisplayed()
    }

    @Test fun aReviewIsAllowedBehindAMinimizedComparisonButNeverBehindTheDialogOrWithoutAPermit() {
        val (session, sample) = previewCall()
        val verification = Comparison("ca".repeat(32), ComparisonKind.Authorize, SystemClock.elapsedRealtime() + 120_000)
        val home = mutableStateOf(session.copy(comparison = verification))
        val activity = compose.activity
        val directory = java.io.File(activity.cacheDir, "android-protocol").apply { mkdirs() }
        val doc = java.io.File.createTempFile("review-", ".txt", directory)
        try {
            doc.writeText("Example")
            val uri = androidx.core.content.FileProvider.getUriForFile(activity, "${activity.packageName}.test-files", doc)
            val audience = checkNotNull(sample.audience)
            val selection = AttachmentSelection(java.util.UUID.randomUUID(), audience, checkNotNull(sample.entryID))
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
        val comparison = Comparison("ff".repeat(32), ComparisonKind.Authorize, SystemClock.elapsedRealtime() + 90_000)
        val value = mutableStateOf(initial.copy(comparison = comparison))
        display { activity, model -> Devices(activity, value.value, model) {} }
        compose.onNodeWithText(label(R.string.device_verification_pending)).assertIsDisplayed()
        button(R.string.refresh).assertIsEnabled()
        button(R.string.scan_qr).assertIsNotEnabled()
        button(R.string.site_devices).performScrollTo().performClick()
        compose.onAllNodesWithText(label(R.string.details)).onLast().performScrollTo().performClick()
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
        val join = button(R.string.join_room)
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
        join.assertIsNotEnabled()
        compose.onNodeWithContentDescription(label(R.string.password_show)).assertIsEnabled()
        val denied = request.copy(busy = null, failure = ClientFailure("CLIENT_ROOM_ENTRY_DENIED"))
        val message = compose.activity.resources.getStringArray(R.array.client_error_messages)
            .single { it.startsWith("CLIENT_ROOM_ENTRY_DENIED=") }.substringAfter('=')
        compose.runOnIdle { session.value = denied }
        compose.onNodeWithText(message).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(label(R.string.attention)).assertDoesNotExist()
        join.assertIsNotEnabled()
        compose.runOnIdle { session.value = denied.copy(failure = null) }
        compose.onNodeWithText(message).assertExists()
        password.performTextReplacement("corrected")
        compose.onNodeWithText(message).assertDoesNotExist()
        compose.runOnIdle { session.value = denied.copy(ticket = OperationTicket(room.copy(id = "another"))) }
        compose.onNodeWithText(label(R.string.attention)).assertIsDisplayed()
        compose.runOnIdle { session.value = state }
        compose.onNodeWithContentDescription(label(R.string.back)).performClick()
        compose.onNodeWithText(room.name).performClick()
        button(R.string.join_room).assertIsNotEnabled()
    }

    @Test fun rotationDetailsFollowTheNextRosterAndHideOutdatedReports() {
        val room = previewCall().second
        val now = SystemClock.elapsedRealtime()
        val wall = System.currentTimeMillis()
        val first = Rotation(1, "initial_connection", wall - 180000, wall - 180000, 180000, now + 60000, 3,
            null, null, 3, false, 0, 0, now, now + 120000)
        val state = mutableStateOf(room.copy(keys = KeySchedule(first, ScheduleMode.Confirmed)))
        display { _, _ -> CallInformation(state.value) {} }
        fun show(sample: Rotation, mode: ScheduleMode = ScheduleMode.Confirmed) = compose.runOnIdle {
            state.value = room.copy(keys = KeySchedule(sample, mode),
                phase = if (mode == ScheduleMode.Previous) CallPhase.Securing else CallPhase.Connected)
        }
        fun text(id: Int) = compose.onNodeWithText(label(id))
        fun count(id: Int, n: Int, total: Int) = compose.onNode(
            hasText(label(id)) and hasText(label(R.string.keys_report_count, n, total)))
        text(R.string.first_connection).assertIsDisplayed()
        text(R.string.keys_last).assertDoesNotExist()
        text(R.string.keys_ready_reports).assertDoesNotExist()
        show(first.copy(reason = "members_changed"))
        text(R.string.member_change).assertIsDisplayed()
        val joining = first.copy(number = 2, reason = "scheduled_rotation", switched = wall - 10000,
            candidate = "aa".repeat(32), kind = RoundKind.add, count = 4, ready = 2)
        show(joining)
        text(R.string.scheduled_rotation).assertIsDisplayed()
        text(R.string.keys_adding).assertIsDisplayed()
        count(R.string.keys_ready_reports, 2, 4).assertIsDisplayed()
        count(R.string.keys_accept_reports, 0, 4).assertIsDisplayed()
        val next = joining.copy(reason = "recovery", kind = RoundKind.rotate, count = 3, ready = 1)
        show(next)
        text(R.string.key_recovery).assertIsDisplayed()
        text(R.string.keys_preparing).assertIsDisplayed()
        show(next.copy(ready = 3))
        text(R.string.keys_ready).assertIsDisplayed()
        val verifying = next.copy(target = now, verifying = true, ready = 3, accepted = 2)
        show(verifying)
        text(R.string.keys_confirming).assertIsDisplayed()
        count(R.string.keys_ready_reports, 3, 3).assertIsDisplayed()
        count(R.string.keys_accept_reports, 2, 3).assertIsDisplayed()
        show(verifying.copy(accepted = 3))
        text(R.string.keys_confirmed).assertIsDisplayed()
        for (mode in listOf(ScheduleMode.UpdatingReports, ScheduleMode.Previous)) {
            show(verifying, mode)
            text(R.string.keys_updating).assertIsDisplayed()
            count(R.string.keys_ready_reports, 3, 3).assertDoesNotExist()
            count(R.string.keys_accept_reports, 2, 3).assertDoesNotExist()
        }
        show(verifying.copy(expires = now))
        text(R.string.keys_not_current).assertIsDisplayed()
        text(R.string.keys_last).assertDoesNotExist()
        text(R.string.keys_ready_reports).assertDoesNotExist()
    }

    @Test fun withdrawalReturnsToPreviewAndLeavingClosesEncryptionStatus() {
        val waiting = CallState(room, CallPhase.Joining, "11".repeat(32))
        val call = mutableStateOf(waiting)
        val session = mutableStateOf(state.copy(openedEntry = waiting.entryID))
        display { activity, model -> ChirpApp(activity, session.value, call.value, model) }
        compose.onNodeWithContentDescription(label(R.string.key_details)).assertIsDisplayed()
        compose.runOnIdle {
            session.value = state
            call.value = waiting.leaving()
        }
        compose.onNodeWithContentDescription(label(R.string.audio_settings)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.key_details)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.cancelling_join)).assertIsDisplayed()
        button(R.string.return_to_directory).assertIsEnabled()
        compose.runOnIdle { call.value = CallState(leftRoom = waiting.leaving().leftRoom) }
        compose.onNodeWithText(label(R.string.room_details)).assertExists()
        button(R.string.join_room).assertIsNotEnabled()
        val joined = waiting.copy(phase = CallPhase.Connected, entryID = "22".repeat(32), chatVisible = true)
        compose.runOnIdle { call.value = joined; session.value = state.copy(openedEntry = joined.entryID) }
        compose.onNodeWithContentDescription(label(R.string.key_details)).performClick()
        compose.onNodeWithText(label(R.string.key_details)).assertIsDisplayed()
        compose.runOnIdle { session.value = state; call.value = joined.leaving() }
        compose.onNodeWithText(label(R.string.key_details)).assertDoesNotExist()
        button(R.string.return_to_directory).assertIsDisplayed()
        compose.runOnIdle { call.value = CallState(leftRoom = joined.leaving().leftRoom) }
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.room_details)).assertDoesNotExist()
        compose.onNodeWithText(room.name).assertExists()
    }

    @Test fun anEndedCallDoesNotPullTheUserOutOfTheirChosenTabOrOpenALocalTest() {
        val call = mutableStateOf(CallState(room, CallPhase.Connected, "21".repeat(32), chatVisible = true))
        val connected = state.copy(site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48)), connected = true)
        display { activity, model -> ChirpApp(activity, connected, call.value, model) }
        compose.onNodeWithText(label(R.string.my_tab)).performClick()
        compose.onNodeWithText(label(R.string.audio_settings)).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertIsDisplayed()
        compose.runOnIdle { call.value = call.value.leaving() }
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.audio_settings)).performScrollTo().assertIsNotEnabled()
        compose.runOnIdle { call.value = CallState() }
        compose.onNodeWithText(label(R.string.audio_section_devices)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.local_test)).performScrollTo().assertIsDisplayed()
        compose.onNodeWithText(room.name).assertDoesNotExist()
        compose.runOnIdle { call.value = CallState(leftRoom = room.id) }
        compose.onNodeWithText(label(R.string.room_details)).assertDoesNotExist()
        button(R.string.my_tab).assertIsSelected()
    }

    @Test fun losingTheSourceClearsTheDestinationPassword() {
        val origin = room.copy(id = "friends", name = "Friends", passwordRequired = false)
        val source = CallState(origin, CallPhase.Connected, "51".repeat(32), admitted = true, chatVisible = true)
        val stage = mutableStateOf(source)
        val session = mutableStateOf(state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = listOf(origin, room)))))
        display { activity, model -> ChirpApp(activity, session.value, stage.value, model) }
        compose.onNodeWithText(room.name).performClick()
        val password = compose.onNode(hasText(label(R.string.room_password)) and hasSetTextAction())
        password.performScrollTo().performTextInput("a-passphrase")
        button(R.string.join_room).performScrollTo().assertIsEnabled().assert(hasStateDescription(room.name))
        compose.runOnIdle { stage.value = source.leaving() }
        password.assertDoesNotExist()
        compose.onNodeWithText(label(R.string.finish_request_first)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.leaving_room)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.switch_wait_for_release)).assertIsDisplayed()
        compose.runOnIdle { stage.value = CallState() }
        compose.onNodeWithText(label(R.string.switch_wait_for_release)).assertDoesNotExist()
        button(R.string.join_room).performScrollTo().assertIsNotEnabled().assert(hasStateDescription(room.name))
        compose.runOnIdle {
            session.value = session.value.copy(signed = user.copy(lobby = user.lobby.copy(
                rooms = listOf(origin, room.copy(name = "New studio")))))
        }
        button(R.string.join_room).assertIsNotEnabled()
    }

    @Test fun anAdmittedCallerLeavesTheRoomEvenBeforeTheFirstAudioPermit() {
        val entry = "52".repeat(32)
        val connecting = CallState(room, CallPhase.Securing, entry, admitted = true, connectingMedia = true)
        val stage = mutableStateOf(connecting)
        display { activity, model -> RoomScreen(activity, state, stage.value, model, false, {}, {}) }
        button(R.string.leave_action).assertIsEnabled()
        button(R.string.cancel_request).assertDoesNotExist()
        button(R.string.leave_action).performClick()
        compose.onNodeWithText(label(R.string.leave_room)).assertIsDisplayed()
        button(R.string.cancel).performClick()
        compose.runOnIdle { stage.value = connecting.copy(connectingMedia = false) }
        button(R.string.leave_action).assertIsEnabled()
        compose.runOnIdle { stage.value = connecting.leaving() }
        compose.onNodeWithText(label(R.string.leaving_room)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.cancelling_join)).assertDoesNotExist()
        compose.runOnIdle { check(stage.value.leftRoom == room.id) }
    }

    @Test fun fullAndReservedRoomsRemainVisibleWithoutFiltersOrIdentifiers() {
        val rooms = mutableStateOf(emptyList<LobbyRoom>())
        display { _, model ->
            Rooms(state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = rooms.value))), CallState(), model) {}
        }
        compose.onNodeWithText(label(R.string.rooms_empty)).assertExists()
        button(R.string.refresh).assertIsEnabled()
        val full = room.copy(waiting = 10)
        val held = full.copy(id = "studio-2", hasPlace = true)
        compose.runOnIdle { rooms.value = listOf(full, held) }
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(0)
        compose.onAllNodes(isSelectable()).assertCountEquals(2) // Only the two room tiles.
        compose.onAllNodesWithText(label(R.string.room_full)).assertCountEquals(2)
        compose.onAllNodesWithText(room.name).assertCountEquals(2)
        compose.onNodeWithText(held.id, substring = true).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.place_reserved)).assertExists()
        compose.onNodeWithText(label(R.string.rooms_empty)).assertDoesNotExist()
    }

    @Test fun switchingBetweenDuplicateNamesShowsBothRolesAndTheLossWithoutIds() {
        val origin = room.copy(id = "studio-A")
        val call = CallState(origin, CallPhase.Connected, "51".repeat(32), admitted = true, chatVisible = true)
        val next = RoomSwitch(Admission(origin.id, checkNotNull(call.entryID)), room)
        val preview = state.copy(signed = user.copy(lobby = user.lobby.copy(rooms = listOf(origin, room))), switching = next)
        display { _, model -> SwitchPrompt(next, preview, call, model) }
        compose.onNodeWithText(compose.activity.getString(R.string.switch_source, origin.name)).assertExists()
        compose.onNodeWithText(compose.activity.getString(R.string.switch_target, room.name)).assertExists()
        compose.onNodeWithText(origin.id, substring = true).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.leave_effect)).assertExists()
        compose.onNodeWithText(label(R.string.join_microphone)).assertExists()
        button(R.string.join_room).assertIsEnabled()
    }

    @Test fun originalMemberOnlySeesJoiningAndAlwaysConfirmsAnEmptyCallExit() {
        val (original, active) = previewCall()
        val applicant = RoomMember("c5".repeat(32), "c6".repeat(32), "c7".repeat(32), false, null)
        val request = WaitingRequest(applicant, WaitingStatus.checking, emptyList(), SystemClock.elapsedRealtime() + 10_000, true)
        val session = original.copy(signed = checkNotNull(original.signed).copy(admin = false))
        val call = active.copy(admitted = true, waiting = listOf(request), files = FilePanel(), chat = ChatState())
        display { activity, model -> RoomScreen(activity, session, call, model, false, {}, {}) }
        compose.onNodeWithText(label(R.string.someone_joining)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.manage_waiting)).assertDoesNotExist()
        compose.onNodeWithText(label(R.string.place_expiry)).assertDoesNotExist()
        compose.onNodeWithContentDescription(label(R.string.leave_action)).performClick()
        compose.onNodeWithText(label(R.string.leave_room)).assertIsDisplayed()
        button(R.string.cancel).performClick()
        compose.onNodeWithText(label(R.string.leave_room)).assertDoesNotExist()
    }

    @Test fun savedLoginCardShowsFallbackAndSwitchesBetweenSavedAndSiteChooser() {
        val firstSite = Site("https://alpha.example.org", "12".repeat(32), "13".repeat(48))
        val secondSite = Site("https://beta.example.org", "14".repeat(32), "15".repeat(48))
        val slot = IdentitySlot(me.account, me.id, me.fingerprint, null, false, name = "Nimbus")
        val savedLogin = SavedLogin(firstSite, slot, autoSignIn = false, avatarRevision = null, avatarPng = null)
        val live = mutableStateOf(state.copy(
            signed = null,
            sites = listOf(firstSite, secondSite),
            lastLogin = savedLogin,
            choosingSite = false,
        ))
        display { activity, model -> Welcome(activity, live.value, model) {} }
        compose.onNodeWithText("Nimbus").assertIsDisplayed()
        compose.onNodeWithText(firstSite.authority).assertIsDisplayed()
        button(R.string.continue_saved_login).assertIsEnabled()
        button(R.string.switch_site_or_account).assertIsEnabled()

        // The site chooser keeps the saved servers alongside the QR and manual entry options.
        compose.runOnIdle { live.value = live.value.copy(choosingSite = true) }
        compose.onNodeWithText(label(R.string.back_to_saved_login)).assertExists()
        compose.onNodeWithText(label(R.string.recent_server)).assertExists()
        compose.onNodeWithText(firstSite.authority).assertExists()
        compose.onNodeWithText(label(R.string.other_servers)).performScrollTo().performClick()
        compose.onNodeWithText(secondSite.authority).performScrollTo().assertExists()
        button(R.string.scan_connection_qr).assertExists()
        button(R.string.enter_connection_code).assertExists()
        button(R.string.pair_choose_image).assertExists()
    }

    @Test fun deniedSavedLoginOffersManualConfirmationWithoutChangingServers() {
        val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
        val slot = IdentitySlot(me.account, me.id, me.fingerprint, null, false, name = "Nimbus")
        val live = mutableStateOf(state.copy(site = site, connected = true, signed = null,
            lastLogin = SavedLogin(site, slot, autoSignIn = true), selected = me.account,
            accounts = listOf(AccountChoice(me.account, slot, null)), failure = ClientFailure("SAVED_LOGIN_DENIED")))
        display { _, model ->
            live.value.savedSignInTarget?.let { saved ->
                LoginConfirmDialog(saved.site, saved.slot, live.value, model) { live.value = live.value.copy(failure = null) }
            }
        }
        compose.onNodeWithText(label(R.string.confirm_sign_in_title)).assertIsDisplayed()
        compose.onNodeWithText("Nimbus").assertExists()
        compose.onNodeWithText(site.authority).assertExists()
        compose.onNodeWithText(label(R.string.sign_in_effect)).assertExists()
        compose.onNodeWithText(label(R.string.auto_sign_in_next_time)).assertIsOn()
        button(R.string.cancel).performClick()
        button(R.string.sign_in).assertDoesNotExist()
    }

    @Test fun firstAccountEmphasizesRegistrationAndReturningPreservesOptOutOnLoginDialog() {
        val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
        val slot = IdentitySlot(me.account, me.id, me.fingerprint, null, false, name = "Nimbus")
        val otherSlot = IdentitySlot(peer.account, peer.id, peer.fingerprint, null, false, name = "Cirrus")
        val optedOut = SavedLogin(site, slot, autoSignIn = false)
        val live = mutableStateOf(state.copy(site = site, connected = true, signed = null, accounts = emptyList()))
        display { activity, model -> Welcome(activity, live.value, model) {} }
        compose.onNodeWithText(label(R.string.add_account_title)).assertExists()
        button(R.string.register_new_account).assertIsEnabled()
        compose.onNodeWithText(label(R.string.already_have_account)).assertExists()
        compose.onNodeWithText(label(R.string.pair_this)).assertExists()
        compose.onNodeWithText(label(R.string.recover)).assertExists()

        // Returning screen prioritizes last login, preserves opt-out for saved identity, and defaults ON for other identity.
        compose.runOnIdle {
            live.value = live.value.copy(
                lastLogin = optedOut,
                accounts = listOf(AccountChoice(peer.account, otherSlot, null), AccountChoice(me.account, slot, null)),
                selected = me.account,
            )
        }
        compose.onNodeWithText(label(R.string.last_sign_in_badge)).assertExists()
        // First unlock button belongs to Nimbus (prioritized as last login), whose opt-out is preserved.
        compose.onAllNodes(hasText(label(R.string.unlock_sign_in)) and hasClickAction()).onFirst().performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.auto_sign_in_next_time)).assertIsOff()
        button(R.string.cancel).performClick()
        // Second unlock button belongs to Cirrus (newly selected identity), which defaults to ON.
        compose.onAllNodes(hasText(label(R.string.unlock_sign_in)) and hasClickAction()).onLast().performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.auto_sign_in_next_time)).assertIsOn()
        button(R.string.cancel).performClick()
    }

    @Test fun registrationFlowWarnsBeforePasswordFileHandlesLostPasswordAndCountsDownBeforeSubmit() {
        val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
        val application = ApplicationRecord("1a".repeat(32), "Nimbus")
        val keyFile = SavedBackupFile(android.net.Uri.parse("content://example.org/Nimbus.chirpkey"), "Nimbus_Android.chirpkey")
        val passFile = SavedBackupFile(android.net.Uri.parse("content://example.org/Nimbus.txt"), "Nimbus_Android.txt")
        val draft = SetupState(me, application)
        val recheck = BackupRecheck()
        val holder = mutableStateOf(recheck)
        val live = mutableStateOf(state.copy(site = site, connected = true, signed = null, setup = null))
        display { activity, model -> Setup(activity, true, live.value, model, holder.value) {} }
        // Step 1: simplified to display name only (no manual password inputs).
        compose.onAllNodes(hasSetTextAction()).assertCountEquals(1)
        compose.onNodeWithText(site.authority).assertExists()
        button(R.string.make_backup).assertIsNotEnabled()
        compose.onNode(hasSetTextAction()).performTextInput("Nimbus")
        button(R.string.make_backup).assertIsEnabled()

        // Step 2: saving plain-text password prompts explicit risk warning first; saving only key keeps step 2 active.
        compose.runOnIdle {
            generateRecoveryPassword().using { pass -> recheck.bind(draft, pass) }
            live.value = live.value.copy(setup = draft.copy(keyFile = keyFile))
        }
        compose.onNodeWithText(label(R.string.save_both_before_verify)).performScrollTo().assertExists()
        button(R.string.save_password_file).performScrollTo().performClick()
        compose.onNodeWithText(label(R.string.password_export_warning_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.password_export_warning_detail)).assertExists()
        button(R.string.cancel).performClick()

        // Step 2 after losing temporary password (simulating Activity recreation before saving .txt): shows recovery banner.
        val recreated = BackupRecheck()
        compose.runOnIdle {
            recheck.clear()
            holder.value = recreated
        }
        compose.onNodeWithText(label(R.string.backup_password_lost_title)).assertIsDisplayed()
        button(R.string.restart_registration).assertIsEnabled()

        // Step 3 when provider lacks read-back capability: shows manual pickers and typed-password option.
        compose.runOnIdle {
            live.value = live.value.copy(setup = draft.copy(keyFile = keyFile, passwordFile = passFile, needsManualReadBack = true))
        }
        compose.onNodeWithText(label(R.string.provider_no_readback_notice)).assertExists()
        button(R.string.verify_selected_files).performScrollTo().assertIsNotEnabled()
        button(R.string.enter_saved_password_instead).performScrollTo().assertIsEnabled()

        // Step 4: shows both saved filenames, safekeeping warning, and 5-second countdown gating submit.
        compose.runOnIdle {
            live.value = live.value.copy(setup = draft.copy(keyFile = keyFile, passwordFile = passFile, checked = true))
        }
        compose.onNodeWithText("Nimbus_Android.chirpkey").assertExists()
        compose.onNodeWithText("Nimbus_Android.txt").assertExists()
        compose.onNodeWithText(label(R.string.keep_both_files_safe_title), substring = true).performScrollTo().assertExists()
        button(R.string.submit_registration).assertDoesNotExist()
        compose.waitUntil(8_000) {
            compose.onAllNodes(hasText(label(R.string.submit_registration)) and hasClickAction()).fetchSemanticsNodes().isNotEmpty()
        }
        button(R.string.submit_registration).performScrollTo().assertIsEnabled()
        recheck.close()
        recreated.close()
    }

    @Test fun pendingDiscardAndMissingResubmitDialogsShowRequiredWarnings() {
        val site = Site("https://example.test", "12".repeat(32), "13".repeat(48))
        val app = ApplicationRecord("dc".repeat(32), "Nimbus")
        val slot = IdentitySlot(me.account, me.id, me.fingerprint, app, pending = true, name = "Nimbus")
        val base = state.copy(site = site, connected = true, signed = null,
            accounts = listOf(AccountChoice(me.account, null, slot)), selected = me.account)
        val live = mutableStateOf(base.copy(missingResubmit = slot))
        display { activity, model -> Welcome(activity, live.value, model) {} }
        compose.onNodeWithText(label(R.string.application_not_received_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.retry_original_effect)).assertExists()

        // Pending registration discard shows error caution explaining permanent local loss & server non-withdrawal.
        compose.runOnIdle {
            live.value = base.copy(missingResubmit = null, discardReview = DiscardReview(site, slot, DiscardStatus.Pending))
        }
        compose.onNodeWithText(label(R.string.discard_registration_title)).assertIsDisplayed()
        compose.onNodeWithText(label(R.string.discard_pending_registration_warning)).assertExists()
        compose.onNodeWithText(label(R.string.keep_application)).assertExists()

        // Pending pairing pickup banner shows Collect / Discard actions.
        val pickup = PairingPickupSummary(me.account, peer.id, null)
        compose.runOnIdle { live.value = base.copy(discardReview = null, pickup = pickup) }
        compose.onNodeWithText(label(R.string.resume_pairing_title)).assertIsDisplayed()
        button(R.string.collect_certificate).assertIsEnabled()
        button(R.string.discard_pickup).assertIsEnabled()
    }

    @Test fun settingsGroupsThemeAndLicensesWorkBeforeAndAfterSignIn() {
        val app = compose.activity.application as ChirpApplication
        val originalTheme = kotlinx.coroutines.runBlocking { app.settings.themeModeFlow.first() }
        val signedOut = state.copy(signed = null, site = null, connected = false, choosingSite = true)
        val signedIn = state.copy(site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48)), connected = true)
        val live = mutableStateOf(signedOut)
        try {
            display { activity, model ->
                val observed by model.state.collectAsState()
                ChirpApp(activity, live.value.copy(themeMode = observed.themeMode), CallState(), model)
            }
            compose.onNodeWithContentDescription(label(R.string.settings)).performClick()
            compose.onNodeWithText(label(R.string.settings_general_login)).performScrollTo().assertIsDisplayed()
            for (id in listOf(R.string.dynamic_color, R.string.audio_settings, R.string.identity_details,
                R.string.storage_cache)) compose.onNodeWithText(label(id)).assertDoesNotExist()
            for (id in listOf(R.string.language, R.string.settings_support, R.string.log_management)) {
                compose.onNodeWithText(label(id)).performScrollTo().assertIsDisplayed()
            }
            compose.onNodeWithText(label(R.string.theme)).performScrollTo().performClick()
            compose.onNodeWithText(label(R.string.theme_dark)).performClick()
            compose.waitUntil(3_000) { kotlinx.coroutines.runBlocking { app.settings.themeModeFlow.first() } == ThemeMode.Dark }
            compose.onNodeWithText(label(R.string.open_source_licenses)).performScrollTo().performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("ChirpMLS", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(label(R.string.back)).performClick()
            compose.onNodeWithText(label(R.string.erase_all)).performScrollTo().assertIsDisplayed()

            compose.runOnIdle { live.value = signedIn }
            compose.onNodeWithText(label(R.string.my_tab)).performClick()
            button(R.string.erase_all).assertDoesNotExist()
            button(R.string.edit_profile).assertIsDisplayed()
            button(R.string.authorize_device).assertIsDisplayed()
            compose.onNodeWithText(label(R.string.dynamic_color)).performScrollTo().assert(isToggleable())
            compose.onNodeWithText(label(R.string.auto_sign_in_next_time)).assert(isToggleable())
                .assertTextContains(label(R.string.auto_sign_in_hint))
            val rows = listOf(R.string.settings_general_login, R.string.audio_settings, R.string.storage_cache,
                R.string.settings_support, R.string.identity_details, R.string.log_management)
            val positions = rows.map { compose.onNodeWithText(label(it)).getUnclippedBoundsInRoot().top }
            check(positions.zipWithNext().all { (a, b) -> a < b })
            button(R.string.audio_settings).performScrollTo().assertIsEnabled()
            button(R.string.storage_cache).performScrollTo().assertIsEnabled()
            button(R.string.identity_details).performScrollTo().assertTextContains(label(R.string.identity_details_hint)).performClick()
            button(R.string.close).performClick()
            compose.onNodeWithText(label(R.string.open_source_licenses)).performScrollTo().performClick()
            compose.onNodeWithText(label(R.string.license_rnnoise)).performClick()
            compose.waitUntil(5_000) {
                compose.onAllNodesWithText("Jean-Marc Valin", substring = true).fetchSemanticsNodes().isNotEmpty()
            }
            compose.onNodeWithContentDescription(label(R.string.back)).performClick()
            button(R.string.edit_profile).assertExists()
        } finally {
            kotlinx.coroutines.runBlocking { app.settings.saveThemeMode(originalTheme) }
        }
    }

    @Test fun adminRoomsSearchDistinguishesDuplicateNamesAndProtectsDefaultLobby() {
        val lobbyDefault = LobbyRoom("default-lobby", "Lobby", "", false, true, emptyList(), 0, false)
        val twinA = LobbyRoom("room-north", "Music", "Acoustic", false, false, emptyList(), 0, false)
        val twinB = LobbyRoom("room-south", "Music", "Strings", true, false, emptyList(), 0, false)
        val site = Site("https://voice.example.org", "12".repeat(32), "13".repeat(48))
        val adminUser = user.copy(
            admin = true,
            certificateExpiry = nowSeconds() + 90 * 86_400L,
            lobby = user.lobby.copy(rooms = listOf(lobbyDefault, twinA, twinB)),
        )
        val adminState = state.copy(
            site = site,
            connected = true,
            signed = adminUser,
            adminData = AdminData(true, Maintenance.Off, emptyList(), emptyList(), listOf(lobbyDefault, twinA, twinB)),
        )
        display { _, model ->
            var page by remember { mutableStateOf(AdminPage.Rooms) }
            AdministrationScreen(adminState, model, page) { page = it }
        }
        compose.onNode(hasText("room-north", substring = true) and !hasSetTextAction()).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText("room-south", substring = true) and !hasSetTextAction()).performScrollTo().assertIsDisplayed()
        compose.onNode(hasText(label(R.string.search_admin_rooms)) and hasSetTextAction())
            .performScrollTo().performTextReplacement("room-south")
        compose.onNode(hasText("room-south", substring = true) and !hasSetTextAction()).assertIsDisplayed()
        compose.onNode(hasText("room-north", substring = true) and !hasSetTextAction()).assertDoesNotExist()
        compose.onNode(hasText("room-south") and hasSetTextAction())
            .performTextReplacement("default-lobby")
        compose.onNode(hasText("default-lobby", substring = true) and !hasSetTextAction()).performClick()
        compose.onNodeWithText(label(R.string.delete_room)).assertDoesNotExist()
    }
}
