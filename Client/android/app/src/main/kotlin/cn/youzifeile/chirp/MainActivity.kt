package cn.youzifeile.chirp

import android.app.ActivityManager.TaskDescription
import android.app.LocaleManager
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.getValue
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.lifecycle.repeatOnLifecycle
import cn.youzifeile.chirp.ui.ChirpApp
import cn.youzifeile.chirp.ui.ChirpTheme
import cn.youzifeile.chirp.ui.MainViewModel
import cn.youzifeile.chirp.ui.authenticateLogin
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class MainActivity : ComponentActivity() {
    internal lateinit var model: MainViewModel
        private set
    private lateinit var taskPreview: TaskPreview
    private val app get() = application as ChirpApplication

    override fun onStart() {
        super.onStart()
        app.logs.foreground()
    }

    override fun onResume() {
        super.onResume()
        if (model.state.value.checkingOnWake) taskPreview.checkingOnWake(true)
        model.enterForeground { cipher -> authenticateLogin(this, cipher) }
        taskPreview.setActive(true)
    }

    override fun onPause() {
        taskPreview.setActive(false)
        model.leaveForeground()
        super.onPause()
    }

    override fun onTopResumedActivityChanged(isTopResumedActivity: Boolean) {
        super.onTopResumedActivityChanged(isTopResumedActivity)
        taskPreview.setActive(isTopResumedActivity)
    }

    override fun onWindowFocusChanged(hasFocus: Boolean) {
        super.onWindowFocusChanged(hasFocus)
        if (::taskPreview.isInitialized) taskPreview.update()
    }

    override fun onStop() {
        if (!isChangingConfigurations) {
            model.enterBackground()
            taskPreview.checkingOnWake(model.state.value.checkingOnWake)
        }
        app.logs.background()
        super.onStop()
    }

    internal fun setWelcome(view: android.view.View?) = taskPreview.setWelcome(view)

    override fun onDestroy() {
        taskPreview.close()
        if (isFinishing) app.finishRemovedTask(taskId)
        super.onDestroy()
    }

    internal companion object {
        const val SHOW_CALL = "cn.youzifeile.chirp.android.SHOW_CALL"
    }

    private fun receive(request: Intent) {
        // Never reuse arbitrary extras, selectors, grants or ClipData from a launcher intent.
        setIntent(Intent(this, MainActivity::class.java))
        when (request.action) {
            Intent.ACTION_VIEW -> model.receiveSiteLink(request.dataString.orEmpty())
            SHOW_CALL -> model.showCall(request.identifier)
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        receive(intent)
    }

    override fun attachBaseContext(newBase: Context) {
        val locales = newBase.getSystemService(LocaleManager::class.java).applicationLocales
        val base = if (!locales.isEmpty && locales[0] != newBase.resources.configuration.locales[0]) {
            newBase.createConfigurationContext(Configuration().apply { setLocales(locales) })
        } else newBase
        super.attachBaseContext(base)
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // Launchers may request a placeholder before the first covered frame is available.
        setTaskDescription(TaskDescription.Builder()
            .setLabel(getString(R.string.app_name))
            .setIcon(R.drawable.chirp_locked_mark)
            .setBackgroundColor(getColor(R.color.chirp_welcome_sky))
            .build())
        // FLAG_SECURE also suppresses the lock artwork. Permit Recents to capture only
        // the committed cover, and turn it off before restoring any private window.
        setRecentsScreenshotEnabled(false)
        enableEdgeToEdge()
        window.isNavigationBarContrastEnforced = false
        model = app.modelForTask(taskId)
        taskPreview = TaskPreview(window.decorView, ::setRecentsScreenshotEnabled)
        receive(intent)
        lifecycleScope.launch {
            repeatOnLifecycle(Lifecycle.State.RESUMED) {
                while (isActive) {
                    model.checkClock()
                    delay(2_000)
                }
            }
        }
        setContent {
            val state by model.state.collectAsStateWithLifecycle()
            val call by model.calls.state.collectAsStateWithLifecycle()
            ChirpTheme(dynamicColor = state.dynamicColor) { ChirpApp(this@MainActivity, state, call, model) }
            SideEffect {
                // Reveal only after this frame has committed the validated identity or a signed-out screen.
                taskPreview.checkingOnWake(state.checkingOnWake || model.state.value.checkingOnWake)
            }
        }
    }
}
