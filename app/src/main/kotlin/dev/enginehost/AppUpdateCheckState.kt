package dev.enginehost

/** The state of one check: nothing yet, in flight, or ended with its [Completed.result]. */
sealed class CheckStatus<out T> {
    object Idle : CheckStatus<Nothing>()
    object Checking : CheckStatus<Nothing>()
    data class Completed<T>(val result: Result<T>) : CheckStatus<T>()
}

/**
 * A single check's presentation state, generic and free of Android so it is tested on the JVM.
 * Main thread only. [AppUpdateCheckViewModel] keeps one across configuration changes; the
 * resumed screen [attach]es to see the state and every change, and [detach]es when it pauses,
 * so no old screen is held and none is drawn into while hidden.
 */
class CheckModel<T> {
    var state: CheckStatus<T> = CheckStatus.Idle
        private set

    private var observer: ((CheckStatus<T>) -> Unit)? = null

    /** Starts a check, dropping any earlier result (and the old candidate with it); false if one is in flight. */
    fun begin(): Boolean {
        if (state is CheckStatus.Checking) return false
        publish(CheckStatus.Checking)
        return true
    }

    /** Records the answer of the check in flight, once; false when none is. */
    fun complete(result: Result<T>): Boolean {
        if (state !is CheckStatus.Checking) return false
        publish(CheckStatus.Completed(result))
        return true
    }

    /** Puts back [candidate] after an install that did not happen; only over Idle. */
    fun restore(candidate: T): Boolean {
        if (state !is CheckStatus.Idle) return false
        publish(CheckStatus.Completed(Result.success(candidate)))
        return true
    }

    /** Forgets an ended check's result when its candidate is used; never abandons a live check. */
    fun clear(): Boolean {
        if (state is CheckStatus.Checking) return false
        publish(CheckStatus.Idle)
        return true
    }

    fun attach(observer: (CheckStatus<T>) -> Unit) {
        this.observer = observer
        observer(state)
    }

    fun detach(observer: (CheckStatus<T>) -> Unit) {
        if (this.observer === observer) this.observer = null
    }

    private fun publish(next: CheckStatus<T>) {
        state = next
        observer?.invoke(next)
    }
}
