package cn.youzifeile.chirp.media

import android.content.Context
import android.media.*
import android.os.SystemClock
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.LogEvent
import cn.youzifeile.chirp.data.LogOutcome
import cn.youzifeile.chirp.ui.AppLanguage
import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.*

/** Shared, read-only PCM. No decoder or file access on a call or audio callback. */
internal class RoomPresenceSounds(private val context: Context) : CuePlayer {
    private val manager = context.getSystemService(AudioManager::class.java)
    private class Samples(val original: ShortArray) {
        val speaker = speakerCueSamples(original)
    }
    private val samples = mutableMapOf<String, Samples>()

    fun chinese() = AppLanguage.displayContext(context).resources.getBoolean(R.bool.chinese_room_sounds)

    suspend fun prepare() = withContext(Dispatchers.IO) {
        for (sound in RoomSound.entries) for (cn in listOf(true, false)) {
            ensureActive()
            val path = RoomClip(sound, cn).path
            if (path in samples) continue
            samples[path] = try { Samples(decode(path)) } catch (_: Exception) {
                ensureActive()
                LogEvent.presenceSound.record(LogOutcome.failed)
                Samples(shortArrayOf())
            }
        }
    }

    internal fun decode(path: String): ShortArray {
        val extractor = MediaExtractor()
        try {
            context.assets.openFd(path).use {
                extractor.setDataSource(it.fileDescriptor, it.startOffset, it.length)
            }
            check(extractor.trackCount == 1)
            extractor.selectTrack(0)
            val format = extractor.getTrackFormat(0)
            val codec = MediaCodec.createDecoderByType(checkNotNull(format.getString(MediaFormat.KEY_MIME)))
            try {
                codec.configure(format, null, null, 0)
                codec.start()
                return readTrack(extractor, codec)
            } finally { codec.release() }
        } finally { extractor.release() }
    }

    private fun readTrack(extractor: MediaExtractor, codec: MediaCodec): ShortArray {
        val deadline = SystemClock.elapsedRealtime() + 3_000
        val info = MediaCodec.BufferInfo()
        val bytes = ByteArrayOutputStream()
        var eof = false
        while (true) {
            check(SystemClock.elapsedRealtime() < deadline)
            if (!eof) {
                val index = codec.dequeueInputBuffer(5_000)
                if (index >= 0) {
                    val size = extractor.readSampleData(checkNotNull(codec.getInputBuffer(index)), 0)
                    if (size < 0) {
                        codec.queueInputBuffer(index, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                        eof = true
                    } else {
                        codec.queueInputBuffer(index, 0, size, extractor.sampleTime, 0)
                        extractor.advance()
                    }
                }
            }
            val index = codec.dequeueOutputBuffer(info, 5_000)
            if (index < 0) continue
            try {
                if (info.size > 0) {
                    check(info.size <= 10 * 96_000 * 4 - bytes.size())
                    val buffer = checkNotNull(codec.getOutputBuffer(index))
                    bytes.write(ByteArray(info.size).also { buffer.get(it) })
                }
            } finally { codec.releaseOutputBuffer(index, false) }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) break
        }
        val raw = codec.outputFormat
        check(bytes.size() % 2 == 0 && raw.getInteger(MediaFormat.KEY_PCM_ENCODING,
            AudioFormat.ENCODING_PCM_16BIT) == AudioFormat.ENCODING_PCM_16BIT)
        val shorts = ShortArray(bytes.size() / 2)
        ByteBuffer.wrap(bytes.toByteArray()).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().get(shorts)
        return cueSamples(shorts, raw.getInteger(MediaFormat.KEY_SAMPLE_RATE), raw.getInteger(MediaFormat.KEY_CHANNEL_COUNT))
    }

    fun outputFailure(device: Int? = null): CueResult? {
        val current = manager.communicationDevice ?: return CueResult.Unavailable
        val stream = RoomOutput.forDevice(current.type).stream
        return cueOutputFailure(manager.getStreamVolume(stream), manager.isStreamMute(stream),
            device == null || current.id == device)
    }

    override suspend fun play(clip: RoomClip, deadline: Long, started: suspend (Long) -> Unit): CueResult =
        withContext(Dispatchers.IO) {
            val target = manager.communicationDevice ?: return@withContext CueResult.Unavailable
            val device = target.id
            val route = RoomOutput.forDevice(target.type)
            val recording = samples[clip.path] ?: return@withContext CueResult.Failed
            val pcm = if (route == RoomOutput.Speaker) recording.speaker else recording.original
            if (pcm.isEmpty()) return@withContext CueResult.Failed
            outputFailure(device)?.let { return@withContext it }
            val mask = AudioFormat.CHANNEL_OUT_MONO
            val encoding = AudioFormat.ENCODING_PCM_16BIT
            val minimum = AudioTrack.getMinBufferSize(CUE_RATE, mask, encoding)
            if (minimum <= 0) return@withContext CueResult.Unavailable
            val track = AudioTrack.Builder().setAudioAttributes(route.attributes())
                .setAudioFormat(AudioFormat.Builder().setSampleRate(CUE_RATE).setChannelMask(mask).setEncoding(encoding).build())
                .setTransferMode(AudioTrack.MODE_STREAM).setBufferSizeInBytes(maxOf(minimum, 3840)).build()
            try {
                if (track.state != AudioTrack.STATE_INITIALIZED) return@withContext CueResult.Unavailable
                if (route == RoomOutput.Speaker && !track.setPreferredDevice(target)) return@withContext CueResult.Unavailable
                ensureActive()
                track.play()
                val output = object : CueOutput {
                    override fun failure() = when {
                        track.playState != AudioTrack.PLAYSTATE_PLAYING -> CueResult.Failed
                        track.routedDevice?.let { it.id != device } == true -> CueResult.Unavailable
                        else -> outputFailure(device)
                    }
                    override fun write(pcm: ShortArray, offset: Int, count: Int): Int =
                        track.write(pcm, offset, count, AudioTrack.WRITE_NON_BLOCKING)
                    override val routed get() = track.routedDevice?.id == device
                    override val played get() = track.playbackHeadPosition
                }
                streamCue(pcm, output, SystemClock::elapsedRealtime, deadline) { at ->
                    withContext(Dispatchers.Main.immediate) { started(at) }
                }
            } finally {
                try {
                    if (track.playState == AudioTrack.PLAYSTATE_PLAYING) track.pause()
                    track.flush()
                } finally { track.release() }
            }
        }
}
