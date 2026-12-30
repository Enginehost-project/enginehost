package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class SaveBackupsTest {
    @get:Rule
    val temp = TemporaryFolder()

    private val now = 1_761_670_000_000L

    private fun saves(): File = temp.newFolder("saves").also {
        File(it, "slot1.sav").writeText("one")
        File(it, "sub").mkdirs()
        File(it, "sub/slot2.sav").writeText("two")
    }

    @Test
    fun `a backup copies every save into a new dated folder and never reuses one`() {
        val source = saves()
        val backups = temp.newFolder("backups")
        val (first, copied) = SaveBackups.backUp(listOf(source), backups, now)
        assertEquals(2, copied.files)
        assertEquals("one", File(first, "saves/slot1.sav").readText())
        assertEquals("two", File(first, "saves/sub/slot2.sav").readText())
        val (second, _) = SaveBackups.backUp(listOf(source), backups, now)
        assertNotEquals(first, second)
        assertEquals(listOf(first.name, second.name).sorted(), backups.list()!!.sorted())
    }

    @Test
    fun `a link is neither followed nor copied`() {
        val source = saves()
        val outside = temp.newFolder("outside").also { File(it, "secret.txt").writeText("not a save") }
        Files.createSymbolicLink(File(source, "escape").toPath(), outside.toPath())
        val (backup, copied) = SaveBackups.backUp(listOf(source), temp.newFolder("backups"), now)
        assertFalse(File(backup, "saves/escape/secret.txt").exists())
        assertEquals(2, copied.files)
        assertEquals(1, copied.skipped)
    }

    @Test
    fun `a restore backs the current saves up first and keeps saves the backup lacks`() {
        val source = saves()
        val backups = temp.newFolder("backups")
        val (backup, _) = SaveBackups.backUp(listOf(source), backups, now)
        File(source, "slot1.sav").writeText("changed")
        File(source, "slot3.sav").writeText("new")
        SaveBackups.restore(backup, listOf(source), backups, now + 60_000)
        assertEquals("one", File(source, "slot1.sav").readText())
        assertEquals("new", File(source, "slot3.sav").readText())
        val taken = SaveBackups.list(backups)
        assertEquals(2, taken.size)
        // Newest first: the backup the restore took of the changed saves.
        assertEquals("changed", File(taken[0].folder, "saves/slot1.sav").readText())
        assertTrue(taken[0].takenAt > taken[1].takenAt)
    }

    private fun twin(parent: String, value: String): File =
        temp.newFolder(parent, "saves").also { File(it, "slot.sav").writeText(value) }

    private fun text(folder: File) = File(folder, "slot.sav").readText()

    private fun assertUnverifiable(backup: File, sources: List<File>, backups: File) {
        val before = backups.list()!!.sorted()
        assertThrows(SaveBackups.BackupSourcesUnverifiable::class.java) {
            SaveBackups.restore(backup, sources, backups, now + 60_000)
        }
        assertEquals(before, backups.list()!!.sorted())
    }

    @Test
    fun `a restore returns each folder of the same name its own saves whatever the order`() {
        val a = twin("A", "a-original")
        val b = twin("B", "b-original")
        val backups = temp.newFolder("backups")
        val (backup, _) = SaveBackups.backUp(listOf(a, b), backups, now)
        // The visible layout is unchanged; the record of origins is hidden and is not a save.
        assertEquals(listOf(SaveBackups.SOURCES_FILE, "saves", "saves-2").sorted(), backup.list()!!.sorted())
        assertEquals(listOf(backup.name), SaveBackups.list(backups).map { it.folder.name })
        assertEquals(20L, SaveBackups.list(backups).single().bytes)
        File(a, "slot.sav").writeText("a-changed")
        File(b, "slot.sav").writeText("b-changed")
        val restored = SaveBackups.restore(backup, listOf(b, a), backups, now + 60_000)
        assertEquals("a-original", text(a))
        assertEquals("b-original", text(b))
        assertEquals(0, restored.copied.skipped)
        // The safety backup holds the changed saves and restores them to the right folders too.
        File(a, "slot.sav").writeText("a-later")
        File(b, "slot.sav").writeText("b-later")
        SaveBackups.restore(restored.safetyBackup!!, listOf(a, b), backups, now + 120_000)
        assertEquals("a-changed", text(a))
        assertEquals("b-changed", text(b))
    }

    @Test
    fun `a new backup with genuinely numbered folder names remains restorable`() {
        val a = twin("A", "a-original")
        val b = temp.newFolder("B", "saves-2").also { File(it, "slot.sav").writeText("b-original") }
        val backups = temp.newFolder("backups")
        val (backup, _) = SaveBackups.backUp(listOf(a, b), backups, now)
        File(a, "slot.sav").writeText("a-changed")
        File(b, "slot.sav").writeText("b-changed")
        SaveBackups.restore(backup, listOf(b, a), backups, now + 60_000)
        assertEquals("a-original", text(a))
        assertEquals("b-original", text(b))
    }

    @Test
    fun `an older backup with distinct names restores as before`() {
        val source = saves()
        val backups = temp.newFolder("backups")
        val legacy = File(backups, "2025-10-28T10-00-00Z")
        File(legacy, "saves").mkdirs()
        File(legacy, "saves/slot1.sav").writeText("old")
        File(source, "slot1.sav").writeText("changed")
        SaveBackups.restore(legacy, listOf(source), backups, now)
        assertEquals("old", File(source, "slot1.sav").readText())
        assertEquals(2, backups.list()!!.size)
    }

    @Test
    fun `an older backup is refused when the names alone cannot say which folder is which`() {
        val a = twin("A", "a-now")
        val b = twin("B", "b-now")
        val backups = temp.newFolder("backups")
        val legacy = File(backups, "2025-10-28T10-00-00Z")
        File(legacy, "saves").mkdirs()
        File(legacy, "saves-2").mkdirs()
        File(legacy, "saves/slot.sav").writeText("first")
        File(legacy, "saves-2/slot.sav").writeText("second")
        // Both current folders share a name.
        assertUnverifiable(legacy, listOf(b, a), backups)
        // The backup itself holds a numbered twin, so even one folder is not certain.
        assertUnverifiable(legacy, listOf(a), backups)
        assertEquals("a-now", text(a))
        assertEquals("b-now", text(b))
        assertEquals("first", File(legacy, "saves/slot.sav").readText())
        assertEquals("second", File(legacy, "saves-2/slot.sav").readText())
    }

    @Test
    fun `a backup is refused when a save folder moved or is unknown`() {
        val a = twin("A", "a-original")
        val b = twin("B", "b-original")
        val c = twin("C", "c-original")
        val backups = temp.newFolder("backups")
        val (backup, _) = SaveBackups.backUp(listOf(a, b), backups, now)
        assertUnverifiable(backup, listOf(a, c), backups)
        assertUnverifiable(backup, listOf(c), backups)
        assertUnverifiable(backup, listOf(a, a), backups)
        assertEquals("a-original", text(a))
        assertEquals("b-original", text(b))
        assertEquals("c-original", text(c))
        assertEquals("a-original", File(backup, "saves/slot.sav").readText())
        assertEquals("b-original", File(backup, "saves-2/slot.sav").readText())
        // A subset of the known folders still restores, and the folder left out is reported.
        File(b, "slot.sav").writeText("b-changed")
        val restored = SaveBackups.restore(backup, listOf(b), backups, now + 60_000)
        assertEquals("b-original", text(b))
        assertEquals(1, restored.copied.skipped)
    }

    @Test
    fun `a missing or invalid record of origins never returns the wrong saves`() {
        val a = twin("A", "a-original")
        val b = twin("B", "b-original")
        val backups = temp.newFolder("backups")
        val (backup, _) = SaveBackups.backUp(listOf(a, b), backups, now)
        val record = File(backup, SaveBackups.SOURCES_FILE)
        val good = record.readText()
        val lines = good.lines().filter { it.isNotEmpty() }
        val outside = temp.newFile("elsewhere").also { it.writeText(good) }
        val broken = listOf(
            "not a record",
            lines.first() + "\n",
            lines.take(2).joinToString("\n") + "\n",
            lines.first() + "\n" + lines[1] + "\n" + lines[1] + "\n",
            lines.first() + "\n" + lines[1] + "\n" + lines[2].substringBefore('\t') + "\t../escape\n",
            lines.first() + "\n" + lines[1] + "\n" + lines[2].substringBefore('\t') + "\tsaves\n",
            lines.first() + "\n" + lines[1].substringBefore('\t') + "\tsaves\n" +
                lines[1].substringBefore('\t').reversed() + "\tsaves-2",
        )
        for (content in broken) {
            record.writeText(content)
            assertUnverifiable(backup, listOf(b, a), backups)
        }
        record.delete()
        assertUnverifiable(backup, listOf(b, a), backups)
        Files.createSymbolicLink(record.toPath(), outside.toPath())
        assertUnverifiable(backup, listOf(a, b), backups)
        assertEquals("a-original", text(a))
        assertEquals("b-original", text(b))
        assertEquals(good, outside.readText())
    }

    @Test
    fun `a copy goes to a new folder in the destination`() {
        val source = saves()
        val destination = temp.newFolder("usb")
        val (first, _) = SaveBackups.copyTo(listOf(source), destination, "MGQ Paradox saves")
        val (second, _) = SaveBackups.copyTo(listOf(source), destination, "MGQ Paradox saves")
        assertEquals("MGQ Paradox saves", first.name)
        assertEquals("MGQ Paradox saves 2", second.name)
        assertEquals("two", File(second, "saves/sub/slot2.sav").readText())
    }
}
