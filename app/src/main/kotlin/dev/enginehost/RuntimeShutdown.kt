package dev.enginehost

/** A runtime's disappearance from ActivityManager alone is not proof the process exited. */
internal object RuntimeShutdown {
    const val TIMEOUT_MS = 2_500L
    private const val POLL_MS = 50L

    enum class Result { Ended, NotRunning, Unconfirmed }

    /** A nonempty set of original runtime PIDs is required for a stopped-process receipt. */
    fun provenStopped(originalPids: Set<Int>, observe: () -> Set<Int>?, gone: (Int) -> Boolean): Boolean {
        if (originalPids.isEmpty() || originalPids.any { it <= 0 }) return false
        return runCatching {
            observe() == emptySet<Int>() && originalPids.all(gone) && observe() == emptySet<Int>()
        }.getOrDefault(false)
    }

    /** Called off main. An unknown initial observation authorizes no stop request. */
    fun stop(
        observe: () -> Set<Int>?,
        gone: (Int) -> Boolean,
        requestStop: (Set<Int>) -> Boolean,
        nowMs: () -> Long,
        sleepMs: (Long) -> Unit,
        timeoutMs: Long = TIMEOUT_MS,
    ): Result {
        val started = nowMs()
        val original = runCatching(observe).getOrNull() ?: return Result.Unconfirmed
        if (original.any { it <= 0 }) return Result.Unconfirmed
        if (nowMs() - started >= timeoutMs) return Result.Unconfirmed
        if (original.isEmpty()) return Result.NotRunning
        if (!runCatching { requestStop(original) }.getOrDefault(false)) return Result.Unconfirmed
        while (nowMs() - started < timeoutMs) {
            if (provenStopped(original, observe, gone) && nowMs() - started < timeoutMs) return Result.Ended
            val remaining = timeoutMs - (nowMs() - started)
            if (remaining <= 0) break
            try {
                sleepMs(minOf(POLL_MS, remaining))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                return Result.Unconfirmed
            }
        }
        return Result.Unconfirmed
    }
}
