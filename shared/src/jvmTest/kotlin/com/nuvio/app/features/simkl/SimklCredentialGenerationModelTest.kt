package com.nuvio.app.features.simkl

import com.nuvio.app.core.identity.AccountKey
import com.nuvio.app.core.identity.BarrierState
import com.nuvio.app.core.identity.IdentityGate
import com.nuvio.app.core.identity.IdentityLocks
import com.nuvio.app.core.identity.IdentityRuntime
import com.nuvio.app.core.identity.IdentityScope
import com.nuvio.app.core.identity.TransitionKind
import com.nuvio.app.core.identity.WorkStamp
import com.nuvio.app.core.profile.ActiveProfileIdProvider
import com.nuvio.app.core.profile.ActiveProfileProvider
import com.nuvio.app.features.profiles.ProfileRepository
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.A
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.B
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.HOLD_TIMEOUT_S
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.json
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.keys
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.ok
import com.nuvio.app.features.simkl.SimklBarrierFixture.Companion.seeded
import com.nuvio.app.features.tracking.TrackingExternalIds
import com.nuvio.app.features.tracking.TrackingMediaKind
import com.nuvio.app.features.tracking.TrackingMediaReference
import co.touchlab.kermit.LogWriter
import co.touchlab.kermit.Logger
import co.touchlab.kermit.Severity
import kotlinx.coroutines.runBlocking
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * W4 C3 (docs/batch-scope-identity-spec.md 10.16.4 `SimklCredentialGenerationModelTest`): a walk
 * over the **real** Simkl repositories in barrier mode, with the fake gate of [SimklBarrierFixture]
 * (driven here), the fake engine, the JVM storages and a fake active-profile provider at which a
 * switch can land inside a save ([Ev.LIVE_SWITCH]). Every sequence of events up to [MAX_LENGTH]
 * from [Ev] is replayed from the same seeded start (A and B connected, A active, one snapshot
 * operation and one auth operation already captured for A, so the sinks need no capture event
 * first), and after every event the properties below are checked against an independent model.
 *
 * Bound (10.16.4 says "up to six events"; that walk does not fit the suite's 60 s budget on the
 * real repositories): sequences of up to [MAX_LENGTH] = 3 events, every enabled event at every
 * position; the test reports the number of sequences it ran and asserts it is above
 * [MIN_SEQUENCES]. Every deliberate break of 10.16.4 for the properties modelled here is reachable
 * within three events of the seeded start (see `breaks.txt`).
 *
 * Properties (stated as guard verdicts; an admitted effect still runs its existing preconditions):
 * - P1 an auth sink (the watermark/settings step) or a 401 for credential c is admitted iff the
 *   identity commits and c is current.
 * - P2 a snapshot sink's **publication** for c is admitted iff the identity commits, c is current
 *   and the snapshot generation is unchanged since the operation began; its **verdict and save**
 *   the same (the sink is split at `afterSaveHook`, outside every lock, so other events land
 *   between the save and the publication).
 * - P3 every credential change (install, 401, disconnect) moves both generations in its step.
 * - P4 a request passes its pre-send check iff its identity commits and its credential is current,
 *   and carries its operation's token (the request is split at `afterPreSend`).
 * - P5 no storage write lands on a slot other than its operation's profile or its stamped clear's
 *   (the live-slot destination mutant is caught by [Ev.LIVE_SWITCH] before a save).
 * - P6 an operation is captured only when its entry's requested profile equals its stamp's slot
 *   (the entry takes its stamp at [Ev.ENTRY]; a switch can land before the capture).
 * - P8 the lock order commit → authLock → saveLock → stateLock holds at every probe
 *   ([SimklLockOrderRecorder]).
 * Not in this walk (each has its own schedule test, 10.16.5): P7 (flow and install writes inside
 * one publication step: `SimklAuthPublicationTest`, `SimklDeviceFlowTest` (a2), (a3)), P9 (flow
 * stamp: `SimklDeviceFlowTest` (d)), P10 (claims: `SimklLoaderClosedGateTest`,
 * `SimklLoaderStrandTest`), P11 (best-effort hygiene: `SimklDeviceFlowTest` (e)–(k)); expiry at
 * capture (`SimklExpiryClearTest`).
 */
class SimklCredentialGenerationModelTest {
    private val fx = SimklBarrierFixture()
    private val recorder = SimklLockOrderRecorder()

    enum class Ev {
        SWITCH, LIVE_SWITCH, WINDOW, ACCOUNT, DISCONNECT, INSTALL, UNAUTHORIZED, RELOAD_SYNC,
        ENTRY, BEGIN_SNAPSHOT, BEGIN_AUTH, AUTH_SINK, SINK_SAVE, SINK_PUBLISH, REQUEST_CHECK, REQUEST_SEND,
    }

    private class Cred(val credential: SimklCredential) {
        var stale = false
    }

    private class SnapOp(val op: SimklSnapshotOperation, val cred: Cred) {
        var syncMoved = false
    }

    private class Worker(val thread: Thread, val reached: CountDownLatch, val release: CountDownLatch) {
        @Volatile var done = false
    }

    private inner class World {
        var active = A
        var account: AccountKey = ACCOUNT_1
        var accounts = 1
        val token = mutableMapOf<Int, String?>()
        val creds = mutableListOf<Cred>()
        val ops = mutableListOf<SnapOp>()
        var snap: SnapOp? = null
        var auth: Pair<SimklAuthOperation, Cred>? = null
        var lastCred: Cred? = null
        var entry: Pair<WorkStamp?, Int>? = null
        @Volatile var liveArmed = false
        @Volatile var liveFired = false
        var sink: Pair<Worker, SnapOp>? = null
        var sinkKey: String? = null
        var request: Triple<Worker, Cred, Int>? = null
        var counter = 0
        val trace = mutableListOf<Ev>()
    }

    @Volatile private var world = World()

    /**
     * The sink's publish-section refusals (`[Simkl] simklMutationCommit refused …`, logged once per
     * site, reason and snapshot generation; the generation only grows, so within one sequence of
     * three events a refused publication is always logged). The publication's verdict is read
     * here because a refused-but-equal publication would leave the state unchanged either way.
     */
    private val sinkRefusals = CopyOnWriteArrayList<String>()
    private val logWriter = object : LogWriter() {
        override fun log(severity: Severity, message: String, tag: String, throwable: Throwable?) {
            if (message.startsWith("[Simkl] simklMutationCommit refused")) sinkRefusals += message
        }
    }
    private var savedWriters = Logger.config.logWriterList

    @BeforeTest fun setUp() {
        fx.setUp()
        savedWriters = Logger.config.logWriterList
        Logger.addLogWriter(logWriter)
        recorder.install { point ->
            val request = world.request
            if (point == SimklTestHooks.AFTER_PRE_SEND && request != null && Thread.currentThread() === request.first.thread) {
                request.first.reached.countDown()
                check(request.first.release.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "request hold timed out" }
            }
        }
        val afterSave = SimklSyncRepository.afterSaveHook
        SimklSyncRepository.afterSaveHook = {
            afterSave()
            val sink = world.sink
            // The commit runs on the commit dispatcher, not on the sink's own thread: the one sink
            // in flight is held at its first save (no other save runs while it is pending).
            if (sink != null && sink.first.reached.count > 0L) {
                sink.first.reached.countDown()
                check(sink.first.release.await(HOLD_TIMEOUT_S, TimeUnit.SECONDS)) { "sink hold timed out" }
            }
        }
        ActiveProfileProvider.provider = ActiveProfileIdProvider {
            val w = world
            val sinkPending = w.sink?.first?.reached?.count == 1L
            if (w.liveArmed && sinkPending &&
                Thread.holdsLock(SimklSyncRepository.saveLock) && !Thread.holdsLock(IdentityLocks.commit)
            ) {
                // A switch lands at this live-slot read (inside a save, after its isCurrent check).
                w.liveArmed = false
                w.liveFired = true
                val switcher = thread(name = "simkl-model-live-switch", isDaemon = true) { switch(w) }
                switcher.join(HOLD_TIMEOUT_S * 1_000)
            }
            ProfileRepository.activeProfileId
        }
    }

    @AfterTest fun tearDown() {
        releaseWorkers(world)
        recorder.uninstall()
        Logger.setLogWriters(savedWriters)
        fx.tearDown()
    }

    // --- The gate and the world -------------------------------------------------

    private fun openGate(slot: Int, account: AccountKey) {
        val current = IdentityRuntime.snapshot()
        IdentityRuntime.setForTest(
            BarrierState.initial(slot).copy(
                scope = IdentityScope(account, slot),
                latestAccount = account,
                epoch = current.epoch.next(),
            ),
        )
    }

    private fun stampCommits(stamp: WorkStamp?): Boolean = stamp != null && IdentityGate.stamp() == stamp

    private fun credentialMoved(w: World) = w.creds.forEach { it.stale = true }
    private fun syncMoved(w: World) = w.ops.forEach { it.syncMoved = true }

    /** A profile switch as the barrier and the fan-out run it: the slot write, then both loads. */
    private fun switch(w: World) {
        val next = if (w.active == A) B else A
        IdentityLocks.withCommit {
            openGate(next, w.account)
            ProfileRepository.selectProfile(next)
        }
        SimklAuthRepository.onProfileChanged(next)
        SimklSyncRepository.onProfileChanged()
        w.active = next
        credentialMoved(w)
        syncMoved(w)
    }

    private fun movie(n: Int) = TrackingMediaReference(
        kind = TrackingMediaKind.MOVIE,
        title = "Fake Film Model $n",
        ids = TrackingExternalIds(imdb = "tt95000$n"),
    )

    private fun movieKey(n: Int) = "movies:imdb:tt95000$n"

    private fun receipt(n: Int): SimklMutationReceipt = SimklApiResponse(
        status = 200,
        body = """{"added":{"movies":[{"to":"plantowatch","title":"Fake Film Model $n","ids":{"imdb":"tt95000$n"}}]}}""",
        headers = emptyMap(),
    ).toListMutationReceipt(listOf(movie(n)), json)

    private fun authPayload(profile: Int): String? = SimklAuthStorage.loadPayload(profile)
    private fun snapshotFile(profile: Int): String? = SimklSyncStorage.loadPayload(profile)

    private fun staticField(owner: Any, name: String): Any? {
        val field = owner::class.java.getDeclaredField(name)
        field.isAccessible = true
        return if (java.lang.reflect.Modifier.isStatic(field.modifiers)) field.get(null) else field.get(owner)
    }

    private fun credentialGeneration(): Long = staticField(SimklAuthRepository, "credentialGeneration") as Long

    private fun syncGeneration(): Long = when (val value = staticField(SimklSyncRepository, "profileGeneration")) {
        is Long -> value
        null -> error("no profileGeneration")
        else -> value::class.java.getMethod("getValue").invoke(value) as Long
    }

    private fun resetRateLimits() {
        for (name in listOf("nextGetAtEpochMs", "nextPostAtEpochMs")) {
            val field = SimklApiClient::class.java.getDeclaredField(name)
            field.isAccessible = true
            field.setLong(SimklApi.client, 0L)
        }
    }

    /**
     * The real install step (`installAuthorizedToken`, the device flow's admitted install) for a
     * flow current on the active profile: its flow identity is read from the repository and its
     * stamp is the live one. The PIN request and poll before it are not part of this walk.
     */
    private fun install(profile: Int, token: String): SimklCredential? {
        val flowGeneration = staticField(SimklAuthRepository, "deviceFlowGeneration") as Long
        val profileGeneration = staticField(SimklAuthRepository, "profileGeneration") as Long
        val stamp = IdentityGate.stamp() ?: return null
        val method = SimklAuthRepository::class.java.declaredMethods.single { it.name == "installAuthorizedToken" }
        method.isAccessible = true
        return method.invoke(
            SimklAuthRepository,
            SimklPinPollOutcome.Authorized(accessToken = token, tokenType = "bearer", expiresInSeconds = null),
            profile,
            SimklFlowCheck.Expected(SimklFlowGen(flowGeneration, profileGeneration), stamp),
        ) as SimklCredential?
    }

    private fun releaseWorkers(w: World) {
        w.sink?.first?.let { it.release.countDown(); it.thread.join(HOLD_TIMEOUT_S * 1_000) }
        w.request?.first?.let { it.release.countDown(); it.thread.join(HOLD_TIMEOUT_S * 1_000) }
        w.sink = null
        w.request = null
    }

    /** Waits (bounded) until [worker] reached its hold or finished; true when it is held. */
    private fun awaitHeldOrDone(worker: Worker): Boolean {
        val deadline = System.currentTimeMillis() + HOLD_TIMEOUT_S * 1_000
        while (System.currentTimeMillis() < deadline) {
            if (worker.reached.await(2, TimeUnit.MILLISECONDS)) return true
            if (worker.done) return worker.reached.count == 0L
        }
        fail("worker neither held nor done")
    }

    /** The seeded start of every sequence. */
    private fun reset(): World {
        releaseWorkers(world)
        val w = World()
        world = w
        SimklAuthRepository.clearLocalState()
        SimklSyncRepository.clearLocalState()
        for (profile in listOf(A, B)) {
            SimklAuthStorage.removeProfile(profile)
            SimklSyncStorage.removeProfile(profile)
        }
        IdentityLocks.withCommit {
            openGate(A, ACCOUNT_1)
            ProfileRepository.selectProfile(A)
        }
        resetRateLimits()
        fx.engine.calls.clear()
        fx.engine.respond = { call ->
            when (call.path) {
                "/users/settings" -> ok("""{"user":{"name":"fake-model-name"}}""")
                "/sync/playback" -> ok("[]")
                else -> ok("{}")
            }
        }
        w.token[A] = "fake-model-token-a0"
        w.token[B] = "fake-model-token-b0"
        fx.connect(A, w.token[A]!!, hasFetchedUserSettings = true, settingsWatermark = "fake-wm-0")
        fx.connect(B, w.token[B]!!, hasFetchedUserSettings = true, settingsWatermark = "fake-wm-0")
        fx.storeSnapshot(A, seeded(showId = 101))
        fx.storeSnapshot(B, seeded(showId = 202))
        SimklAuthRepository.onProfileChanged(A)
        SimklSyncRepository.onProfileChanged()
        val stamp = fx.stamp()
        val op = checkNotNull(SimklSyncRepository.beginSnapshotOperation(stamp, A, null, "modelSeed")) { "seed snapshot operation" }
        val opCred = Cred(op.credential).also(w.creds::add)
        w.snap = SnapOp(op, opCred).also(w.ops::add)
        val authOp = checkNotNull(SimklAuthRepository.beginAuthOperation(stamp, A, "modelSeed")) { "seed auth operation" }
        w.auth = authOp to Cred(authOp.credential).also(w.creds::add)
        w.lastCred = w.auth!!.second
        recorder.violations.clear()
        return w
    }

    private fun enabled(w: World): List<Ev> = Ev.entries.filter { ev ->
        when (ev) {
            Ev.LIVE_SWITCH -> !w.liveArmed
            Ev.SINK_SAVE -> w.snap != null && w.sink == null
            Ev.SINK_PUBLISH -> w.sink != null
            Ev.REQUEST_CHECK -> w.request == null && w.lastCred != null
            Ev.REQUEST_SEND -> w.request != null
            Ev.UNAUTHORIZED -> w.lastCred != null
            Ev.AUTH_SINK -> w.auth != null && w.request == null
            else -> true
        }
    }

    private fun fail(w: World, property: String, message: String): Nothing =
        fail("$property violated after ${w.trace}: $message")

    // --- One event --------------------------------------------------------------

    private fun step(w: World, ev: Ev) {
        w.trace += ev
        val authBefore = listOf(A, B).associateWith(::authPayload)
        val snapBefore = listOf(A, B).associateWith(::snapshotFile)
        val activeAtEvent = w.active
        // Profiles whose auth payload / snapshot file this event may write (P5).
        val authAllowed = mutableSetOf<Int>()
        val snapAllowed = mutableSetOf<Int>()

        when (ev) {
            Ev.SWITCH -> switch(w)
            Ev.LIVE_SWITCH -> w.liveArmed = true
            Ev.WINDOW -> {
                // An auth window opens and closes on the same account and slot: epoch + 1, no cancel.
                fx.setGate { it.copy(window = TransitionKind.AccountPublished) }
                openGate(w.active, w.account)
            }
            Ev.ACCOUNT -> {
                // A same-slot account change: the wipe in a window, the per-slot sweep, then the new
                // account's gate and the fan-out loads.
                fx.setGate { it.copy(window = TransitionKind.AccountWipe) }
                SimklAuthRepository.clearLocalState()
                SimklSyncRepository.clearLocalState()
                for (profile in listOf(A, B)) {
                    SimklAuthStorage.removeProfile(profile)
                    SimklSyncStorage.removeProfile(profile)
                    w.token[profile] = null
                }
                w.accounts += 1
                w.account = AccountKey.Account("fake-model-user-${w.accounts}")
                openGate(w.active, w.account)
                SimklAuthRepository.onProfileChanged(w.active)
                SimklSyncRepository.onProfileChanged()
                credentialMoved(w)
                syncMoved(w)
                authAllowed += listOf(A, B)
                snapAllowed += listOf(A, B)
            }
            Ev.DISCONNECT -> {
                val credBefore = credentialGeneration()
                val syncBefore = syncGeneration()
                SimklAuthRepository.onDisconnectRequested(w.active)
                if (fx.storedAuth(w.active)?.accessToken != null) fail(w, "P3", "the disconnect left a token")
                if (credentialGeneration() == credBefore || syncGeneration() == syncBefore) {
                    fail(w, "P3", "a disconnect moved credential ${credBefore}→${credentialGeneration()}, snapshot ${syncBefore}→${syncGeneration()}")
                }
                w.token[w.active] = null
                credentialMoved(w)
                syncMoved(w)
                authAllowed += w.active
                snapAllowed += w.active
            }
            Ev.INSTALL -> {
                w.counter += 1
                val token = "fake-model-token-i${w.counter}"
                val credBefore = credentialGeneration()
                val syncBefore = syncGeneration()
                val installed = install(w.active, token) ?: fail(w, "P3", "a current flow's install was refused")
                if (credentialGeneration() == credBefore || syncGeneration() == syncBefore) {
                    fail(w, "P3", "an install moved credential ${credBefore}→${credentialGeneration()}, snapshot ${syncBefore}→${syncGeneration()}")
                }
                credentialMoved(w)
                syncMoved(w)
                w.token[w.active] = token
                val cred = Cred(installed).also(w.creds::add)
                w.auth = SimklAuthOperation(installed) to cred
                w.lastCred = cred
                authAllowed += w.active
            }
            Ev.UNAUTHORIZED -> {
                val cred = w.lastCred!!
                val c = cred.credential
                val expected = stampCommits(c.stamp) && !cred.stale
                val credBefore = credentialGeneration()
                val syncBefore = syncGeneration()
                val hadToken = fx.storedAuth(c.profileId)?.accessToken == c.accessToken
                SimklAuthRepository.onCredentialUnauthorized(c)
                val cleared = hadToken && fx.storedAuth(c.profileId)?.accessToken == null
                if (cleared != expected) fail(w, "P1", "the 401 for ${c.profileId} cleared=$cleared, expected $expected")
                if (expected) {
                    if (credentialGeneration() == credBefore || syncGeneration() == syncBefore) fail(w, "P3", "a 401 clear moved only one generation")
                    w.token[c.profileId] = null
                    credentialMoved(w)
                    syncMoved(w)
                    authAllowed += c.profileId
                    snapAllowed += c.profileId
                }
            }
            Ev.RELOAD_SYNC -> {
                SimklSyncRepository.onProfileChanged()
                syncMoved(w)
            }
            Ev.ENTRY -> w.entry = IdentityGate.stamp() to w.active
            Ev.BEGIN_SNAPSHOT, Ev.BEGIN_AUTH -> {
                val (stamp, requested) = w.entry ?: (IdentityGate.stamp() to w.active)
                w.entry = null
                val slot = stamp?.token?.scope?.slot
                val expected = stampCommits(stamp) && slot == requested && w.token[requested] != null
                val credential = if (ev == Ev.BEGIN_SNAPSHOT) {
                    SimklSyncRepository.beginSnapshotOperation(stamp, requested, null, "modelEntry")?.also { op ->
                        val cred = Cred(op.credential).also(w.creds::add)
                        w.snap = SnapOp(op, cred).also(w.ops::add)
                        w.lastCred = cred
                    }?.credential
                } else {
                    SimklAuthRepository.beginAuthOperation(stamp, requested, "modelEntry")?.also { op ->
                        val cred = Cred(op.credential).also(w.creds::add)
                        w.auth = op to cred
                        w.lastCred = cred
                    }?.credential
                }
                if ((credential != null) != expected) fail(w, "P6", "capture for requested $requested with stamp slot $slot: ${credential != null}, expected $expected")
                if (credential != null && credential.profileId != requested) fail(w, "P6", "captured profile ${credential.profileId} for requested $requested")
                if (credential != null && credential.accessToken != w.token[requested]) fail(w, "P4", "captured another token for $requested")
            }
            Ev.AUTH_SINK -> {
                val (op, cred) = w.auth!!
                val c = op.credential
                w.counter += 1
                val watermark = "fake-wm-${w.counter}"
                val expected = stampCommits(c.stamp) && !cred.stale
                resetRateLimits()
                runBlocking { SimklAuthRepository.synchronizeUserSettings(watermark, op) }
                val written = fx.storedAuth(c.profileId)?.settingsActivityWatermark == watermark
                if (written != expected) fail(w, "P1", "the auth sink for ${c.profileId} wrote=$written, expected $expected")
                if (expected) authAllowed += c.profileId
            }
            Ev.SINK_SAVE -> {
                val snapOp = w.snap!!
                w.counter += 1
                val n = w.counter
                val expected = stampCommits(snapOp.op.credential.stamp) && !snapOp.cred.stale && !snapOp.syncMoved
                lateinit var started: Worker
                val t = thread(start = false, name = "simkl-model-sink", isDaemon = true) {
                    try {
                        runBlocking { SimklSyncRepository.commitMutation(receipt(n), snapOp.op) }
                    } finally {
                        started.done = true
                    }
                }
                started = Worker(t, CountDownLatch(1), CountDownLatch(1))
                w.sink = started to snapOp
                w.sinkKey = movieKey(n)
                t.start()
                val held = awaitHeldOrDone(started)
                val other = if (snapOp.op.credential.profileId == A) B else A
                if (snapshotFile(other) != snapBefore[other]) fail(w, "P5", "the sink for ${snapOp.op.credential.profileId} wrote $other's file")
                val saved = fx.storedSnapshot(snapOp.op.credential.profileId)?.keys()?.contains(movieKey(n)) == true
                if (saved != expected) fail(w, "P2", "the sink's verdict and save for ${snapOp.op.credential.profileId}: saved=$saved, expected $expected")
                if (held != saved) fail(w, "P2", "held=$held but saved=$saved")
                snapAllowed += snapOp.op.credential.profileId
                if (!held) {
                    t.join(HOLD_TIMEOUT_S * 1_000)
                    w.sink = null
                }
            }
            Ev.SINK_PUBLISH -> {
                val (worker, snapOp) = w.sink!!
                val expected = stampCommits(snapOp.op.credential.stamp) && !snapOp.cred.stale && !snapOp.syncMoved
                // A reload in between may already show the saved file's bytes; the sink's own
                // publication is the state emission its release makes.
                val refusalsBefore = sinkRefusals.size
                worker.release.countDown()
                worker.thread.join(HOLD_TIMEOUT_S * 1_000)
                if (worker.thread.isAlive) fail(w, "P2", "the publication did not finish")
                w.sink = null
                val published = sinkRefusals.size == refusalsBefore
                if (published && w.sinkKey!! !in SimklSyncRepository.state.value.snapshot.keys()) {
                    fail(w, "P2", "an admitted publication is not in the state")
                }
                if (published != expected) fail(w, "P2", "the sink's publication for ${snapOp.op.credential.profileId}: published=$published, expected $expected")
                snapAllowed += snapOp.op.credential.profileId
            }
            Ev.REQUEST_CHECK -> {
                val cred = w.lastCred!!
                val c = cred.credential
                val expected = stampCommits(c.stamp) && !cred.stale
                val callsBefore = fx.engine.calls.size
                resetRateLimits()
                lateinit var started: Worker
                val t = thread(start = false, name = "simkl-model-request", isDaemon = true) {
                    try {
                        runBlocking {
                            runCatching { SimklApi.client.execute(SimklApiRequest(method = SimklHttpMethod.GET, path = "/sync/playback"), c) }
                        }
                    } finally {
                        started.done = true
                    }
                }
                started = Worker(t, CountDownLatch(1), CountDownLatch(1))
                w.request = Triple(started, cred, callsBefore)
                t.start()
                val passed = awaitHeldOrDone(started)
                if (passed != expected) fail(w, "P4", "the pre-send check for ${c.profileId}: passed=$passed, expected $expected")
                if (!passed) {
                    t.join(HOLD_TIMEOUT_S * 1_000)
                    if (fx.engine.calls.size != callsBefore) fail(w, "P4", "a request was sent after a failed pre-send check")
                    w.request = null
                }
            }
            Ev.REQUEST_SEND -> {
                val (worker, cred, callsBefore) = w.request!!
                worker.release.countDown()
                worker.thread.join(HOLD_TIMEOUT_S * 1_000)
                if (worker.thread.isAlive) fail(w, "P4", "the request did not finish")
                w.request = null
                val sent = fx.engine.calls.drop(callsBefore).filter { it.path == "/sync/playback" }
                if (sent.map { it.authorization } != listOf("Bearer ${cred.credential.accessToken}")) {
                    fail(w, "P4", "the request carried ${sent.map { it.authorization }}, its operation's token is ${cred.credential.accessToken}")
                }
            }
        }

        // A switch armed to land at the next live-slot read that did not land inside this event
        // lands now (a plain switch).
        if (ev != Ev.LIVE_SWITCH && w.liveArmed) {
            w.liveArmed = false
            switch(w)
        }
        if (w.liveFired) w.liveFired = false

        // P5: every write lands on its operation's profile or its stamped clear's.
        for (profile in listOf(A, B)) {
            if (authPayload(profile) != authBefore[profile] && profile !in authAllowed) {
                fail(w, "P5", "the auth payload of $profile changed (active at event $activeAtEvent)")
            }
            if (snapshotFile(profile) != snapBefore[profile] && profile !in snapAllowed) {
                fail(w, "P5", "the snapshot file of $profile changed (active at event $activeAtEvent)")
            }
        }
        // P8: the lock order at every probe of this event.
        if (recorder.violations.isNotEmpty()) fail(w, "P8", recorder.violations.toList().toString())
    }

    private var sequences = 0

    private fun explore(prefix: List<Ev>) {
        val w = reset()
        for (ev in prefix) step(w, ev)
        sequences += 1
        if (prefix.size == MAX_LENGTH) {
            releaseWorkers(w)
            return
        }
        val next = enabled(w)
        releaseWorkers(w)
        for (ev in next) explore(prefix + ev)
    }

    @Test
    fun everySequenceOfUpToThreeEventsKeepsTheCredentialGenerationProperties() {
        val started = System.currentTimeMillis()
        explore(emptyList())
        val seconds = (System.currentTimeMillis() - started) / 1_000.0
        println("[SimklModel] sequences=$sequences maxLength=$MAX_LENGTH seconds=$seconds")
        assertTrue(sequences >= MIN_SEQUENCES, "the walk ran $sequences sequences")
        assertEquals(emptyList(), recorder.violations.toList())
    }

    private companion object {
        const val MAX_LENGTH = 3
        const val MIN_SEQUENCES = 2_800
        val ACCOUNT_1 = AccountKey.Account("fake-model-user-1")
    }
}
