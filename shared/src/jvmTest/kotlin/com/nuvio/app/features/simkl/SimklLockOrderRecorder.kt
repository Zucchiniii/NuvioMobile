package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.features.profiles.ProfileRepository
import java.lang.management.ManagementFactory
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicInteger

/**
 * W4 C3 (10.16.3 lock order; 10.16.4 model property 8; 10.16.5 `SimklLockOrderTest`): records, on
 * the thread that runs it, which of the four ranked monitors it holds and in which order it took
 * them: commit (rank 0) → `SimklAuthRepository.authLock` (1) → `SimklSyncRepository.saveLock` (2) →
 * `stateLock` (3). The Simkl locks are atomicfu `SynchronizedObject`s, which on the JVM are plain
 * monitors, so `ThreadMXBean` reports them with the stack depth of the frame that locked them (a
 * reentrant re-lock is reported again at its own frame). A lower-ranked monitor locked at a
 * shallower frame than a higher-ranked one was taken after it: a violation. Monitors locked in the
 * same frame (nested inline `synchronized` blocks) cannot be ordered this way and are not judged.
 *
 * Probes, all test-only and with no production change: every hold point ([SimklTestHooks.pause]),
 * the gate's active-slot read ([IdentityRuntime.activeSlot], which `withLiveView` calls under the
 * commit lock: a commit request nested under a Simkl lock is seen there), and the save hooks,
 * which must run with neither the commit lock nor `authLock` held.
 */
internal class SimklLockOrderRecorder {
    val violations = CopyOnWriteArrayList<String>()
    val probes = AtomicInteger(0)
    val probesUnderAuthLock = AtomicInteger(0)

    private val bean = ManagementFactory.getThreadMXBean()

    val commit: Any = IdentityLocks.commit
    val authLock: Any = SimklAuthRepository::class.java.getDeclaredField("authLock").let { field ->
        field.isAccessible = true
        checkNotNull(if (java.lang.reflect.Modifier.isStatic(field.modifiers)) field.get(null) else field.get(SimklAuthRepository))
    }
    val saveLock: Any = SimklSyncRepository.saveLock
    val stateLock: Any = SimklSyncRepository.stateLock

    private val ranks: Map<Int, Pair<Int, String>> = mapOf(
        System.identityHashCode(commit) to (0 to "commit"),
        System.identityHashCode(authLock) to (1 to "authLock"),
        System.identityHashCode(saveLock) to (2 to "saveLock"),
        System.identityHashCode(stateLock) to (3 to "stateLock"),
    )

    /** One held ranked monitor: its rank and the depth of the frame that locked it (larger = earlier). */
    data class Held(val rank: Int, val name: String, val depth: Int)

    fun held(): List<Held> {
        val info = bean.getThreadInfo(longArrayOf(Thread.currentThread().id), true, false).firstOrNull() ?: return emptyList()
        return info.lockedMonitors.mapNotNull { monitor ->
            ranks[monitor.identityHashCode]?.let { (rank, name) -> Held(rank, name, monitor.lockedStackDepth) }
        }
    }

    /** Judges the current thread's ranked monitors at [where]. */
    fun probe(where: String) {
        probes.incrementAndGet()
        val held = held()
        if (held.any { it.rank == 1 }) probesUnderAuthLock.incrementAndGet()
        for (earlier in held) {
            for (later in held) {
                if (earlier.rank < later.rank && earlier.depth >= 0 && later.depth >= 0 && earlier.depth < later.depth) {
                    violations += "$where: ${earlier.name} (rank ${earlier.rank}) taken after ${later.name} (rank ${later.rank}) on ${Thread.currentThread().name}"
                }
            }
        }
    }

    /** A save hook: no commit lock and no `authLock` may be held around the file write (10.16.3, Hooks). */
    fun probeOutsideOuterLocks(where: String) {
        probe(where)
        val held = held().filter { it.rank <= 1 }
        if (held.isNotEmpty()) violations += "$where: ran under ${held.map { it.name }}"
    }

    /** Installs the probes; [hold] (optional) runs after the probe at each hold point. */
    fun install(hold: ((String) -> Unit)? = null) {
        SimklTestHooks.pauseForTest = { point ->
            probe(point)
            hold?.invoke(point)
        }
        IdentityRuntime.activeSlot = {
            probe("liveView")
            ProfileRepository.activeProfileId
        }
        SimklSyncRepository.beforeSaveHook = { probeOutsideOuterLocks("beforeSave") }
        SimklSyncRepository.afterSaveHook = { probeOutsideOuterLocks("afterSave") }
    }

    fun uninstall() {
        SimklTestHooks.pauseForTest = null
        IdentityRuntime.activeSlot = { ProfileRepository.activeProfileId }
        SimklSyncRepository.beforeSaveHook = {}
        SimklSyncRepository.afterSaveHook = {}
    }
}
