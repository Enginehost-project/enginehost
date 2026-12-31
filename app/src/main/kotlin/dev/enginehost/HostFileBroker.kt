package dev.enginehost

import android.os.ParcelFileDescriptor
import dev.enginehost.runtime.BrokerListing
import dev.enginehost.runtime.IEngineFileBroker
import java.io.File

/**
 * [IEngineFileBroker] bound to one root -- the game folder (read-only) or
 * the save folder (read-write) -- for exactly one launch. Path safety is
 * the same [resolveWithinRoot] every other in-process file access in this
 * app already uses. Writes are staged by [WriteStages]: per-session stage
 * names, deleted when a write is aborted or the session ends uncommitted.
 */
internal class HostFileBroker(
    private val root: File,
    private val readOnly: Boolean,
    private val stages: WriteStages = WriteStages(),
) : IEngineFileBroker.Stub() {
    override fun list(relativePath: String): Array<String> =
        runCatching { resolveWithinRoot(root, relativePath).list() ?: emptyArray() }.getOrDefault(emptyArray())

    override fun openRead(relativePath: String): ParcelFileDescriptor? = runCatching {
        ParcelFileDescriptor.open(resolveWithinRoot(root, relativePath), ParcelFileDescriptor.MODE_READ_ONLY)
    }.getOrNull()

    override fun openWrite(relativePath: String): ParcelFileDescriptor? {
        check(!readOnly) { "the game folder is read-only" }
        return runCatching {
            val target = resolveWithinRoot(root, relativePath)
            target.parentFile?.mkdirs()
            ParcelFileDescriptor.open(stages.stage(relativePath, target), WRITE_MODE)
        }.onFailure { stages.abort(relativePath) }.getOrNull()
    }

    override fun commitWrite(relativePath: String) {
        check(!readOnly) { "the game folder is read-only" }
        stages.commit(relativePath, resolveWithinRoot(root, relativePath))
    }

    override fun abortWrite(relativePath: String) {
        if (readOnly) return
        stages.abort(relativePath)
    }

    /**
     * The session is over (it ended, failed or its runtime died): writes it left open are deleted,
     * never published. Called by [IsolatedRuntimeHost] at teardown.
     */
    fun discardUncommitted() {
        stages.discardAll()
    }

    override fun delete(relativePath: String): Boolean {
        check(!readOnly) { "the game folder is read-only" }
        return resolveWithinRoot(root, relativePath).delete()
    }

    override fun listEntries(relativePath: String): BrokerListing? {
        val directory = resolveWithinRoot(root, relativePath)
        val children = directory.listFiles() ?: return null
        // A write still waiting for commitWrite is not an entry yet.
        val visible = children.filterNot { WriteStages.isStage(it.name) }
        val info = LongArray(visible.size * 3)
        visible.forEachIndexed { i, child ->
            val isDirectory = child.isDirectory
            info[3 * i] = if (isDirectory) BrokerListing.KIND_DIRECTORY else BrokerListing.KIND_FILE
            info[3 * i + 1] = if (isDirectory) 0 else child.length()
            info[3 * i + 2] = child.lastModified()
        }
        return BrokerListing(visible.map { it.name }.toTypedArray(), info)
    }

    override fun makeDirectory(relativePath: String): Boolean {
        check(!readOnly) { "the game folder is read-only" }
        return resolveWithinRoot(root, relativePath).mkdir()
    }

    override fun rename(fromPath: String, toPath: String): Boolean {
        check(!readOnly) { "the game folder is read-only" }
        val from = resolveWithinRoot(root, fromPath)
        val to = resolveWithinRoot(root, toPath)
        if (!from.exists()) return false
        // File.renameTo does not replace an existing file on every
        // filesystem shared storage sits on; a save written as "write a
        // temporary, rename it over the old one" must still land.
        if (to.isFile && from.isFile) to.delete()
        return from.renameTo(to)
    }

    companion object {
        private const val WRITE_MODE =
            ParcelFileDescriptor.MODE_READ_WRITE or ParcelFileDescriptor.MODE_CREATE or ParcelFileDescriptor.MODE_TRUNCATE
    }
}
