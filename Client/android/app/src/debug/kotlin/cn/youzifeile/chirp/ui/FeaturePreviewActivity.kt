package cn.youzifeile.chirp.ui

import android.os.Bundle
import android.os.SystemClock
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.lifecycle.viewmodel.compose.viewModel
import cn.youzifeile.chirp.ChirpApplication
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*

/** Debug only. Synthetic screens never start a clock check, login, room or device unlock. */
class FeaturePreviewActivity : ComponentActivity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        val screen = intent.getStringExtra("screen")
        val themeExtra = intent.getStringExtra("theme")
        val dynamic = intent.getBooleanExtra("dynamic", false)
        val app = application as ChirpApplication
        if (app.calls.admission != null) {
            finish()
            return
        }
        setContent {
            val model = viewModel { MainViewModel(app) }
            val dark = when (themeExtra) {
                "dark" -> true
                "light" -> false
                else -> isSystemInDarkTheme()
            }
            ChirpTheme(darkTheme = dark, dynamicColor = dynamic) {
                when (screen) {
                    "welcome" -> Welcome(this, MainState(busy = null, clock = ClockReading(ClockStatus.Ready)), model) {}
                    "rooms", "empty" -> Rooms(remember { example(screen == "empty") }, CallState(), model) {}
                    "account" -> Account(this, remember { previewAdmin() }, model, {}, manage = {})
                    "settings" -> LocalPreferences(this, MainState(busy = null, clock = ClockReading(ClockStatus.Ready)), model, {}, ::finish)
                    "profile" -> EditProfile(this, remember { previewCall().first }, model, ::finish)
                    "devices" -> Devices(this, remember { previewAdmin() }, model, ::finish)
                    "admin" -> {
                        val initial = when (intent.getStringExtra("tab")) {
                            "members" -> AdminPage.Members
                            "rooms" -> AdminPage.Rooms
                            "site" -> AdminPage.Site
                            else -> AdminPage.Requests
                        }
                        var tab by rememberSaveable { mutableStateOf(initial) }
                        AdministrationScreen(remember { previewAdmin() }, model, tab) { tab = it }
                    }
                    "licenses" -> LicensesScreen(::finish)
                    "call", "chat", "verify", "minimized" -> {
                        val (original, call) = remember { previewCall(longName = screen == "verify") }
                        var state by remember {
                            mutableStateOf(if (screen == "verify" || screen == "minimized")
                                original.previewComparison(call, minimized = screen == "minimized") else original)
                        }
                        var chat by rememberSaveable { mutableStateOf(screen == "chat") }
                        var audio by rememberSaveable { mutableStateOf(false) }
                        BackHandler(chat && !audio) { chat = false }
                        if (audio) AudioSettings(this, call, model) { audio = false }
                        else RoomScreen(this, state, call, model, chat, navigate = { page ->
                            when (page) {
                                Page.Chat -> chat = true
                                Page.Call -> chat = false
                                Page.Audio -> audio = true
                                else -> finish()
                            }
                        }, back = { if (chat) chat = false else finish() }, editComparison = { shown, note, hide ->
                            state = state.copy(comparison = shown.copy(note = note, minimized = hide))
                        })
                    }
                    "storage" -> StorageSettings(model, ::finish)
                    else -> AudioSettings(this, CallState(), model, ::finish)
                }
            }
        }
    }

    private fun example(empty: Boolean): MainState {
        val (sample, _) = previewCall()
        val signed = checkNotNull(sample.signed)
        val rooms = if (empty) emptyList() else listOf(
            signed.lobby.rooms.first().copy(hasPlace = false, waiting = 1, members = signed.lobby.rooms.first().members.drop(1)),
            LobbyRoom("studio", "Studio", "Design critique", true, false, emptyList(), 0, false),
        )
        return sample.copy(signed = signed.copy(lobby = signed.lobby.copy(rooms = rooms)))
    }

    private fun previewAdmin(): MainState {
        val (sample, _) = previewCall()
        val signed = checkNotNull(sample.signed)
        val me = signed.ref
        val peer = signed.friends.entries.first().ref
        val devices = listOf(
            RegisteredDevice(me.account, "Nimbus", me.id, me.fingerprint, false, false),
            RegisteredDevice(me.account, "Nimbus", "de".repeat(32), "df".repeat(48), false, false),
            RegisteredDevice(peer.account, "Cirrus", peer.id, peer.fingerprint, false, false),
        )
        val rooms = listOf(
            signed.lobby.rooms.first(),
            LobbyRoom("studio-a", "Studio", "Main live room", true, false, emptyList(), 0, false),
            LobbyRoom("studio-b", "Studio", "Secondary acoustic booth", false, false, emptyList(), 0, false),
        )
        val requests = listOf(
            Receipt("dc".repeat(32), "ab".repeat(32), "听雨", "ae".repeat(48), "register", "pending"),
        )
        return sample.copy(
            signed = signed.copy(
                admin = true,
                certificateExpiry = nowSeconds() + 14 * 86_400L,
                lobby = signed.lobby.copy(rooms = rooms),
            ),
            devices = devices.take(2),
            adminData = AdminData(true, Maintenance.Off, requests, devices, rooms),
        )
    }
}

/** Synthetic profiles, message authors and progress for offline layout checks. No attachment keys or file I/O. */
internal fun previewCall(verified: Boolean = true, longName: Boolean = false): Pair<MainState, CallState> {
    val identities = listOf(
        DeviceRef("01".repeat(32), "11".repeat(2592), "21".repeat(32), "31".repeat(48)),
        DeviceRef("02".repeat(32), "12".repeat(2592), "22".repeat(32), "32".repeat(48)),
        DeviceRef("03".repeat(32), "13".repeat(2592), "23".repeat(32), "33".repeat(48)),
    )
    val names = if (longName) listOf("Nimbus", "海边录音 Studio ".repeat(6).trimEnd(), "小满")
        else if (verified) listOf("Nimbus", "Cirrus", "小满") else List(3) { "Nimbus" }
    val profiles = identities.mapIndexed { i, ref -> Profile(ref.account, names[i], 1, null) }
    val friends = if (verified) listOf(Friend(identities[1], if (longName) names[1] else "阿青"), Friend(identities[2], "小满")) else emptyList()
    val people = identities.mapIndexed { i, ref ->
        RoomMember("4$i".repeat(32), ref.account, ref.id, true, "5$i".repeat(32), if (i == 1) "windows" else "android")
    }
    val room = LobbyRoom("friends", "暮色电台", "周末一起听歌", false, true,
        people.mapIndexed { i, p -> RoomPerson(p.entry, p.account, names[i]) }, 0, true)
    val lobby = Lobby(profiles[0], listOf(room), emptyList(), Maintenance.Off)
    val site = Site("https://voice.example.org", "aa".repeat(32), "ab".repeat(48))
    val state = MainState(busy = null, site = site, clock = ClockReading(ClockStatus.Ready), signed = SignedIn(
        identities[0], false, lobby, profiles.associateBy { it.id }, identities.associateBy { it.id },
        FriendList(1, friends), null))
    val roster = RoomRoster("aa".repeat(32), "bb".repeat(32), Admission(room.id, people[0].entry), identities[0],
        people, profiles.associateBy { it.id }, FriendList(1, friends), emptyMap()) { p -> identities.single { it.id == p.device } }
    val audience = roster.audience
    val authors = roster.authors
    val scopes = people.map { roster.message(it.entry) }
    val security = RoomSecurity(SecurityLevel.Limited,
        SecurityScope(room.id, audience.session, roster.place.entry, 4), memberCount = 3,
        mine = people.drop(1).map { SecurityPair(roster.place.entry, it.entry,
            if (verified) PairStatus.Complete else PairStatus.CheckDevice) },
        others = listOf(SecurityPair(people[1].entry, people[2].entry, PairStatus.Incomplete)))
    val file = AttachmentInfo(audience, "66".repeat(16), room.id, people[0].entry,
        "周末歌单.pdf", "application/pdf", 1_842_176L, "77".repeat(48), false)
    val transfer = TransferState(file, scopes[0], TransferPhase.Sending, progress = 62)
    val chat = ChatState(listOf(
        ChatMessage(scopes[1], "这周想听点什么？", Delivery.Received),
        ChatMessage(scopes[2], "从上次录的那段海浪声开始吧。", Delivery.Received),
        ChatMessage(scopes[0], "好，我把歌单发过来。", Delivery.Sent),
        ChatMessage(scopes[0], "", Delivery.Sent, file),
        ChatMessage(scopes[1], "耳机戴好了 🎧", Delivery.Received),
    ), unread = 1)
    return state to CallState(room, CallPhase.Connected, people[0].entry,
        members = people.mapIndexed { i, p -> MemberView(p, authors[i], RoomAudioStatus(i == 1, true)) },
        admitted = true, chatVisible = true, chat = chat, speaking = setOf(people[1].entry), audience = audience,
        security = security, permitUntil = SystemClock.elapsedRealtime() + 120_000,
        verificationTargets = people.indices.drop(1).map { i ->
            RoomVerification(site, room.id, audience.session, people[0].entry, people[i].entry,
                identities[0], identities[i], checkNotNull(state.signed).verificationLogin)
        },
        files = FilePanel(mapOf(file.id to transfer), senderBusy = true, upload = transfer))
}

internal fun MainState.previewComparison(call: CallState, minimized: Boolean = false): MainState {
    val choice = roomChoices(call).first()
    return copy(comparison = Comparison("6b".repeat(32), ComparisonKind.Friend, SystemClock.elapsedRealtime() + 120_000,
        step = ComparisonStep.Compare, code = "0042-0900-0007", peer = choice.target.peer, room = choice,
        note = "Private", minimized = minimized))
}

internal fun Pair<MainState, CallState>.previewRoster(): RoomRoster {
    val call = second
    val user = checkNotNull(first.signed)
    val audience = checkNotNull(call.audience)
    return RoomRoster(audience.sid, audience.session, Admission(checkNotNull(call.room).id, checkNotNull(call.entryID)),
        user.ref, call.members.map { it.person }, user.profiles, user.friends, emptyMap()) { user.allowed[it.device] }
}
