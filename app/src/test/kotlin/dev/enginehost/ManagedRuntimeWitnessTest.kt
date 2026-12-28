package dev.enginehost

import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.nio.file.Files

class ManagedRuntimeWitnessTest {
    private val root = ManagedSaveReceipt.Root("/storage/emulated/0/saves/fixture", 17, 52)
    private val receipt = ManagedSaveReceipt("receipt-token-01234567890123456789", "steam:123", "v1", root)
    private val witness = ManagedRuntimeWitness(receipt, "/storage/emulated/0/games/fixture", 123)

    @Test fun `runtime witness is exact and cannot replace an earlier receipt`() {
        val dir = Files.createTempDirectory("enginehost-runtime-witness").toFile()
        try {
            assertTrue(ManagedRuntimeWitness.record(dir, witness))
            assertEquals(witness, ManagedRuntimeWitness.read(dir, receipt))
            assertFalse(ManagedRuntimeWitness.record(dir, witness.copy(pid = 456)))
            assertEquals(witness, ManagedRuntimeWitness.read(dir, receipt))
            assertNull(ManagedRuntimeWitness.read(dir, receipt.copy(gameVersion = "v2")))
            assertFalse(witness.matches(receipt, "/storage/emulated/0/games/other"))
            assertEquals(listOf(witness), ManagedRuntimeWitness.pending(dir))
            assertTrue(ManagedRuntimeWitness.retire(dir, receipt))
            assertNull(ManagedRuntimeWitness.read(dir, receipt))
            assertTrue(ManagedRuntimeWitness.pending(dir).isEmpty())
            assertFalse(ManagedRuntimeWitness.record(dir, witness.copy(pid = 456)))
            val other = witness.copy(receipt = receipt.copy(token = "another-token-01234567890123456789"))
            assertTrue(ManagedRuntimeWitness.record(dir, other))
            assertTrue(ManagedRuntimeWitness.retire(dir, other.receipt, blocked = true))
            assertTrue(ManagedRuntimeWitness.pending(dir).isEmpty())
            assertFalse(ManagedRuntimeWitness.record(dir, other))
        } finally { dir.deleteRecursively() }
    }

    @Test fun `durable managed reports do not downgrade and cannot replace legacy or another launch`() {
        val dir = Files.createTempDirectory("enginehost-managed-outbox").toFile()
        val file = File(dir, "outbox.json")
        try {
            val managed = SavesOutbox.Report(witness.gamePath, root.path, "exited", 10L, witness = witness)
            val legacy = SavesOutbox.Report(witness.gamePath, root.path, "exited", 20L)
            val next = managed.copy(endedAtMs = 30L, witness = witness.copy(receipt = receipt.copy(token = "another-token-01234567890123456789"), pid = 456))
            SavesOutbox.add(file, managed)
            SavesOutbox.add(file, legacy)
            SavesOutbox.add(file, next)
            assertEquals(3, SavesOutbox.pending(file).size)
            assertEquals(managed, SavesOutbox.Report.fromJson(managed.toJson()))
            val args = managed.args()
            assertEquals(receipt.token, args.getString("launchReceipt"))
            assertEquals(1, args.getInt(SavePrelaunch.VERSION))
            assertEquals(123, args.getInt("runtimePid"))
            assertNull(SavesOutbox.Report.fromJson(managed.toJson().also { copy -> copy.remove("launchReceipt") }))
            val accepted = org.json.JSONObject().put("ok", true).put("data", org.json.JSONObject().put("accepted", true))
            val sent = mutableListOf<SavesOutbox.Report>()
            assertEquals(1, SavesOutbox.deliver(file, eligible = { it.witness == null }) { report -> sent += report; accepted })
            assertEquals(listOf(legacy), sent)
            assertEquals(listOf(managed, next), SavesOutbox.pending(file))
        } finally { dir.deleteRecursively() }
    }
}
