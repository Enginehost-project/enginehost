package dev.enginehost

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files
import java.nio.channels.FileChannel
import java.nio.file.StandardOpenOption

/** Written in the actual non-isolated runtime before loading the engine, never by the launch screen. */
internal data class ManagedRuntimeWitness(val receipt: ManagedSaveReceipt, val gamePath: String, val pid: Int) {
    fun matches(expected: ManagedSaveReceipt, path: String): Boolean =
        receipt == expected && gamePath == path && pid > 0

    fun json(): JSONObject = receipt.json().put("runtimeGamePath", gamePath).put("runtimePid", pid)

    companion object {
        fun parse(json: JSONObject): ManagedRuntimeWitness? {
            val receipt = ManagedSaveReceipt.parse(json) ?: return null
            val path = (json.opt("runtimeGamePath") as? String)?.takeIf { it.startsWith("/") && it.length <= 4096 } ?: return null
            val pid = (json.opt("runtimePid") as? Int)?.takeIf { it > 0 } ?: return null
            return ManagedRuntimeWitness(receipt, path, pid)
        }

        private fun file(directory: File, receipt: ManagedSaveReceipt, extension: String): File =
            File(directory, "managed-runtime-${receipt.token}.$extension")
        fun file(directory: File, receipt: ManagedSaveReceipt): File = file(directory, receipt, "json")
        private fun retired(directory: File, receipt: ManagedSaveReceipt): Boolean =
            file(directory, receipt, "spent").exists() || file(directory, receipt, "blocked").exists()

        /** One actual runtime may use this exact launch receipt; never overwrite an earlier witness. */
        fun record(directory: File, witness: ManagedRuntimeWitness): Boolean = runCatching {
            val target = file(directory, witness.receipt)
            if (retired(directory, witness.receipt) || target.exists() || !directory.isDirectory || witness.pid <= 0) return@runCatching false
            val temp = File.createTempFile("managed-runtime-", ".part", directory)
            try {
                FileOutputStream(temp).use { out -> out.write(witness.json().toString().toByteArray(Charsets.UTF_8)); out.fd.sync() }
                // Same app's one runtime, token-specific exclusive destination; a replay must not replace it.
                if (retired(directory, witness.receipt) || target.exists()) return@runCatching false
                Files.createLink(target.toPath(), temp.toPath())
                true
            } finally { temp.delete() }
        }.getOrDefault(false)

        private fun readFile(target: File): ManagedRuntimeWitness? = runCatching {
            if (!target.isFile || Files.isSymbolicLink(target.toPath()) || target.length() > 16 * 1024) return@runCatching null
            parse(JSONObject(target.readText()))
        }.getOrNull()

        fun read(directory: File, receipt: ManagedSaveReceipt): ManagedRuntimeWitness? =
            if (retired(directory, receipt)) null else readFile(file(directory, receipt))?.takeIf { it.receipt == receipt }

        /** A spent or explicitly blocked token remains retired, even after its active witness is gone. */
        fun retire(directory: File, receipt: ManagedSaveReceipt, blocked: Boolean = false): Boolean = runCatching {
            if (retired(directory, receipt)) return@runCatching true
            val target = file(directory, receipt)
            if (read(directory, receipt) == null) return@runCatching false
            val marker = file(directory, receipt, if (blocked) "blocked" else "spent")
            // Atomically persist a no-replace marker before deleting the old name. A crash
            // between the two operations leaves both names and still prohibits replay.
            Files.createLink(marker.toPath(), target.toPath())
            // If directory durability cannot be established, preserve the active
            // witness too; either name still prevents a second runtime launch.
            FileChannel.open(directory.toPath(), StandardOpenOption.READ).use { it.force(true) }
            target.delete()
            true
        }.getOrDefault(false)

        /** Recover only our own exact active witnesses; never walk user save directories. */
        fun pending(directory: File): List<ManagedRuntimeWitness> = runCatching {
            val candidates = directory.listFiles { f ->
                f.name.matches(Regex("managed-runtime-[A-Za-z0-9_-]{32,128}\\.json")) &&
                    !File(directory, f.name.removeSuffix(".json") + ".spent").exists() &&
                    !File(directory, f.name.removeSuffix(".json") + ".blocked").exists()
            } ?: return@runCatching emptyList()
            // Avoid unbounded startup work; later flushes can process another batch.
            candidates.sortedBy { it.lastModified() }.take(128).mapNotNull { f ->
                readFile(f)?.takeIf { file(directory, it.receipt).name == f.name && !retired(directory, it.receipt) }
            }
        }.getOrDefault(emptyList())
    }
}
