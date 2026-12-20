package cn.youzifeile.chirp

import android.app.ActivityManager
import android.app.Application
import androidx.core.telecom.CallsManager
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewmodel.initializer
import androidx.lifecycle.viewmodel.viewModelFactory
import cn.youzifeile.chirp.data.*
import cn.youzifeile.chirp.media.CallController
import cn.youzifeile.chirp.ui.AppLanguage
import cn.youzifeile.chirp.ui.MainViewModel
import kotlinx.coroutines.*

class ChirpApplication : Application() {
    override fun onCreate() {
        super.onCreate()
        logs = ClientLog.install(this)
        io.livekit.android.LiveKit.loggingLevel = io.livekit.android.util.LoggingLevel.OFF
        io.livekit.android.LiveKit.enableWebRTCLogging = false
        AppLanguage.initialize(this)
    }

    internal lateinit var logs: ClientLog
        private set
    internal val http by lazy { ChirpHttp(trace = logs) }
    internal val settings by lazy { LocalSettings(this) }
    internal val identities by lazy { IdentityVault(this) }
    internal val pins by lazy { Pins(identities) }
    internal val calls by lazy { CallController(this, settings) }
    // registerAppWithTelecom first unregisters this package's existing phone
    // account. Do not tear it down while Telecom is retiring the previous call.
    internal val telecom by lazy {
        CallsManager(this).apply { registerAppWithTelecom(CallsManager.CAPABILITY_BASELINE) }
    }
    internal val taskCleanup = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    // The service may outlive a destroyed Activity. A second task must never inherit a call.
    private class MainTask(app: ChirpApplication, val id: Int) {
        val store = ViewModelStore()
        val model = ViewModelProvider.create(store, viewModelFactory {
            initializer { MainViewModel(app) }
        })[MainViewModel::class]
    }
    private var mainTask: MainTask? = null

    internal fun modelForTask(id: Int): MainViewModel {
        mainTask?.let { if (it.id == id) return it.model else it.store.clear() }
        return MainTask(this, id).also { mainTask = it }.model
    }
    internal fun finishRemovedTask(finishing: Int? = null) {
        val task = mainTask ?: return
        if (finishing != null && finishing != task.id) return
        if (finishing == null && getSystemService(ActivityManager::class.java).appTasks.any { it.taskInfo?.taskId == task.id }) return
        mainTask = null
        task.store.clear()
    }
}
