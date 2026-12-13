package livekit.org.webrtc.audio;

import android.media.AudioDeviceInfo;
import android.media.AudioRecord;
import java.lang.reflect.Field;

/** Access to the Android input device used by Chirp's pinned WebRTC module. */
public final class ChirpAudioDeviceRoutes {
    private ChirpAudioDeviceRoutes() {}

    // The pinned WebRTC module does not expose its AudioRecord session ID. Android supplies
    // this ID even in anonymized recording configurations, including another VoIP recorder.
    private static final Field recorder;
    static {
        try {
            recorder = WebRtcAudioRecord.class.getDeclaredField("audioRecord");
            recorder.setAccessible(true);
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
}
