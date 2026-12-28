package dev.enginehost

import org.json.JSONObject

/** The broker's exact, one-launch managed save admission; never derived from inline caller config. */
internal data class ManagedSaveReceipt(
    val token: String,
    val gameId: String,
    val gameVersion: String,
    val root: Root,
) {
    data class Root(val path: String, val device: Long, val inode: Long)

    init {
        require(TOKEN.matches(token) && text(gameId) != null && text(gameVersion) != null)
        require(root.path.length <= 4096 && SaveRoot.acceptable(root.path) && root.device >= 0 && root.inode > 0)
    }

    fun json(): JSONObject = JSONObject().put(SavePrelaunch.VERSION, 1)
        .put("launchReceipt", token).put("gameId", gameId).put("gameVersion", gameVersion)
        .put("saveRoot", root.path).put("rootDevice", root.device).put("rootInode", root.inode)

    companion object {
        private val TOKEN = Regex("[A-Za-z0-9_-]{32,128}")
        private fun text(value: Any?): String? = (value as? String)?.takeIf {
            it.isNotBlank() && it.length <= 256 && it.none(Char::isISOControl)
        }
        private fun integer(value: Any?): Long? = when (value) {
            is Int -> value.toLong()
            is Long -> value
            else -> null
        }

        fun parse(data: JSONObject): ManagedSaveReceipt? {
            if (integer(data.opt(SavePrelaunch.VERSION)) != 1L) return null
            val token = (data.opt("launchReceipt") as? String)?.takeIf(TOKEN::matches) ?: return null
            val key = text(data.opt("gameId")) ?: return null
            val version = text(data.opt("gameVersion")) ?: return null
            val root = (data.opt("saveRoot") as? String)?.takeIf { it.length <= 4096 && SaveRoot.acceptable(it) } ?: return null
            val dev = integer(data.opt("rootDevice"))?.takeIf { it >= 0 } ?: return null
            val ino = integer(data.opt("rootInode"))?.takeIf { it > 0 } ?: return null
            return ManagedSaveReceipt(token, key, version, Root(root, dev, ino))
        }
    }
}
