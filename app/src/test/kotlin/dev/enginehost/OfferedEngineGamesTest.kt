package dev.enginehost

import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.nio.file.Files

class OfferedEngineGamesTest {
    @get:Rule val temp = TemporaryFolder()

    private fun snapshot(paths: List<Any>, complete: Boolean = true, ready: Boolean = true): JSONObject {
        val games = JSONArray()
        paths.forEach { games.put(JSONObject().put("path", it)) }
        return JSONObject().put("ready", ready).put("complete", complete).put("games", games)
    }

    @Test
    fun `an unready or incomplete list cannot remove a previously registered game`() {
        val old = File(temp.root, "old").absolutePath
        assertNull(OfferedEngineGames.parse(snapshot(emptyList(), ready = false)))
        val partial = OfferedEngineGames.parse(snapshot(emptyList(), complete = false))!!
        assertTrue(OfferedEngineGames.plan(partial, setOf(old), setOf(old)).dropped.isEmpty())
        val invalid = OfferedEngineGames.parse(snapshot(listOf("relative", 4)))!!
        assertFalse(invalid.complete)
        assertTrue(OfferedEngineGames.plan(invalid, setOf(old), setOf(old)).dropped.isEmpty())
        val missingFlag = snapshot(emptyList()).apply { remove("complete") }
        assertFalse(OfferedEngineGames.parse(missingFlag)!!.complete)
    }

    @Test
    fun `offered aliases cannot make duplicate rows for the same local game`() {
        val game = temp.newFolder("Game")
        val alias = File(temp.root, "Alias")
        Files.createSymbolicLink(alias.toPath(), game.toPath())
        val current = OfferedEngineGames.parse(snapshot(listOf(game.path, alias.path)))!!
        assertEquals(listOf(game.path), OfferedEngineGames.plan(current, emptySet(), emptySet()).added)
        val aliasOnly = OfferedEngineGames.parse(snapshot(listOf(alias.path)))!!
        assertEquals(listOf(alias.path), OfferedEngineGames.plan(aliasOnly, emptySet(), emptySet()).added)
        assertTrue(OfferedEngineGames.plan(current, setOf(game.canonicalPath), emptySet()).added.isEmpty())
        assertTrue(OfferedEngineGames.plan(current, setOf(alias.path), emptySet()).added.isEmpty())
    }

    @Test
    fun `only complete absence on an accessible parent permits removing an imported row`() {
        val old = File(temp.root, "gone").path
        val offline = File(temp.root, "offline-card/game").path
        val retained = temp.newFolder("retained").path
        val manual = File(temp.root, "mine").path
        val offered = temp.newFolder("offered").canonicalPath
        val complete = OfferedEngineGames.parse(snapshot(listOf(offered)))!!
        val plan = OfferedEngineGames.plan(complete, setOf(old, offline, retained, manual), setOf(old, offline, retained))
        assertEquals(listOf(offered), plan.added)
        assertEquals(listOf(old), plan.dropped)
    }
}
