package dev.enginehost

/** Choose a surviving origin after the detail pane closed, never a detached card. */
internal object PanePolicy {
    fun <T : Any> returnFocus(previous: T?, usable: (T) -> Boolean, fallback: () -> T?): T? =
        previous?.takeIf(usable) ?: fallback()
}
