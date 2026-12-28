package dev.enginehost

import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.UUID

/**
 * Durable game-ended reports for OniiDroid's idempotent saves report_changed
 * API (#885). A newer end supersedes an older one for the same game and
 * save folder, but temporary absence, a failed transport and an unready
 * library are never reasons to discard a pending report.
 */
internal object SavesOutbox {
    data class Report(val path: String, val saveFolder: String, val reason: String, val endedAtMs: Long, val attempts: Int = 0,
                      val witness: ManagedRuntimeWitness? = null) {
        fun toJson(): JSONObject = args().put("attempts", attempts)
        fun args(): JSONObject = (witness?.json() ?: JSONObject()).put("path", path).put("saveFolder", saveFolder)
            .put("reason", reason).put("endedAtMs", endedAtMs)

        fun sameSave(other: Report): Boolean = path == other.path && saveFolder == other.saveFolder &&
            witness?.receipt?.token == other.witness?.receipt?.token

        companion object {
            fun fromJson(json: JSONObject): Report? {
                val path = json.optString("path").takeIf { it.isNotBlank() } ?: return null
                val folder = json.optString("saveFolder").takeIf { it.isNotBlank() } ?: return null
                val witness = if (json.has(SavePrelaunch.VERSION)) ManagedRuntimeWitness.parse(json) ?: return null else null
                if (witness != null && (!witness.matches(witness.receipt, path) || witness.receipt.root.path != folder)) return null
                return Report(path, folder, json.optString("reason"), json.optLong("endedAtMs"), json.optInt("attempts"), witness)
            }
        }
    }

    enum class Outcome { DELIVERED, REFUSED, RETRY }

    /**
     * A known invalid save location cannot be taken by OniiDroid. Its library
     * may not yet contain a game after a scan, card removal or offline period;
     * retain that report, and retain unknown or incomplete responses.
     */
    fun outcome(reply: JSONObject?): Outcome {
        if (reply == null || reply.opt("ok") != true) return Outcome.RETRY
        val data = reply.optJSONObject("data") ?: return Outcome.RETRY
        return when (data.opt("accepted")) {
            true -> Outcome.DELIVERED
            false -> if (data.optString("message").contains("takes saves only from a folder in shared storage", ignoreCase = true))
                Outcome.REFUSED else Outcome.RETRY
            else -> Outcome.RETRY
        }
    }

    /** Only the latest report for a game and save folder matters. An older
     * game-ended worker may reach the disk after the newer one. */
    @Synchronized
    fun add(file: File, report: Report) {
        val current = try {
            read(file)
        } catch (bad: CorruptOutbox) {
            // Preserve damaged data for recovery rather than replacing it
            // with an empty array. Other IO errors remain failures.
            val backup = File(file.parentFile, file.name + ".corrupt-" + UUID.randomUUID())
            Files.move(file.toPath(), backup.toPath(), StandardCopyOption.ATOMIC_MOVE)
            emptyList()
        }
        val same = current.filter { it.sameSave(report) }
        if (same.any { it.endedAtMs > report.endedAtMs }) return
        if (same.singleOrNull() == report) return
        val kept = current.filterNot { it.sameSave(report) }
        write(file, (kept + report).sortedBy { it.endedAtMs })
    }

    @Synchronized
    fun pending(file: File): List<Report> = read(file)

    /**
     * Work on a snapshot without holding the outbox lock during a slow
     * Binder call. Apply acknowledgments only to the exact reports sent;
     * a later game end written during the round remains pending. A crash
     * before the receipt is saved may resend a report, which the API
     * explicitly supports.
     */
    fun deliver(file: File, log: (String) -> Unit = {}, eligible: (Report) -> Boolean = { true }, send: (Report) -> JSONObject?): Int {
        val waiting = pending(file)
        val receipts = mutableMapOf<Report, Report?>()
        var delivered = 0
        for (report in waiting) {
            if (!eligible(report)) continue
            val reply = runCatching { send(report) }.getOrNull() ?: break
            when (outcome(reply)) {
                Outcome.DELIVERED -> {
                    receipts[report] = null
                    delivered++
                    log("OniiDroid took the saves in ${report.saveFolder}")
                }
                Outcome.REFUSED -> {
                    receipts[report] = null
                    log("OniiDroid refused the saves in ${report.saveFolder}: ${reply.optJSONObject("data")?.optString("message")}")
                }
                Outcome.RETRY -> {
                    receipts[report] = report.copy(attempts = if (report.attempts == Int.MAX_VALUE) Int.MAX_VALUE else report.attempts + 1)
                }
            }
        }
        if (receipts.isNotEmpty()) synchronized(this) {
            val current = read(file)
            val remaining = current.mapNotNull { report ->
                if (receipts.containsKey(report)) receipts[report] else report
            }
            if (remaining != current) write(file, remaining)
        }
        return delivered
    }

    private class CorruptOutbox(message: String, cause: Throwable? = null) : IOException(message, cause)

    private fun read(file: File): List<Report> {
        if (!file.exists()) return emptyList()
        val raw = file.readText()
        val array = try {
            JSONArray(raw)
        } catch (bad: JSONException) {
            throw CorruptOutbox("Unreadable save report outbox", bad)
        }
        return (0 until array.length()).map { index ->
            array.optJSONObject(index)?.let(Report::fromJson)
                ?: throw CorruptOutbox("Unreadable save report at index $index")
        }
    }

    /** Same-directory atomic replacement. Never remove the old queue to
     * work around a failed move. Flushing the temporary file before rename
     * prevents a partially written replacement on an interrupted write. */
    private fun write(file: File, reports: List<Report>) {
        file.parentFile?.mkdirs()
        if (reports.isEmpty()) {
            Files.deleteIfExists(file.toPath())
            return
        }
        val array = JSONArray()
        reports.forEach { array.put(it.toJson()) }
        val temporary = File(file.parentFile, file.name + ".tmp")
        FileOutputStream(temporary).use { stream ->
            stream.write(array.toString().toByteArray(Charsets.UTF_8))
            stream.fd.sync()
        }
        Files.move(temporary.toPath(), file.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
    }
}

/** Coalesce concurrent refreshes without losing an arrival during a round. */
internal class SaveFlushGate {
    private var active = false
    private var another = false

    @Synchronized fun start(): Boolean {
        if (active) {
            another = true
            return false
        }
        active = true
        return true
    }

    @Synchronized fun finishRound(): Boolean {
        if (another) {
            another = false
            return true
        }
        active = false
        return false
    }
}
