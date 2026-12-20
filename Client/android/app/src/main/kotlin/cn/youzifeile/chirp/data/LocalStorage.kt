package cn.youzifeile.chirp.data

import java.io.File
import java.nio.file.Files
import java.nio.file.LinkOption.NOFOLLOW_LINKS
import java.security.KeyStore

/** Each profile owns its files, preferences and keys, even under the same Android package. */
internal object LocalStorage {
    const val KEY_PREFIX = "cn.youzifeile.chirp.$APPLICATION_PROFILE."
    const val SETTINGS = "$APPLICATION_PROFILE-settings"
    const val LANGUAGE = "$APPLICATION_PROFILE-language"
    const val LOG_PREFS = "$APPLICATION_PROFILE-log"
    const val LOG_DIRECTORY = "$APPLICATION_PROFILE-logs"
    const val ATTACHMENTS = "$APPLICATION_PROFILE-files"

    fun clearKeys(store: KeyStore) {
        fun aliases() = store.aliases().toList().filter { it.startsWith(KEY_PREFIX) }
        // Try the remaining keys after a failure, then verify before removing the marker.
        for (alias in aliases()) {
            try { store.deleteEntry(alias) } catch (_: Exception) { }
        }
        verify(aliases().isEmpty(), "LOCAL_ACCOUNTS_CLEAR_FAILED")
    }
}

/** A crash must not make an old account usable without its trust records.
 * Keep the marker outside the records being erased until both stores are empty. */
internal class VaultFiles(root: File) {
    val directory = File(root, APPLICATION_PROFILE)
    private val erasing = File(root, "$APPLICATION_PROFILE-clearing").toPath()

    fun prepare() {
        verify(Files.notExists(erasing, NOFOLLOW_LINKS), "LOCAL_ACCOUNTS_CLEAR_FAILED")
        val path = directory.toPath()
        if (Files.notExists(path, NOFOLLOW_LINKS)) Files.createDirectory(path)
        verify(Files.isDirectory(path, NOFOLLOW_LINKS), "VAULT_UNAVAILABLE")
    }

    fun erase(clearKeys: () -> Unit) {
        if (Files.notExists(erasing, NOFOLLOW_LINKS)) Files.createFile(erasing)
        try {
            try {
                val path = directory.toPath()
                if (!Files.notExists(path, NOFOLLOW_LINKS)) {
                    // Walk without following links, including a linked root.
                    Files.walk(path).use { paths ->
                        paths.sorted(Comparator.reverseOrder()).forEach { Files.deleteIfExists(it) }
                    }
                }
            } finally { clearKeys() }
            Files.delete(erasing)
        } catch (_: Exception) { invalid("LOCAL_ACCOUNTS_CLEAR_FAILED") }
    }
}
