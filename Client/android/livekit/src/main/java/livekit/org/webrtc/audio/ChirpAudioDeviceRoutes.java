package livekit.org.webrtc.audio;

import android.media.AudioAttributes;
import android.media.AudioDeviceInfo;
import android.media.AudioRecord;
import android.media.AudioTrack;
import java.lang.reflect.Field;

/** Access to the Android devices used by Chirp's pinned WebRTC module. */
public final class ChirpAudioDeviceRoutes {
    private ChirpAudioDeviceRoutes() {}

    // The pinned WebRTC module does not expose its AudioRecord session ID. Android supplies
    // this ID even in anonymized recording configurations, including another VoIP recorder.
    private static final Field recorder;
    private static final Field player;
    static {
        try {
            recorder = WebRtcAudioRecord.class.getDeclaredField("audioRecord");
            recorder.setAccessible(true);
            player = WebRtcAudioTrack.class.getDeclaredField("audioTrack");
            player.setAccessible(true);
        } catch (NoSuchFieldException e) {
            throw new ExceptionInInitializerError(e);
        }
    }

    public static AudioRecord recordingSource(JavaAudioDeviceModule module) {
        try {
            return (AudioRecord) recorder.get(module.audioInput);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }

    /** Null resets to the system route. The upstream public wrapper dereferences it while logging. */
    public static void setInput(JavaAudioDeviceModule module, AudioDeviceInfo device) {
        module.audioInput.setPreferredDevice(device);
    }

    /** WebRTC reads its package-private holder when constructing the next AudioTrack. */
    public static void setPlayoutAttributes(JavaAudioDeviceModule module, AudioAttributes attributes) {
        module.audioOutput.audioAttributes = attributes;
    }

    public static AudioTrack playoutTarget(JavaAudioDeviceModule module) {
        try {
            return (AudioTrack) player.get(module.audioOutput);
        } catch (IllegalAccessException e) {
            throw new IllegalStateException(e);
        }
    }
}
