package dev.enginehost

import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.nio.file.Files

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

        fun file(directory: File, receipt: ManagedSaveReceipt): File = File(directory, "managed-runtime-${receipt.token}.json")

        /** One actual runtime may use this exact launch receipt; never overwrite an earlier witness. */
        fun record(directory: File, witness: ManagedRuntimeWitness): Boolean = runCatching {
            val target = file(directory, witness.receipt)
            if (target.exists() || !directory.isDirectory || witness.pid <= 0) return@runCatching false
            val temp = File.createTempFile("managed-runtime-", ".part", directory)
            try {
                FileOutputStream(temp).use { out -> out.write(witness.json().toString().toByteArray(Charsets.UTF_8)); out.fd.sync() }
                // Same app's one runtime, token-specific exclusive destination; a replay must not replace it.
                if (target.exists()) return@runCatching false
                Files.createLink(target.toPath(), temp.toPath())
                true
            } finally { temp.delete() }
        }.getOrDefault(false)

        fun read(directory: File, receipt: ManagedSaveReceipt): ManagedRuntimeWitness? = runCatching {
            val target = file(directory, receipt)
            if (!target.isFile || target.length() > 16 * 1024) return@runCatching null
            parse(JSONObject(target.readText()))?.takeIf { it.receipt == receipt }
        }.getOrNull()
    }
}
