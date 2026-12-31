package dev.enginehost

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.File
import java.io.IOException

/** The isolated runtime's save stages, over a temporary folder with synthetic saves only. */
class WriteStagesTest {
    private fun folder(): File = createTempDir(prefix = "stages-test").also { it.deleteOnExit() }

    private fun stagesIn(dir: File): List<String> = dir.walk().filter { it.isFile && WriteStages.isStage(it.name) }.map { it.name }.toList()

    @Test
    fun `a committed write replaces the save and leaves no stage`() {
        val root = folder()
        val target = File(root, "slot1.sav").apply { writeText("old") }
        val stages = WriteStages()
        stages.stage("slot1.sav", target).writeText("new")
        assertEquals("old", target.readText())
        stages.commit("slot1.sav", target)
        assertEquals("new", target.readText())
        assertEquals(emptyList<String>(), stagesIn(root))
        stages.discardAll()
    }

    @Test
    fun `an aborted write leaves the save as it was and no stage`() {
        val root = folder()
        val target = File(root, "slot1.sav").apply { writeText("old") }
        val stages = WriteStages()
        stages.stage("slot1.sav", target).writeText("half")
        stages.abort("slot1.sav")
        assertEquals("old", target.readText())
        assertEquals(emptyList<String>(), stagesIn(root))
        assertEquals(0, stages.openCount)
        stages.discardAll()
    }

    @Test
    fun `a session that ends with writes open deletes them unpublished`() {
        val root = folder()
        File(root, "Sub").mkdirs()
        val stages = WriteStages()
        stages.stage("a.sav", File(root, "a.sav")).writeText("a")
        stages.stage("Sub/b.sav", File(root, "Sub/b.sav")).writeText("b")
        assertEquals(2, stagesIn(root).size)
        stages.discardAll()
        assertEquals(emptyList<String>(), stagesIn(root))
        assertFalse(File(root, "a.sav").exists())
        assertFalse(File(root, "Sub/b.sav").exists())
    }

    @Test
    fun `two sessions writing the same save never share a stage`() {
        // A restart while the old runtime is still going: both write slot1.sav at once.
        val root = folder()
        val target = File(root, "slot1.sav")
        val old = WriteStages()
        val new = WriteStages()
        val oldStage = old.stage("slot1.sav", target).apply { writeText("old session") }
        val newStage = new.stage("slot1.sav", target).apply { writeText("new session") }
        assertNotEquals(oldStage, newStage)
        assertEquals("old session", oldStage.readText())
        // The old session dies uncommitted; the new one's save is untouched and lands.
        old.discardAll()
        assertTrue(newStage.isFile)
        new.commit("slot1.sav", target)
        assertEquals("new session", target.readText())
        assertEquals(emptyList<String>(), stagesIn(root))
        new.discardAll()
    }

    @Test
    fun `a commit with no open write or a failed move publishes nothing and keeps no stage`() {
        val root = folder()
        val stages = WriteStages()
        val target = File(root, "slot1.sav")
        try {
            stages.commit("slot1.sav", target)
            throw AssertionError("committed a write that was never opened")
        } catch (_: IOException) {
        }
        // A destination that is a non-empty folder cannot be replaced by a file.
        File(root, "slot2.sav/inner").mkdirs()
        stages.stage("slot2.sav", File(root, "slot2.sav")).writeText("x")
        try {
            stages.commit("slot2.sav", File(root, "slot2.sav"))
            throw AssertionError("moved a stage over a folder")
        } catch (_: IOException) {
        }
        assertEquals(emptyList<String>(), stagesIn(root))
        assertEquals(0, stages.openCount)
        stages.discardAll()
    }

    @Test
    fun `a sweep removes only stale stages of sessions that are gone`() {
        val root = folder()
        File(root, "Sub").mkdirs()
        val now = System.currentTimeMillis()
        val old = now - WriteStages.STALE_MS - 1000
        // Left by a session that died with the process: an old-format name and a tokened one.
        val legacy = File(root, "a.sav${WriteStages.SUFFIX}").apply { writeText("x"); setLastModified(old) }
        val dead = File(root, "Sub/b.sav.0123456789ab${WriteStages.SUFFIX}").apply { writeText("x"); setLastModified(old) }
        // A fresh stage, perhaps another process's session ending right now: kept.
        val fresh = File(root, "c.sav.ba9876543210${WriteStages.SUFFIX}").apply { writeText("x") }
        // A live session's stage, however old: kept.
        val live = WriteStages()
        val liveStage = live.stage("d.sav", File(root, "d.sav")).apply { writeText("x"); setLastModified(old) }
        // An ordinary save is never touched.
        val save = File(root, "e.sav").apply { writeText("keep"); setLastModified(old) }

        assertEquals(2, WriteStages.sweep(root, now))
        assertFalse(legacy.exists())
        assertFalse(dead.exists())
        assertTrue(fresh.exists())
        assertTrue(liveStage.exists())
        assertEquals("keep", save.readText())
        live.discardAll()
    }
}
