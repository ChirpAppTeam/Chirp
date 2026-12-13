package cn.youzifeile.chirp.ui

import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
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
        val app = application as ChirpApplication
        if (app.calls.admission != null) {
            finish()
            return
        }
        setContent {
            val model = viewModel { MainViewModel(app) }
            ChirpTheme {
                when (screen) {
                    "welcome" -> Welcome(this, MainState(busy = null, clock = ClockReading(ClockStatus.Ready)), model) {}
                    "rooms", "empty" -> Rooms(remember { example(screen == "empty") }, CallState(), model) {}
                    "call", "chat" -> {
                        val (state, call) = remember { previewCall() }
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
                        }, back = { if (chat) chat = false else finish() })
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
}

/** Synthetic profiles, message authors and progress for offline layout checks. No attachment keys or file I/O. */
internal fun previewCall(): Pair<MainState, CallState> {
    val identities = listOf(
        DeviceRef("01".repeat(32), "11".repeat(2592), "21".repeat(32), "31".repeat(48)),
        DeviceRef("02".repeat(32), "12".repeat(2592), "22".repeat(32), "32".repeat(48)),
        DeviceRef("03".repeat(32), "13".repeat(2592), "23".repeat(32), "33".repeat(48)),
    )
    val names = listOf("Nimbus", "Cirrus", "小满")
    val profiles = identities.mapIndexed { i, ref -> Profile(ref.account, names[i], 1, null) }
    val friends = listOf(Friend(identities[1], "阿青"), Friend(identities[2], "小满"))
    val authors = identities.mapIndexed { i, ref -> RoomAuthor(ref.account, friends.getOrNull(i - 1)) }
    val people = identities.mapIndexed { i, ref ->
        RoomMember("4$i".repeat(32), ref.account, ref.id, true, "5$i".repeat(32))
    }
    val room = LobbyRoom("friends", "暮色电台", "周末一起听歌", false, true,
        people.mapIndexed { i, p -> RoomPerson(p.entry, p.account, names[i]) }, 0, true)
    val lobby = Lobby(profiles[0], listOf(room), emptyList(), Maintenance.Off)
    val state = MainState(busy = null, clock = ClockReading(ClockStatus.Ready), signed = SignedIn(
        identities[0], false, lobby, profiles.associateBy { it.id }, identities.associateBy { it.id },
        FriendList(1, friends), null))
    val audience = RoomAudience("aa".repeat(32), "bb".repeat(32), people)
    val file = AttachmentInfo(audience, "66".repeat(16), room.id, people[0].entry,
        "周末歌单.pdf", "application/pdf", 1_842_176L, "77".repeat(48), false)
    val transfer = TransferState(file, true, TransferPhase.Sending, progress = 62)
    val chat = ChatState(listOf(
        ChatMessage(authors[1], "这周想听点什么？", Delivery.Received),
        ChatMessage(authors[2], "从上次录的那段海浪声开始吧。", Delivery.Received),
        ChatMessage(authors[0], "好，我把歌单发过来。", Delivery.Sent, audience = audience),
        ChatMessage(authors[0], "", Delivery.Sent, file, audience),
        ChatMessage(authors[1], "耳机戴好了 🎧", Delivery.Received),
    ), unread = 1)
    return state to CallState(room, CallPhase.Connected, people[0].entry,
        members = people.mapIndexed { i, p -> MemberView(p, authors[i], RoomAudioStatus(i == 1, true)) },
        chatVisible = true, chat = chat, speaking = setOf(people[1].entry), audience = audience,
        files = FilePanel(mapOf(file.id to transfer), senderBusy = true, upload = transfer))
}
