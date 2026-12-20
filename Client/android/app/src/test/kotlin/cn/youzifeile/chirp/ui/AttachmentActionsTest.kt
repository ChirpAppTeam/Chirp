package cn.youzifeile.chirp.ui

import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.*
import org.junit.Assert.*
import org.junit.Test

class AttachmentActionsTest {
    private val incoming = formalRoom(owner = 18).message(hexId(4))
    private val outgoing = formalRoom().message(hexId(4))
    private val info = AttachmentInfo(incoming.audience,
        hexId(3, 16), "room_A", hexId(4), "sample", "text/plain", 60, hexId(5, 48), false)
    private val available = TransferState(info, incoming, TransferPhase.Available, 100, cached = true, remote = FileState.completed)

    @Test fun previewAndSaveRequireVerifiedCacheOrCompletedRemote() {
        assertTrue(available.canOpen)
        assertTrue(available.copy(remote = FileState.expired).canOpen)
        assertTrue(available.copy(scope = outgoing, remote = FileState.delivered).canOpen)
        assertFalse(available.copy(cached = false).canOpen)
        for (state in FileState.entries) {
            val waiting = TransferState(info, incoming, TransferPhase.Waiting, remote = state)
            assertEquals(state == FileState.completed, waiting.canOpen)
        }
        for (phase in TransferPhase.entries - TransferPhase.Waiting - TransferPhase.Available) {
            assertFalse(phase.name, available.copy(phase = phase).canOpen)
        }
        assertFalse(available.copy(scope = outgoing, phase = TransferPhase.Sending, remote = FileState.uploading).canOpen)
    }

    @Test fun voicePriorityAffectsWorkInProgressNotTheTranscript() {
        val paused = FilePanel(policy = AttachmentPolicy.Paused)
        assertFalse(paused.hasActiveTransfers)
        assertTrue(paused.copy(senderBusy = true).hasActiveTransfers)
        val active = setOf(TransferPhase.Reserving, TransferPhase.Sending, TransferPhase.Downloading,
            TransferPhase.Verifying, TransferPhase.Cancelling)
        for (phase in TransferPhase.entries) {
            val panel = paused.copy(items = mapOf(info.id to available.copy(phase = phase)))
            assertEquals(phase.name, phase in active, panel.hasActiveTransfers)
        }
        val manual = available.copy(phase = TransferPhase.Cancelling, error = "ATTACHMENT_BUSY")
        assertFalse(paused.copy(items = mapOf(info.id to manual)).hasActiveTransfers)
    }

    @Test fun thumbnailsDependOnImageTypeAndSymbolsOnlyUseFinalExtension() {
        assertEquals(R.drawable.ic_image, attachmentSymbol("untitled", true))
        assertEquals(R.drawable.ic_file_document, attachmentSymbol("fake.png", false))
        assertEquals(R.drawable.ic_file_document, attachmentSymbol("pdf", false))
        assertEquals(R.drawable.ic_file_archive, attachmentSymbol("list.Pdf.TAR", false))
        assertEquals(R.drawable.ic_file_pdf, attachmentSymbol("list.Pdf", false))
        assertEquals(R.drawable.ic_file_note, attachmentSymbol("提纲.md", false))
        assertEquals(R.drawable.ic_waveform, attachmentSymbol("sound.Wav", false))
        assertEquals(R.drawable.ic_file_movie, attachmentSymbol("film.mp4", false))
    }
}
