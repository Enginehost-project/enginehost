package dev.enginehost

import android.app.ActivityManager
import android.content.Context
import android.os.Process
import android.os.SystemClock
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants

/**
 * The `:runtime` process games run in, seen from the main process.
 *
 * One game at a time runs there, and a new game starts only in a fresh one
 * (see LaunchActivity). A runtime still alive when a game is about to start
 * belongs to a game that is over: one that is ending, or one whose Java
 * crash Android is still holding. The second can last minutes: the crash
 * handler waits in ActivityManager for a crash dialog that an emulator or a
 * handheld may never show, with the process alive and its main thread
 * stopped, and a game started into it stayed black for over a minute (rig,
 * dq-ehfix-02). Such a process is ended here rather than waited for.
 */
internal object RuntimeProcess {
    /** null means the process observation is unavailable, not an empty runtime list. */
    private fun observe(context: Context): Set<Int>? = runCatching {
        val name = context.packageName + ":runtime"
        val manager = context.getSystemService(ActivityManager::class.java) ?: return null
        val processes = manager.runningAppProcesses ?: return null
        val runtime = processes.filter { it.processName == name }
        if (runtime.any { it.uid != Process.myUid() || it.pid <= 0 }) return null
        runtime.map { it.pid }.toSet()
    }.getOrNull()

    // If the list cannot be observed, do not launch into a possibly live runtime.
    fun alive(context: Context): Boolean = observe(context)?.isNotEmpty() ?: true

    /** Ends only runtime processes that were actually observed under this app's UID. */
    fun kill(context: Context) {
        observe(context)?.forEach(Process::killProcess)
    }

    private fun isGone(pid: Int): Boolean = try {
        Os.kill(pid, 0)
        false
    } catch (e: ErrnoException) {
        // EPERM and all other errors are not evidence of exit.
        e.errno == OsConstants.ESRCH
    }

    /** Read-only proof for an actual, previously observed runtime session. */
    fun provenStopped(context: Context, originalPids: Set<Int>): Boolean =
        RuntimeShutdown.provenStopped(originalPids, { observe(context) }, ::isGone)

    /** Off-main bounded END_GAME, with no kill or crash-note mutation on uncertain initial evidence. */
    fun stop(context: Context): RuntimeShutdown.Result = RuntimeShutdown.stop(
        observe = { observe(context) },
        gone = ::isGone,
        requestStop = { original ->
            // Refuse to touch a newly appeared runtime. Do not signal PIDs that
            // have since disappeared from our own process list.
            val stillObserved = observe(context)
            if (stillObserved == null || !original.containsAll(stillObserved)) false
            else {
                if (stillObserved.isNotEmpty()) {
                    CrashWatch.quit(context)
                    stillObserved.forEach(Process::killProcess)
                }
                true
            }
        },
        nowMs = SystemClock::elapsedRealtime,
        sleepMs = Thread::sleep,
    )
}
