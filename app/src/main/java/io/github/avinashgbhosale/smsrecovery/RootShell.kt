package io.github.avinashgbhosale.smsrecovery

import java.io.File
import java.io.IOException

/**
 * Runs commands as root. Since Android 11 each app sees an empty /data/data apart from its own
 * folder, and a root shell started from the app inherits that view, so commands have to be run
 * in the global mount namespace to reach another app's files.
 */
class RootShell private constructor(private val wrap: (String) -> List<String>) {

    private fun start(command: String): Process = ProcessBuilder(wrap(command)).start()

    private fun succeeds(command: String): Boolean = try {
        val p = start(command)
        p.inputStream.use { it.readBytes() }
        p.errorStream.close()
        p.waitFor() == 0
    } catch (e: IOException) {
        false
    }

    /** Copies a root-only file into [dest]. Returns false if the source is missing or empty. */
    fun copy(source: String, dest: File): Boolean = try {
        val p = start("cat '$source'")
        dest.outputStream().use { p.inputStream.copyTo(it) }
        p.errorStream.close()
        (p.waitFor() == 0 && dest.length() > 0).also { if (!it) dest.delete() }
    } catch (e: IOException) {
        dest.delete()
        false
    }

    companion object {
        private val VARIANTS = listOf<(String) -> List<String>>(
            { listOf("su", "--mount-master", "-c", it) },
            { listOf("su", "-c", "nsenter -t 1 -m -- sh -c \"$it\"") },
            { listOf("su", "-c", it) },
        )

        /**
         * Asks for root (showing the root manager's prompt the first time) and returns a shell
         * that can see [probeDir], or any root shell if none can, or null without root.
         */
        fun open(probeDir: String): RootShell? {
            val plain = RootShell(VARIANTS.last())
            if (!plain.succeeds("[ \$(id -u) -eq 0 ]")) return null
            return VARIANTS.map(::RootShell).firstOrNull { it.succeeds("[ -d '$probeDir' ]") } ?: plain
        }
    }
}
