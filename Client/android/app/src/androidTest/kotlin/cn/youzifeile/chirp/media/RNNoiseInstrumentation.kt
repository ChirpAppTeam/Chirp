package cn.youzifeile.chirp.media

import android.app.Activity
import android.app.Instrumentation
import android.os.Bundle

/** Runs the shipped JNI library and full model on Android without recording audio. */
class RNNoiseInstrumentation : Instrumentation() {
    override fun onCreate(arguments: Bundle?) { super.onCreate(arguments); start() }

    override fun onStart() {
        val result = Bundle()
        try {
            for (rate in listOf(8000, 16000, 32000, 48000)) RNNoiseProbe.verifyCapture(rate)
            result.putString("stream", "RNNoise JNI: real model attenuation, bypass, mute, lease expiry, history reset, invalid input and close passed\n")
            finish(Activity.RESULT_OK, result)
        } catch (failure: Throwable) {
            result.putString("stream", failure.stackTraceToString())
            finish(Activity.RESULT_CANCELED, result)
        }
    }
}
