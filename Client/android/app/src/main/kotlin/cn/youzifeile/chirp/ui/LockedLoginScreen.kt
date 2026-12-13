package cn.youzifeile.chirp.ui

import android.app.KeyguardManager
import android.hardware.biometrics.BiometricManager.Authenticators.BIOMETRIC_STRONG
import android.hardware.biometrics.BiometricManager.Authenticators.DEVICE_CREDENTIAL
import android.hardware.biometrics.BiometricPrompt
import android.os.CancellationSignal
import androidx.activity.ComponentActivity
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.withResumed
import cn.youzifeile.chirp.R
import cn.youzifeile.chirp.data.ChirpException
import javax.crypto.Cipher
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.suspendCancellableCoroutine

/** A credential screen can pause the Activity. Only its original, resumed window may use the result.
 * The task's ViewModel survives recreation, so it cannot own the system prompt's lifetime. */
internal suspend fun authenticateLogin(activity: ComponentActivity, cipher: Cipher): Cipher? =
    activity.lifecycle.approveInWindow(
        current = { !activity.isFinishing && !activity.isDestroyed && !activity.isChangingConfigurations },
        unlocked = { !activity.getSystemService(KeyguardManager::class.java).isDeviceLocked },
    ) { requestCredential(activity, cipher) }

internal suspend fun Lifecycle.approveInWindow(
    current: () -> Boolean, unlocked: () -> Boolean, prompt: suspend () -> Cipher?,
): Cipher? = supervisorScope {
    val lifecycle = this@approveInWindow
    val request = async(start = CoroutineStart.LAZY) {
        if (!lifecycle.withResumed { current() }) return@async null
        val approved = prompt() ?: return@async null
        lifecycle.withResumed { approved.takeIf { current() && unlocked() } }
    }
    val observer = LifecycleEventObserver { _, event -> if (event == Lifecycle.Event.ON_DESTROY) request.cancel() }
    lifecycle.addObserver(observer)
    try {
        request.await()
    } catch (_: CancellationException) {
        ensureActive()
        null
    } finally {
        lifecycle.removeObserver(observer)
        request.cancel()
    }
}

private suspend fun requestCredential(activity: ComponentActivity, cipher: Cipher): Cipher? = suspendCancellableCoroutine { result ->
    val signal = CancellationSignal()
    result.invokeOnCancellation { signal.cancel() }
    val prompt = BiometricPrompt.Builder(activity)
        .setTitle(activity.getString(R.string.unlock_chirp))
        .setDescription(activity.getString(R.string.unlock_prompt_detail))
        .setAllowedAuthenticators(BIOMETRIC_STRONG or DEVICE_CREDENTIAL)
        .build()
    prompt.authenticate(BiometricPrompt.CryptoObject(cipher), signal, activity.mainExecutor,
        object : BiometricPrompt.AuthenticationCallback() {
            override fun onAuthenticationSucceeded(auth: BiometricPrompt.AuthenticationResult) {
                if (!result.isActive) return
                val authorized = auth.cryptoObject?.cipher
                if (authorized === cipher) result.resume(authorized)
                else result.resumeWithException(ChirpException("CLIENT_LOCAL_UNLOCK_FAILED"))
            }
            override fun onAuthenticationError(errorCode: Int, errString: CharSequence) {
                if (!result.isActive) return
                when (errorCode) {
                    BiometricPrompt.BIOMETRIC_ERROR_CANCELED, BiometricPrompt.BIOMETRIC_ERROR_USER_CANCELED ->
                        result.resume(null)
                    BiometricPrompt.BIOMETRIC_ERROR_NO_BIOMETRICS, BiometricPrompt.BIOMETRIC_ERROR_NO_DEVICE_CREDENTIAL ->
                        result.resumeWithException(ChirpException("LOGIN_BIOMETRICS_CHANGED"))
                    else -> result.resumeWithException(ChirpException("CLIENT_LOCAL_UNLOCK_FAILED"))
                }
            }
        })
}
