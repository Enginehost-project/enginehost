package dev.enginehost

/** Presentation only: no setting values or second copy of a preference. */
internal class SettingsNavigation(
    val wide: Boolean,
    initial: String?,
    initiallyDetail: Boolean,
    privacyAvailable: Boolean,
) {
    private var privacy = privacyAvailable
    var selected = valid(initial)
        private set
    var detailOpen = initiallyDetail
        private set
    val detailVisible get() = wide || detailOpen
    val categoriesVisible get() = wide || !detailOpen
    val available get() = IDS.filter { it != "privacy" || privacy }

    fun select(id: String): Boolean {
        if (id !in available) return false
        selected = id
        detailOpen = true
        return true
    }

    /** Explicit controller entry from a focused rail category: wide only; unknown, hidden or compact leave state untouched. */
    fun enterFocused(id: String?): Boolean = wide && id != null && select(id)

    fun back(): Boolean {
        if (wide || !detailOpen) return false
        detailOpen = false
        return true
    }

    fun setPrivacyAvailable(value: Boolean) {
        privacy = value
        if (selected !in available) {
            selected = "storage"
            if (!wide) detailOpen = false
        }
    }

    private fun valid(id: String?) = id?.takeIf { it in available } ?: "storage"

    companion object {
        val IDS = listOf("storage", "updates", "appearance", "launch", "text", "privacy", "about")
    }
}
