package dev.enginehost

import java.io.File
import java.util.UUID

/**
 * One core install's progress, written to the bundle root before anything moves
 * ([EngineBundleInstaller.commitStaged]) so a process killed mid-install can be finished or undone
 * at the next start ([EngineBundleInstaller.recoverInterruptedInstallsIn]).
 *
 * The file is three or more lines: `pending` or `activated`, the new build's directory name, then
 * the names of the directories it replaces. Each state is written to a temporary file and renamed
 * over the journal, so a reader sees one whole state or the one before it. Names are plain
 * directory names in the bundle root: a line with a separator, or `.` or `..`, makes the journal
 * unreadable, and an unreadable journal changes nothing.
 */
internal class InstallJournal private constructor(
    private val file: File,
    val destination: String,
    val replaced: List<String>,
    val activated: Boolean,
) {
    fun markActivated(): InstallJournal = InstallJournal(file, destination, replaced, true).also { write(file, it) }

    fun finish() {
        file.delete()
    }

    companion object {
        const val PREFIX = ".install-journal-"
        private const val PENDING = "pending"
        private const val ACTIVATED = "activated"

        fun begin(root: File, destination: File, replaced: List<File>): InstallJournal {
            val journal = InstallJournal(
                File(root, "$PREFIX${UUID.randomUUID()}"),
                destination.name,
                replaced.map { it.name },
                activated = false,
            )
            write(journal.file, journal)
            return journal
        }

        /** The journal in [file], or null when it is not one this format can trust. */
        fun read(file: File): InstallJournal? {
            val lines = runCatching { file.readLines() }.getOrNull()?.filter { it.isNotEmpty() } ?: return null
            if (lines.size < 2) return null
            val activated = when (lines[0]) {
                PENDING -> false
                ACTIVATED -> true
                else -> return null
            }
            val names = lines.drop(1)
            if (names.any { !plainName(it) }) return null
            return InstallJournal(file, names[0], names.drop(1), activated)
        }

        private fun plainName(name: String): Boolean =
            name != "." && name != ".." && '/' !in name && '\\' !in name && name.isNotBlank()

        private fun write(file: File, journal: InstallJournal) {
            val temporary = File(file.parentFile, "${file.name}.tmp")
            val text = buildString {
                appendLine(if (journal.activated) ACTIVATED else PENDING)
                appendLine(journal.destination)
                journal.replaced.forEach { appendLine(it) }
            }
            temporary.outputStream().use { out ->
                out.write(text.toByteArray(Charsets.UTF_8))
                out.fd.sync()
            }
            check(temporary.renameTo(file)) { "Could not record the install's progress" }
        }
    }
}
