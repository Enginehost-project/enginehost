package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File

class EngineBundleInstallerTest {
    private fun tempRoot(): File = createTempDir(prefix = "installer-test").also { it.deleteOnExit() }

    @Test
    fun `sweepOrphanedStagingIn deletes a leaked staging directory, including its read-only payload files`() {
        // Regression test: EngineBundleInstaller.install writes each payload
        // file mode 0444 as it extracts. A staging directory left behind by a
        // killed process (rather than one that failed by throwing, which the
        // install() catch block already handles) can contain such read-only
        // files, and a plain deleteRecursively() silently leaves them in place.
        val root = tempRoot()
        val staging = File(root, STAGING_PREFIX + "deadbeef").apply { mkdirs() }
        val payload = File(staging, "classes.dex").apply { writeBytes(byteArrayOf(1, 2, 3)) }
        check(payload.setWritable(false, false)) { "test setup needs to be able to lock down a file" }

        EngineBundleInstaller.sweepOrphanedStagingIn(root)

        assertFalse(staging.exists())
    }

    @Test
    fun `sweepOrphanedStagingIn leaves a real installed bundle directory alone`() {
        val root = tempRoot()
        val staging = File(root, STAGING_PREFIX + "deadbeef").apply { mkdirs() }
        File(staging, "classes.dex").writeBytes(byteArrayOf(1, 2, 3))
        val installed = File(root, "godot--abc123").apply { mkdirs() }
        val installedFile = File(installed, "classes.dex").apply { writeBytes(byteArrayOf(4, 5, 6)) }

        EngineBundleInstaller.sweepOrphanedStagingIn(root)

        assertFalse(staging.exists())
        assertTrue(installed.isDirectory)
        assertTrue(installedFile.isFile)
    }

    @Test
    fun `an arm64-only bundle is refused on an x86_64 device, naming both sides`() {
        // The sentence is the whole point: a person installing a file by
        // hand needs to hear what the bundle ships and what this device
        // runs, not an UnsatisfiedLinkError at first launch. Both halves
        // have to be in the message or the refusal explains nothing.
        val error = assertThrows(IllegalArgumentException::class.java) {
            EngineBundleInstaller.requireRunnableAbis(
                "dev.enginehost.kirikiri.v1",
                listOf("arm64-v8a"),
                listOf("x86_64", "x86"),
            )
        }
        assertTrue(error.message!!.contains("arm64-v8a"))
        assertTrue(error.message!!.contains("x86_64"))
    }

    @Test
    fun `a bundle is accepted when the device runs any ABI it ships, wherever listed`() {
        // Build.SUPPORTED_ABIS is the device's order of preference, and an
        // emulator that runs arm64 through binary translation lists it
        // after x86_64: position in the list must not matter, only
        // membership, or the check would disagree with the load-time
        // choice it mirrors.
        EngineBundleInstaller.requireRunnableAbis(
            "dev.enginehost.example.v1",
            listOf("arm64-v8a"),
            listOf("x86_64", "x86", "arm64-v8a", "armeabi-v7a"),
        )
        EngineBundleInstaller.requireRunnableAbis(
            "dev.enginehost.example.v1",
            listOf("arm64-v8a", "x86_64"),
            listOf("x86_64", "x86"),
        )
    }

    @Test
    fun `a bundle with no native code is architecture-agnostic and installs anywhere`() {
        EngineBundleInstaller.requireRunnableAbis("dev.enginehost.html.v1", emptyList(), listOf("x86_64"))
    }

    // ---- Install as one transaction (synthetic build directories, no real core) ------------

    private fun build(root: File, name: String, content: String = name): File =
        File(root, name).apply { mkdirs(); File(this, "classes.dex").apply { writeText(content); setWritable(false, false) } }

    private fun journals(root: File): List<String> =
        root.listFiles().orEmpty().map { it.name }.filter { it.startsWith(InstallJournal.PREFIX) }

    @Test
    fun `an install puts the new build in place and only then deletes the build it replaces`() {
        val root = tempRoot()
        val old = build(root, "dev.enginehost.html.v1--aaaa")
        val staging = build(root, STAGING_PREFIX + "1", "new")
        val destination = File(root, "dev.enginehost.html.v1--bbbb")
        val forgotten = mutableListOf<String>()
        var oldPresentDuringActivation = false

        val result = EngineBundleInstaller.commitStaged(root, staging, destination, listOf(old), activate = { dir ->
            oldPresentDuringActivation = old.isDirectory
            File(dir, "classes.dex").readText()
        }, forget = { forgotten += it.name })

        assertEquals("new", result)
        assertTrue(oldPresentDuringActivation)
        assertTrue(destination.isDirectory)
        assertFalse(old.exists())
        assertFalse(staging.exists())
        assertEquals(listOf("dev.enginehost.html.v1--aaaa"), forgotten)
        assertEquals(emptyList<String>(), journals(root))
    }

    @Test
    fun `a failed activation takes the new build out and keeps the last working one`() {
        val root = tempRoot()
        val old = build(root, "dev.enginehost.html.v1--aaaa", "working")
        val staging = build(root, STAGING_PREFIX + "1", "new")
        val destination = File(root, "dev.enginehost.html.v1--bbbb")

        val forgotten = mutableListOf<String>()
        val error = assertThrows(IllegalStateException::class.java) {
            EngineBundleInstaller.commitStaged<Unit>(root, staging, destination, listOf(old), activate = {
                throw IllegalStateException("install record unreadable")
            }, forget = { forgotten += it.name })
        }

        assertEquals("install record unreadable", error.message)
        // Only the build taken out is forgotten; the working one keeps its record.
        assertEquals(listOf("dev.enginehost.html.v1--bbbb"), forgotten)
        assertFalse(destination.exists())
        assertEquals("working", File(old, "classes.dex").readText())
        assertEquals(emptyList<String>(), journals(root))
    }

    @Test
    fun `a move that cannot happen changes nothing`() {
        val root = tempRoot()
        val old = build(root, "dev.enginehost.html.v1--aaaa")
        assertThrows(IllegalStateException::class.java) {
            EngineBundleInstaller.commitStaged(root, File(root, STAGING_PREFIX + "gone"), File(root, "x--bbbb"), listOf(old),
                activate = { }, forget = { })
        }
        assertTrue(old.isDirectory)
        assertEquals(emptyList<String>(), journals(root))
    }

    @Test
    fun `an install killed before it activated is undone at the next start, keeping the old build`() {
        val root = tempRoot()
        val old = build(root, "dev.enginehost.html.v1--aaaa", "working")
        val destination = build(root, "dev.enginehost.html.v1--bbbb", "half")
        InstallJournal.begin(root, destination, listOf(old))
        val forgotten = mutableListOf<String>()

        EngineBundleInstaller.recoverInterruptedInstallsIn(root) { forgotten += it.name }

        assertFalse(destination.exists())
        assertEquals("working", File(old, "classes.dex").readText())
        assertEquals(listOf("dev.enginehost.html.v1--bbbb"), forgotten)
        assertEquals(emptyList<String>(), journals(root))
    }

    @Test
    fun `an install killed after it activated is finished at the next start`() {
        val root = tempRoot()
        val old = build(root, "dev.enginehost.html.v1--aaaa")
        val destination = build(root, "dev.enginehost.html.v1--bbbb", "new")
        InstallJournal.begin(root, destination, listOf(old)).markActivated()

        EngineBundleInstaller.recoverInterruptedInstallsIn(root) { }

        assertFalse(old.exists())
        assertEquals("new", File(destination, "classes.dex").readText())
        assertEquals(emptyList<String>(), journals(root))
    }

    @Test
    fun `a journal that names anything outside the bundle root, or a half-written one, deletes nothing`() {
        val root = tempRoot()
        val outside = build(root.parentFile, "outside-${root.name}")
        val kept = build(root, "dev.enginehost.html.v1--aaaa")
        File(root, InstallJournal.PREFIX + "bad").writeText("activated\ndev.enginehost.html.v1--aaaa\n../${outside.name}\n")
        File(root, InstallJournal.PREFIX + "torn.tmp").writeText("activ")
        File(root, InstallJournal.PREFIX + "junk").writeText("garbage\n")

        EngineBundleInstaller.recoverInterruptedInstallsIn(root) { }

        assertTrue(outside.isDirectory)
        assertTrue(kept.isDirectory)
        assertEquals(emptyList<String>(), journals(root))
    }

    @Test
    fun `a download cut off by a killed process is swept, a finished one is not`() {
        val dir = tempRoot()
        val partial = File(dir, "abc.enginehost.tar.xz.partial").apply { writeText("half") }
        val whole = File(dir, "def.enginehost.tar.xz").apply { writeText("whole") }

        PluginInstaller.sweepDownloadsIn(dir)

        assertFalse(partial.exists())
        assertTrue(whole.isFile)
    }
}
