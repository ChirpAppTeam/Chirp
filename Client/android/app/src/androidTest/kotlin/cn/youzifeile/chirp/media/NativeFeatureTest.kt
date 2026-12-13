package cn.youzifeile.chirp.media

import androidx.test.platform.app.InstrumentationRegistry
import cn.youzifeile.chirp.data.*
import org.junit.Test

class NativeFeatureTest {
    @Test fun realModelSilencesMutedAndExpiredCaptureAtAllInputRates() {
        for (rate in listOf(8000, 16000, 32000, 48000)) RNNoiseProbe.verifyCapture(rate)
    }

    @Test fun goIdentityVectorUsesThePackagedRustLibrary() {
        val bytes = InstrumentationRegistry.getInstrumentation().context.assets.open("v6.cbor").use { it.readBytes() }
        checkIdentityVector(bytes)
    }
}
