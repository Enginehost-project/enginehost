package dev.enginehost

import android.content.Context
import android.net.Uri
import android.text.format.Formatter
import dev.droidtop.shared.http.Http
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.EOFException
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.io.InputStream
import java.net.SocketTimeoutException
import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.StandardOpenOption
import java.security.MessageDigest
import java.util.UUID
import java.util.zip.GZIPInputStream
import org.apache.commons.compress.archivers.ArchiveEntry
import org.apache.commons.compress.archivers.ArchiveInputStream
import org.apache.commons.compress.archivers.tar.TarArchiveEntry
import org.apache.commons.compress.archivers.tar.TarArchiveInputStream
import org.apache.commons.compress.archivers.zip.ZipArchiveInputStream
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.apache.commons.compress.compressors.xz.XZCompressorInputStream
import org.json.JSONObject

/**
 * The voice models on this device, for reading games aloud with sherpa-onnx (docs/text-services.md,
 * "Voices on the device"; mytop-project/tracker#490). The owner, 2026-10-29: the engine is in the build
 * "that way they can supply their own voices"; the models are downloads on request, pinned by
 * SHA-256, or archives the person picks. Both install the same way: unpacked under the app's own
 * files, `voices/<id>/`, with what was found recorded beside them.
 *
 * Main process. Everything here reads or writes files or the network: background threads only.
 */
object VoiceModels {
    /** A model Enginehost offers, from sherpa-onnx's own releases. */
    data class Offered(val id: String, val label: Int, val url: String, val sha256: String, val bytes: Long)

    /** One installed model: where it is and what it holds. */
    data class Installed(val id: String, val label: String, val folder: File, val layout: VoiceModelLayout, val supplied: Boolean)
    data class InventoryEntry(val id: String, val label: String, val model: Installed?)

    val OFFERED = listOf(
        Offered(
            "kokoro-en-v0_19", R.string.voices_kokoro_en,
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-en-v0_19.tar.bz2",
            "c9f0dd393615805b0bab050c340834d5e684e732aec91c0e860cd30e982c08bd", 103_248_205,
        ),
        Offered(
            "kokoro-multi-lang-v1_0", R.string.voices_kokoro_multi,
            "https://github.com/k2-fsa/sherpa-onnx/releases/download/tts-models/kokoro-int8-multi-lang-v1_0.tar.bz2",
            "72c347230107ef8a31098ec4d468a605244beef5f1ed00db97efa13518800653", 132_353_410,
        ),
    )

    private const val MAX_BYTES = 2L * 1024 * 1024 * 1024
    private const val MAX_ENTRIES = 20_000
    private const val DESCRIPTOR = "enginehost-voice.json"

    private fun root(context: Context) = File(context.filesDir, "voices")

    /** Installed directories, including unavailable models that the user can still remove. */
    fun installed(context: Context): List<InventoryEntry> {
        val directory = root(context)
        if (Files.notExists(directory.toPath())) return emptyList()
        val entries = directory.listFiles() ?: throw IOException("Cannot list the voice model folder")
        return entries.filter { it.isDirectory && !it.name.startsWith(".") }
            .map { folder ->
                val model = read(folder)
                val label = model?.label
                    ?: OFFERED.firstOrNull { it.id == folder.name }?.let { context.getString(it.label) }
                    ?: runCatching { JSONObject(File(folder, DESCRIPTOR).readText()).optString("label") }
                        .getOrNull()?.takeIf(String::isNotBlank)
                    ?: folder.name
                InventoryEntry(folder.name, label, model)
            }
            .sortedBy { it.label.lowercase() }
    }

    fun find(context: Context, id: String): Installed? =
        File(root(context), id).takeIf { it.isDirectory && id.isNotBlank() && '/' !in id && !id.startsWith(".") }?.let(::read)

    private fun read(folder: File): Installed? = runCatching {
        val descriptor = JSONObject(File(folder, DESCRIPTOR).readText())
        val model = File(folder, descriptor.getString("model"))
        val modelFolder = model.parentFile ?: return@runCatching null
        val layout = readLayout(folder, modelFolder, model.name) ?: return@runCatching null
        Installed(
            folder.name, descriptor.getString("label"), modelFolder, layout, descriptor.optBoolean("supplied"),
        )
    }.getOrNull()

    private fun readLayout(root: File, folder: File, name: String, files: Collection<String>? = null): VoiceModelLayout? {
        val installRoot = root.canonicalFile.toPath()
        fun valid(file: File): Boolean =
            file.isFile && file.canRead() && file.length() > 0L && file.canonicalFile.toPath().startsWith(installRoot)

        val model = File(folder, name)
        if (!valid(model)) return null
        val layout = VoiceModelLayout.of(files ?: list(folder), OnnxMetadata.read(model), name) ?: return null
        return layout.takeIf { valid(File(folder, it.tokens)) && (it.voices == null || valid(File(folder, it.voices))) }
    }

    /** Removes an installed model, and with it every character's choice among its voices. */
    @Synchronized
    fun remove(context: Context, id: String) {
        if (id.isBlank() || id.startsWith(".") || '/' in id || '\\' in id) return
        val folder = File(root(context), id)
        check(folder.deleteRecursively()) { "Could not remove the voice model" }
        CharacterVoices(context).forgetModel(id)
    }

    /**
     * Downloads [offered], checks it against its pinned SHA-256, and installs it; [progress] gets the
     * bytes so far. Throws when the download fails or is not the file pinned.
     */
    fun download(
        context: Context,
        offered: Offered,
        onUnpacking: () -> Unit,
        progress: (Long) -> Unit,
    ): Installed {
        find(context, offered.id)?.let { return it }
        val root = root(context)
        if (!root.isDirectory && !root.mkdirs() && !root.isDirectory) {
            throw IOException("Enginehost could not create its voice model folder.")
        }
        val available = root.usableSpace
        if (available < offered.bytes) {
            throw IOException(context.getString(
                R.string.voices_download_space,
                Formatter.formatShortFileSize(context, offered.bytes),
                Formatter.formatShortFileSize(context, available),
            ))
        }
        val partial = File.createTempFile(".${offered.id}-", ".download", root)
        try {
            val digest = MessageDigest.getInstance("SHA-256")
            // Https only, redirects included (Http): the digest pins the file, and the request still
            // goes to no plain-http host on the way.
            Http.open(Http.Request(offered.url, connectTimeoutMs = 20_000)) { input ->
                FileOutputStream(partial).use { output ->
                    val buffer = ByteArray(1 shl 16)
                    var total = 0L
                    while (true) {
                        val read = try {
                            input.read(buffer)
                        } catch (error: EOFException) {
                            throw IOException("The voice download ended before all bytes arrived. Try again.", error)
                        } catch (error: SocketTimeoutException) {
                            throw IOException("The voice download stopped responding. Check your connection and try again.", error)
                        }
                        if (read < 0) break
                        total += read
                        if (total > offered.bytes) throw IOException("The voice download is larger than expected.")
                        output.write(buffer, 0, read)
                        digest.update(buffer, 0, read)
                        progress(total)
                    }
                }
            }
            val got = digest.digest().joinToString("") { "%02x".format(it) }
            if (got != offered.sha256) {
                if (partial.length() < offered.bytes) throw IOException("The voice download ended before all bytes arrived.")
                throw IOException("The voice download failed its integrity check.")
            }
            onUnpacking()
            return partial.inputStream().use { install(context, offered.id, context.getString(offered.label), it, supplied = false) }
        } finally {
            partial.delete()
        }
    }

    /** Installs a voice archive the person picked ([uri], from the system picker), named [label]. */
    fun supply(context: Context, uri: Uri, label: String): Installed {
        val id = "own-${UUID.randomUUID()}"
        val input = context.contentResolver.openInputStream(uri) ?: throw IOException("Couldn't open the file")
        return input.use { install(context, id, label, it, supplied = true) }
    }

    /**
     * Unpacks [archive] (tar.bz2, tar.gz, tar.xz, tar or zip) and installs it as [id], when it holds a
     * voice model this build runs; throws otherwise and leaves nothing behind.
     */
    private fun install(context: Context, id: String, label: String, archive: InputStream, supplied: Boolean): Installed {
        val root = root(context).apply { mkdirs() }
        val staging = Files.createTempDirectory(root.toPath(), ".$id-").toFile()
        try {
            unpack(archive, staging)
            // The model's folder: where its .onnx and tokens.txt are, at the top or one folder down,
            // as sherpa-onnx's own archives put them.
            val subfolders = staging.listFiles().orEmpty().filter { it.isDirectory }.sortedBy { it.name }
            val (modelFolder, layout) = (listOf(staging) + subfolders).firstNotNullOfOrNull { folder ->
                if (folder.listFiles().orEmpty().none { it.isFile && it.name.equals("tokens.txt", ignoreCase = true) }) {
                    return@firstNotNullOfOrNull null
                }
                val files = list(folder)
                VoiceModelLayout.modelCandidates(files).firstNotNullOfOrNull { name ->
                    try {
                        readLayout(staging, folder, name, files)?.let { folder to it }
                    } catch (_: IOException) {
                        null
                    }
                }
            } ?: throw IOException("The archive contains no supported Kokoro or VITS voice model with tokens.txt.")
            val relative = File(modelFolder, layout.model).relativeTo(staging).path
            File(staging, DESCRIPTOR).writeText(JSONObject().put("label", label).put("model", relative).put("supplied", supplied).toString())
            if (read(staging) == null) throw IOException("Could not read the unpacked voice model")
            return synchronized(this) {
                val folder = File(root, id)
                val existing = read(folder)
                if (existing != null) {
                    if (supplied) throw IOException("A voice model already uses this install folder. Pick the archive again.")
                    existing
                } else {
                    if (!folder.deleteRecursively() || !staging.renameTo(folder)) {
                        throw IOException("Could not move the voices into place")
                    }
                    read(folder) ?: run {
                        if (!folder.deleteRecursively()) {
                            throw IOException("Could not verify or remove the installed voice model. Remove it in Voices and try again.")
                        }
                        throw IOException("Could not verify the installed voice model. Try again.")
                    }
                }
            }
        } finally {
            staging.deleteRecursively()
        }
    }

    /** The files under [folder], relative, "/" between folders. */
    private fun list(folder: File): List<String> =
        folder.walkTopDown().filter { it.isFile }.map { it.relativeTo(folder).invariantSeparatorsPath }.toList()

    /**
     * Unpacks [input] into [into]. The format is read from its first bytes, not its name: plain files
     * and folders only, each a relative path with no "." or ".." segment; a link or device refuses the
     * archive, as the core installer does ([CoreUnpack]).
     */
    internal fun unpack(input: InputStream, into: File) {
        val buffered = BufferedInputStream(input, 1 shl 16)
        buffered.mark(8)
        val head = ByteArray(6)
        try {
            DataInputStream(buffered).readFully(head)
        } catch (error: EOFException) {
            throw IOException("The voice archive is empty or incomplete.", error)
        }
        buffered.reset()
        val decompressed: InputStream = when {
            head[0] == 'B'.code.toByte() && head[1] == 'Z'.code.toByte() && head[2] == 'h'.code.toByte() -> BZip2CompressorInputStream(buffered)
            head[0] == 0x1F.toByte() && head[1] == 0x8B.toByte() -> GZIPInputStream(buffered)
            head[0] == 0xFD.toByte() && head[1] == '7'.code.toByte() && head[2] == 'z'.code.toByte() -> XZCompressorInputStream(buffered)
            else -> buffered
        }
        val archive: ArchiveInputStream<out ArchiveEntry> =
            if (head[0] == 'P'.code.toByte() && head[1] == 'K'.code.toByte()) ZipArchiveInputStream(decompressed) else TarArchiveInputStream(decompressed)
        var bytes = 0L
        var entries = 0
        val buffer = ByteArray(1 shl 16)
        archive.use {
            while (true) {
                val entry = archive.nextEntry ?: break
                if (++entries > MAX_ENTRIES) throw IOException("The archive has too many entries")
                val name = entry.name.removePrefix("./").trimEnd('/')
                if (name.isEmpty()) continue
                if (!GameWrites.isSubFolder(name)) throw IOException("Unsafe path in the archive: ${entry.name}")
                if (entry is TarArchiveEntry && (entry.isSymbolicLink || entry.isLink || entry.isCharacterDevice || entry.isBlockDevice || entry.isFIFO)) {
                    throw IOException("Not a file or folder in the archive: ${entry.name}")
                }
                val target = File(into, name)
                val directory = if (entry.isDirectory) target else target.parentFile
                if (directory != null && !directory.isDirectory && !directory.mkdirs() && !directory.isDirectory) {
                    throw IOException("Could not create a folder for $name in the voice archive.")
                }
                if (entry.isDirectory) continue
                if (entry.size > MAX_BYTES - bytes) throw IOException("The archive is too large")
                if (entry.size > 0 && entry.size > into.usableSpace) {
                    throw IOException("Not enough free space to extract the voice model. Free some space and try again.")
                }
                val stream = try {
                    Files.newOutputStream(target.toPath(), StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE)
                } catch (error: FileAlreadyExistsException) {
                    throw IOException("The voice archive contains more than one entry for $name.", error)
                }
                stream.use { output ->
                    while (true) {
                        val read = archive.read(buffer)
                        if (read < 0) break
                        bytes += read
                        if (bytes > MAX_BYTES) throw IOException("The archive is too large")
                        output.write(buffer, 0, read)
                    }
                }
            }
        }
    }
}
