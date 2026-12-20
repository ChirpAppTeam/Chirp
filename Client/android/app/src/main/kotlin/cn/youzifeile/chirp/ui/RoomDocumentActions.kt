package cn.youzifeile.chirp.ui

import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.CallState

internal class RoomDocumentActions(val pick: (Boolean) -> Unit, val save: (AttachmentInfo) -> Unit)

/** Installed outside the adaptive panes. Only opaque request IDs enter saved state. */
@Composable
internal fun rememberRoomDocuments(model: MainViewModel, call: CallState): RoomDocumentActions =
    key(call.entryID, call.cacheRevision) { roomDocuments(model, call) }

@Composable
private fun roomDocuments(model: MainViewModel, call: CallState): RoomDocumentActions {
    val controller = model.calls
    fun current() = controller.state.value.let { it.entryID == call.entryID && it.cacheRevision == call.cacheRevision }
    var fileID by rememberSaveable { mutableStateOf<String?>(null) }
    var photoID by rememberSaveable { mutableStateOf<String?>(null) }
    var exportID by rememberSaveable { mutableStateOf<String?>(null) }
    val files = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris: List<Uri> ->
        controller.picked(fileID, uris)
        fileID = null
    }
    val photos = rememberLauncherForActivityResult(ActivityResultContracts.PickMultipleVisualMedia(16)) { uris ->
        controller.picked(photoID, uris)
        photoID = null
    }
    val create = rememberLauncherForActivityResult(ActivityResultContracts.CreateDocument("application/octet-stream")) { uri ->
        controller.export(exportID, uri) { model.done(Success.Exported) }
        exportID = null
    }
    return RoomDocumentActions(pick = { photo ->
        if (current() && fileID == null && photoID == null && controller.state.value.canSelectFile) {
            try {
                val selection = controller.selectFiles(call.entryID, call.audience, call.cacheRevision)
                if (photo) {
                    LogEvent.selectPhoto.record()
                    photoID = selection.id
                    photos.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                } else {
                    LogEvent.selectFile.record()
                    fileID = selection.id
                    files.launch(arrayOf("*/*"))
                }
            } catch (e: Exception) {
                controller.picked(fileID ?: photoID, emptyList())
                fileID = null
                photoID = null
                controller.showError(e.clientFailure("DOCUMENT_UNAVAILABLE").code)
            }
        }
    }, save = { info ->
        if (current() && exportID == null && controller.state.value.canExport) {
            if (model.state.value.notice == Success.Exported) model.clearNotice()
            try {
                exportID = controller.beginExport(info)
                LogEvent.prepareExport.record()
                create.launch(info.displayName)
            } catch (e: Exception) {
                controller.export(exportID, null) {}
                exportID = null
                controller.showError(e.clientFailure("DOCUMENT_UNAVAILABLE").code)
            }
        }
    })
}
