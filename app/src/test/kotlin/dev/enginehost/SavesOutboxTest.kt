package dev.enginehost

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/** mytop-project/tracker#885: a game-ended save report is kept until droidtop takes it. */
class SavesOutboxTest {
    @get:Rule val temp = TemporaryFolder()

    private val now = 1_000_000_000_000L
    private fun file(): File = File(temp.root, "outbox.json")
    private fun report(path: String = "/sdcard/Games/A", folder: String = "/sdcard/Saves/A", at: Long = now) =
        SavesOutbox.Report(path, folder, "exited", at)

    private fun reply(accepted: Boolean, message: String = "") =
        JSONObject().put("ok", true).put("data", JSONObject().put("accepted", accepted).put("message", message))

    @Test
    fun `a report kept while droidtop is away is sent when it connects`() {
        val f = file()
        SavesOutbox.add(f, report())
        // droidtop not connected: nothing answers, the report stays.
        assertEquals(0, SavesOutbox.deliver(f) { null })
        assertEquals(1, SavesOutbox.pending(f).size)
        // droidtop connects and takes it.
        val sent = mutableListOf<JSONObject>()
        assertEquals(1, SavesOutbox.deliver(f) { sent += it.args(); reply(true) })
        assertTrue(SavesOutbox.pending(f).isEmpty())
        assertFalse(f.exists())
        val args = sent.single()
        assertEquals("/sdcard/Games/A", args.getString("path"))
        assertEquals("/sdcard/Saves/A", args.getString("saveFolder"))
        assertEquals("exited", args.getString("reason"))
        assertEquals(now, args.getLong("endedAtMs"))
        assertFalse("bookkeeping is not sent", args.has("attempts"))
    }

    @Test
    fun `it survives a restart, since it lives in the file`() {
        val f = file()
        SavesOutbox.add(f, report())
        val reread = SavesOutbox.pending(File(f.path))
        assertEquals(listOf(report()), reread)
    }

    @Test
    fun `not ready and an unknown game are retried but an explicitly invalid folder is dropped`() {
        val f = file()
        SavesOutbox.add(f, report(path = "/g/1", folder = "/s/1"))
        SavesOutbox.add(f, report(path = "/g/2", folder = "/s/2"))
        SavesOutbox.add(f, report(path = "/g/3", folder = "/s/3"))
        SavesOutbox.deliver(f) {
            when (it.path) {
                "/g/1" -> reply(false, "OniiDroid's library is not ready yet; tell it again in a moment")
                "/g/2" -> reply(false, "OniiDroid has no game at /g/2")
                else -> reply(false, "OniiDroid takes saves only from a folder in shared storage or on a card")
            }
        }
        assertEquals(listOf("/g/1", "/g/2"), SavesOutbox.pending(f).map { it.path })
        assertTrue(SavesOutbox.pending(f).all { it.attempts == 1 })
    }

    @Test
    fun `a failed call is retried and stops the round`() {
        val f = file()
        SavesOutbox.add(f, report(path = "/g/1", folder = "/s/1"))
        SavesOutbox.add(f, report(path = "/g/2", folder = "/s/2"))
        var asked = 0
        SavesOutbox.deliver(f) { asked++; null }
        assertEquals("no broker: the rest are not tried", 1, asked)
        assertEquals(2, SavesOutbox.pending(f).size)
        // An answer that is not ok (the broker's own failure) is a retry too.
        SavesOutbox.deliver(f) { JSONObject().put("ok", false) }
        assertEquals(2, SavesOutbox.pending(f).size)
    }

    @Test
    fun `a newer end of the same game and folder replaces the older report`() {
        val f = file()
        SavesOutbox.add(f, report(at = now - 1000))
        SavesOutbox.add(f, report(at = now))
        SavesOutbox.add(f, report(folder = "/sdcard/Other"))
        val pending = SavesOutbox.pending(f)
        assertEquals(2, pending.size)
        assertEquals(now, pending.first { it.saveFolder == "/sdcard/Saves/A" }.endedAtMs)
    }

    @Test
    fun `offline reports survive longer than the old caps and more than the old retry limit`() {
        val f = file()
        val veryOld = now - 30L * 24 * 60 * 60 * 1000
        SavesOutbox.add(f, report(path = "/old", at = veryOld))
        repeat(52) { SavesOutbox.add(f, report(path = "/g/$it", folder = "/s/$it")) }
        assertEquals(53, SavesOutbox.pending(f).size)
        assertEquals("/old", SavesOutbox.pending(f).first().path)
        repeat(22) { SavesOutbox.deliver(f) { reply(false, "not ready yet") } }
        assertEquals(53, SavesOutbox.pending(f).size)
        assertTrue(SavesOutbox.pending(f).all { it.attempts == 22 })
        assertEquals(53, SavesOutbox.deliver(f) { reply(true) })
        assertTrue(SavesOutbox.pending(f).isEmpty())
    }

    @Test
    fun `an older worker cannot replace a newer end`() {
        val f = file()
        SavesOutbox.add(f, report(at = now))
        SavesOutbox.add(f, report(at = now - 1000))
        assertEquals(now, SavesOutbox.pending(f).single().endedAtMs)
    }

    @Test
    fun `a slow reply cannot block a new durable report or acknowledge the newer one`() {
        val f = file()
        SavesOutbox.add(f, report(at = now))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val pool = Executors.newFixedThreadPool(2)
        try {
            val delivery = pool.submit<Int> {
                SavesOutbox.deliver(f) {
                    entered.countDown()
                    check(release.await(5, TimeUnit.SECONDS))
                    reply(true)
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            pool.submit { SavesOutbox.add(f, report(at = now + 1000)) }.get(2, TimeUnit.SECONDS)
            assertEquals(now + 1000, SavesOutbox.pending(f).single().endedAtMs)
            release.countDown()
            assertEquals(1, delivery.get(5, TimeUnit.SECONDS))
            assertEquals(now + 1000, SavesOutbox.pending(f).single().endedAtMs)
        } finally {
            release.countDown()
            pool.shutdownNow()
        }
    }

    @Test
    fun `arrival during flush is coalesced into a second round`() {
        val gate = SaveFlushGate()
        assertTrue(gate.start())
        assertFalse(gate.start())
        assertFalse(gate.start())
        assertTrue(gate.finishRound())
        assertFalse(gate.finishRound())
        assertTrue(gate.start())
        assertFalse(gate.finishRound())
    }

    @Test
    fun `outcome reads droidtop's reply`() {
        assertEquals(SavesOutbox.Outcome.RETRY, SavesOutbox.outcome(null))
        assertEquals(SavesOutbox.Outcome.RETRY, SavesOutbox.outcome(JSONObject().put("ok", false)))
        assertEquals(SavesOutbox.Outcome.DELIVERED, SavesOutbox.outcome(reply(true, "steam: uploading")))
        assertEquals(SavesOutbox.Outcome.REFUSED, SavesOutbox.outcome(reply(false, "droidtop takes saves only from a folder in shared storage")))
        assertEquals(SavesOutbox.Outcome.RETRY, SavesOutbox.outcome(reply(false, "droidtop's library is not ready yet; tell it again in a moment")))
    }

    @Test
    fun `damaged reports are preserved for recovery when a new report arrives`() {
        val f = file()
        f.writeText("not json")
        try {
            SavesOutbox.pending(f)
            fail("A corrupt queue cannot be acknowledged as empty")
        } catch (_: java.io.IOException) {}
        SavesOutbox.add(f, report())
        assertEquals(1, SavesOutbox.pending(f).size)
        assertEquals("not json", temp.root.listFiles()!!.single { it.name.startsWith("outbox.json.corrupt-") }.readText())
    }
}
