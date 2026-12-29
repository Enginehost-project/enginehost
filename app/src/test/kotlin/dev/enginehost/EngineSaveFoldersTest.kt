package dev.enginehost

import java.io.File
import java.nio.file.Files
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class EngineSaveFoldersTest {
    private val root: File = Files.createTempDirectory("saves").toFile().canonicalFile

    @Test
    fun aFolderTheEngineNamesInsideTheSaveRootIsKept() {
        val godot = File(root, "godot/app_userdata/Goodbye Eternity")
        assertEquals(godot, EngineSaveFolders.within(root, godot))
    }

    @Test
    fun theSaveRootItselfIsKept() {
        assertEquals(root, EngineSaveFolders.within(root, root))
    }

    @Test
    fun aFolderOutsideTheSaveRootIsIgnored() {
        assertNull(EngineSaveFolders.within(root, File(root.parentFile, "elsewhere")))
        assertNull(EngineSaveFolders.within(root, File(root, "../elsewhere")))
        assertNull(EngineSaveFolders.within(root, File(root.path + "-sibling")))
    }

    @Test
    fun managedFinishReportsTheWholePlannedRootEvenWhenTheEngineReportedAChild() {
        val child = EngineSaveFolders.within(root, File(root, "godot/app_userdata/x"))
        assertEquals(root.path, EngineSaveFolders.finishFolder(root.path, child, managed = true))
    }

    @Test
    fun legacyFinishKeepsTheRecordedContainedFolder() {
        val child = EngineSaveFolders.within(root, File(root, "godot/app_userdata/x"))
        assertEquals(child?.path, EngineSaveFolders.finishFolder(root.path, child, managed = false))
        assertEquals(root.path, EngineSaveFolders.finishFolder(root.path, null, managed = false))
    }

    @Test
    fun aManagedMismatchedRootStaysDistinctForTheExactReceiptCheck() {
        val other = File(root.parentFile, "elsewhere").path
        // finishFolder never rewrites the planned root; reportManagedChanged's
        // exact receipt.root.path comparison still refuses a different one.
        assertEquals(other, EngineSaveFolders.finishFolder(other, File(root, "x"), managed = true))
    }

    @Test
    fun aRelativePathIsIgnored() {
        assertNull(EngineSaveFolders.within(root, File("godot/app_userdata/x")))
    }
}
