package cn.youzifeile.chirp.ui

import android.app.Activity
import android.content.Intent
import android.net.Uri
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.app.ActivityOptionsCompat
import androidx.core.content.FileProvider
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File

/** A temporary content:// document served only by the Debug APK's test provider. */
internal inline fun fixtureFile(extension: String, block: (File, Uri) -> Unit) {
    val context = InstrumentationRegistry.getInstrumentation().targetContext
    val folder = File(context.cacheDir, "android-protocol").apply { mkdirs() }
    val document = File.createTempFile("chirp-example-", extension, folder)
    try {
        val uri = FileProvider.getUriForFile(context, "${context.packageName}.test-files", document)
        block(document, uri)
    } finally { check(document.delete() || !document.exists()) }
}

/** Explicit fixture results only. Never launch an external picker from a visual test. */
internal class TestDocumentPicker(
    private val pick: (ActivityResultContract<*, *>) -> Uri?,
) : ActivityResultRegistryOwner {
    override val activityResultRegistry = object : ActivityResultRegistry() {
        override fun <I, O> onLaunch(
            requestCode: Int, contract: ActivityResultContract<I, O>, input: I, options: ActivityOptionsCompat?,
        ) {
            check(contract is ActivityResultContracts.OpenDocument || contract is ActivityResultContracts.CreateDocument ||
                contract is ActivityResultContracts.PickVisualMedia)
            val target = pick(contract)
            val status = if (target != null) Activity.RESULT_OK else Activity.RESULT_CANCELED
            check(dispatchResult(requestCode, status, target?.let { Intent().setData(it) }))
        }
    }
}
