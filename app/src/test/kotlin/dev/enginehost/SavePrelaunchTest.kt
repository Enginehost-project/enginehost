package dev.enginehost

import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test

class SavePrelaunchTest {
    private fun reply(data: JSONObject) = JSONObject().put("ok", true).put("data", data)
    private fun v1(status: String) = JSONObject().put(SavePrelaunch.VERSION, 1).put(SavePrelaunch.STATUS, status)

    @Test fun `legacy remains compatible unless strict ownership is remembered`() {
        val baseline = """{"engine":"renpy"}"""
        assertEquals(SavePrelaunch.Result.Proceed(baseline), SavePrelaunch.resolve(baseline, null, false))
        assertEquals(SavePrelaunch.Result.Block(), SavePrelaunch.resolve(baseline, null, true))
        val legacy = reply(JSONObject().put("known", true).put("synced", true))
        val result = SavePrelaunch.resolve(baseline, legacy, false) as SavePrelaunch.Result.Proceed
        assertTrue(SaveRoot.synced(result.inlineJson))
        assertFalse(SaveRoot.required(result.inlineJson))
        assertEquals(SavePrelaunch.Result.Block(), SavePrelaunch.resolve(baseline, legacy, true))
    }

    @Test fun `ready returns exact root with strict admission and retains config`() {
        val root = "/storage/emulated/0/saves/paired"
        val identity = ManagedSaveReceipt.Root(root, 17, 52)
        val data = ManagedSaveReceipt("receipt-token-01234567890123456789", "steam:123", "v1", identity).json()
            .put(SavePrelaunch.STATUS, "ready").put("known", true).put("synced", true)
        val result = SavePrelaunch.resolve("""{"engine":"renpy"}""", reply(data), false) { identity } as SavePrelaunch.Result.Proceed
        assertEquals(identity, result.receipt?.root)
        assertEquals("steam:123", result.receipt?.gameId)
        assertEquals(SavePrelaunch.Result.Block(true), SavePrelaunch.resolve(null, reply(data), false) { identity.copy(inode = 53) })
        assertEquals(SavePrelaunch.Result.Block(true), SavePrelaunch.resolve(null, reply(data), false) { null })
        assertEquals(SavePrelaunch.Result.Block(true), SavePrelaunch.resolve(null, reply(data).put("ok", "true"), false) { identity })
        assertEquals(SavePrelaunch.Result.Block(true), SavePrelaunch.resolve(null, reply(data).put("ok", false), false) { identity })
        assertEquals(true, result.managed)
        assertEquals(root, JSONObject(result.inlineJson!!).getString(SaveRoot.KEY))
        assertEquals("renpy", JSONObject(result.inlineJson).getString("engine"))
        assertTrue(SaveRoot.required(result.inlineJson))
        assertTrue(SaveRoot.synced(result.inlineJson))
    }

    @Test fun `malformed or blocked managed admission cannot fall through`() {
        for (data in listOf(v1("blocked"), v1("unexpected"), v1("unmanaged"), v1("ready").put("known", true),
            v1("ready").put("known", true).put("saveRoot", "/data/private"),
            v1("ready").put("known", true).put("synced", true).put("saveRoot", "/storage/emulated/0/saves"),
            v1("ready").put("known", false).put("saveRoot", "/storage/emulated/0/saves"),
            v1("ready").put(SavePrelaunch.VERSION, 2))) {
            assertEquals(SavePrelaunch.Result.Block(rememberManaged = true), SavePrelaunch.resolve(null, reply(data), false))
        }
    }

    @Test fun `only explicit unmanaged releases remembered strict ownership`() {
        assertEquals(SavePrelaunch.Result.Proceed(null, managed = false),
            SavePrelaunch.resolve(null, reply(v1("unmanaged").put("known", true).put("synced", false).put("saveRoot", JSONObject.NULL)), true))
        assertEquals(SavePrelaunch.Result.Block(),
            SavePrelaunch.resolve(null, reply(JSONObject().put("known", false)), true))
    }

    @Test fun `strict root rejects invalid and absent path without creation`() {
        val outside = """{"saveRootRequired":true,"saveRoot":"/data/private"}"""
        assertEquals(SaveRoot.OUTSIDE_SHARED_STORAGE, (SaveRoot.check(outside) as SaveRoot.Check.Refused).reason)
        assertEquals(SaveRoot.MISSING, (SaveRoot.check("""{"saveRootRequired":true}""") as SaveRoot.Check.Refused).reason)
    }
}
