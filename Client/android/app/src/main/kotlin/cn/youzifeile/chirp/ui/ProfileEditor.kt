package cn.youzifeile.chirp.ui

import android.graphics.Bitmap
import android.net.Uri
import androidx.activity.ComponentActivity
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/** An avatar read can straddle multiple trips through the picker or background. */
internal suspend fun StateFlow<MainState>.awaitAvatarEditor(
    session: Long, owner: DeviceRef, expected: ProfileDraft,
): Boolean {
    fun matches(state: MainState) =
        state.sessionId == session && state.signed?.ref == owner && state.profileDraft == expected
    return matches(first { it.idle || !matches(it) })
}

@Composable
internal fun EditProfile(activity: ComponentActivity, state: MainState, model: MainViewModel, back: () -> Unit) {
    val user = state.signed ?: return
    val session = state.sessionId
    val draft = state.profileDraft
    val name = draft.name ?: user.me.name
    val changed = draft.changes(user.me.name)
    var discard by remember { mutableStateOf(false) }
    var reading by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val idle = state.idle && !reading
    LogScreen(LogEvent.profile)

    fun edit(next: ProfileDraft) = model.editProfile(session, next)
    fun exit() {
        edit(ProfileDraft())
        back()
    }
    fun close() {
        if (!state.idle) return
        if (changed || reading) discard = true else exit()
    }
    BackHandler(onBack = ::close)
    val receive: (Uri?) -> Unit = { uri ->
        if (uri != null && !reading) scope.launch {
            reading = true
            try {
                // System pickers may return before the wake probe. Keep this URI scoped to
                // the editor and original session without silently dropping the selection.
                if (!model.state.awaitAvatarEditor(session, user.ref, draft)) return@launch
                val selection = activity.contentResolver.readAvatar(uri)
                ensureActive()
                if (model.state.awaitAvatarEditor(session, user.ref, draft)) edit(draft.stage(selection))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                ensureActive()
                if (model.state.awaitAvatarEditor(session, user.ref, draft)) {
                    model.report((e as? ChirpException)?.code ?: "AVATAR_INVALID")
                }
            } finally { reading = false }
        }
    }
    val photo = rememberLauncherForActivityResult(ActivityResultContracts.PickVisualMedia(), receive)
    val file = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument(), receive)
    SettingsPage(stringResource(R.string.edit_profile), ::close) {
        SettingsCard(title = stringResource(R.string.avatar)) {
            ProfilePreview(user.me, name, draft, state.images)
            if (reading) LinearProgressIndicator(Modifier.fillMaxWidth())
            Detail(stringResource(R.string.avatar_detail))
            Actions {
                OutlinedButton({
                    try { file.launch(arrayOf("image/jpeg", "image/png", "image/heic", "image/heif")) }
                    catch (_: Exception) { model.report("DOCUMENT_UNAVAILABLE") }
                }, Modifier.heightIn(min = 48.dp), enabled = idle) { Text(stringResource(R.string.choose_photo_file)) }
                FilledTonalButton({
                    try { photo.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly)) }
                    catch (_: Exception) { model.report("DOCUMENT_UNAVAILABLE") }
                }, Modifier.heightIn(min = 48.dp), enabled = idle) {
                    Glyph(R.drawable.ic_image)
                    Spacer(Modifier.width(8.dp))
                    Text(stringResource(R.string.pick_photo))
                }
            }
            if (draft.changesAvatar) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Detail(stringResource(if (draft.removing) R.string.remove_photo_detail else R.string.new_avatar),
                        Modifier.weight(1f))
                    TextButton({ edit(draft.stage()) }, Modifier.heightIn(min = 48.dp), enabled = idle) { Text(stringResource(R.string.undo)) }
                }
            }
            if (user.me.avatarRevision != null && !draft.removing) {
                TextButton({ edit(draft.stage(remove = true)) }, Modifier.heightIn(min = 48.dp), enabled = idle,
                    colors = ButtonDefaults.textButtonColors(contentColor = MaterialTheme.colorScheme.error)) {
                    Text(stringResource(R.string.remove_photo))
                }
            }
        }
        FieldsWithActions(14.dp) {
            SettingsCard {
                NicknameField(name, enabled = idle, requireName = true) { value ->
                    edit(draft.copy(name = value.takeUnless { it == user.me.name }, nameSaved = false))
                }
                Detail(stringResource(R.string.name_hint))
            }
            if (draft.nameSaved && state.idle) Notice(stringResource(R.string.avatar_pending))
            WideButton(stringResource(R.string.save), R.drawable.ic_check,
                enabled = idle && changed && validName(name.trim())) { model.saveProfile(session, draft) }
        }
    }
    if (discard) Decision(stringResource(R.string.discard_profile), stringResource(R.string.discard_changes),
        { discard = false }, { discard = false; exit() }, danger = true) {
        Text(stringResource(R.string.profile_changes_lost))
    }
}

@Composable
private fun ProfilePreview(profile: Profile, name: String, draft: ProfileDraft, images: ProfileImages?) {
    var bitmap by remember(profile.id, profile.avatarRevision) { mutableStateOf<Bitmap?>(null) }
    var status by remember(profile.id, profile.avatarRevision) { mutableIntStateOf(0) }
    LaunchedEffect(profile.id, profile.avatarRevision, images) {
        if (profile.avatarRevision != null && images != null) {
            status = R.string.loading_avatar
            try {
                bitmap = images.forDisplay(profile) { status = R.string.avatar_retry }
                status = if (bitmap == null) R.string.avatar_invalid else 0
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { status = R.string.avatar_invalid }
        }
    }
    val shown = if (draft.removing) null else draft.replacement?.preview ?: bitmap
    Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (shown == null) Avatar(profile.id, name.trim().takeIf(::validName) ?: profile.name, null, null, 104.dp)
        else {
            // Keep the four corners visible. The PNG sent to the site is square.
            val image = shown.asImageBitmap()
            Box(Modifier.size(120.dp)) {
                val description = if (draft.replacement != null) R.string.preview_avatar else R.string.avatar
                Image(image, stringResource(description), Modifier.fillMaxSize(), alpha = .50f)
                Image(image, null, Modifier.fillMaxSize().clip(CircleShape).border(1.dp, Color.White.copy(alpha = .8f), CircleShape))
            }
        }
        val previewName = name.trim()
        if (previewName.isNotEmpty() && previewName != profile.name && validName(previewName)) {
            Text(previewName, style = MaterialTheme.typography.titleMedium,
                textAlign = androidx.compose.ui.text.style.TextAlign.Center)
        }
        if (status != 0 && !draft.changesAvatar) {
            Detail(stringResource(status), Modifier.semantics { liveRegion = LiveRegionMode.Polite },
                error = status == R.string.avatar_invalid)
        }
    }
}
