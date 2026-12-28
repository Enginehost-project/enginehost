package dev.enginehost

import org.json.JSONObject

/** The optional v1 extension to saves.where. Legacy replies retain their existing behavior. */
internal object SavePrelaunch {
    const val VERSION = "prelaunchVersion"
    const val STATUS = "prelaunchStatus"

    sealed class Result {
        data class Proceed(val inlineJson: String?, val managed: Boolean? = null, val receipt: ManagedSaveReceipt? = null) : Result()
        data class Block(val rememberManaged: Boolean = false) : Result()
    }

    fun resolve(inlineJson: String?, reply: JSONObject?, previouslyManaged: Boolean, identifyRoot: (String) -> ManagedSaveReceipt.Root? = { null }): Result {
        val stated = reply?.optJSONObject("data")
        if (stated?.has(VERSION) == true && reply.opt("ok") != true) return Result.Block(rememberManaged = true)
        val data = reply?.takeIf { it.optBoolean("ok") }?.optJSONObject("data")
        if (data?.has(VERSION) != true) {
            if (previouslyManaged) return Result.Block()
            if (data?.optBoolean("known") != true) return Result.Proceed(inlineJson)
            val root = data.optString("saveRoot").takeIf { !data.isNull("saveRoot") && it.isNotBlank() }
            val synced = data.optBoolean("synced", false)
            if (root == null && !synced) return Result.Proceed(inlineJson)
            val merged = inlineJson?.let(::JSONObject) ?: JSONObject()
            root?.let { merged.put(SaveRoot.KEY, it) }
            if (synced) merged.put(SaveRoot.SYNCED_KEY, true)
            return Result.Proceed(merged.toString())
        }
        if (reply.opt("ok") != true || (data.opt(VERSION) != 1 && data.opt(VERSION) != 1L)) return Result.Block(rememberManaged = true)
        return when (data.opt(STATUS)) {
            "unmanaged" -> if (data.opt("known") == true && data.opt("synced") == false && data.isNull("saveRoot")) Result.Proceed(inlineJson, managed = false)
                else Result.Block(rememberManaged = true)
            "ready" -> {
                if (data.opt("known") != true || data.opt("synced") != true) return Result.Block(rememberManaged = true)
                val receipt = ManagedSaveReceipt.parse(data) ?: return Result.Block(rememberManaged = true)
                if (runCatching { identifyRoot(receipt.root.path) }.getOrNull() != receipt.root)
                    return Result.Block(rememberManaged = true)
                val merged = inlineJson?.let(::JSONObject) ?: JSONObject()
                merged.put(SaveRoot.KEY, receipt.root.path)
                    .put(SaveRoot.SYNCED_KEY, true)
                    .put(SaveRoot.REQUIRED_KEY, true)
                Result.Proceed(merged.toString(), managed = true, receipt = receipt)
            }
            else -> Result.Block(rememberManaged = true)
        }
    }
}
