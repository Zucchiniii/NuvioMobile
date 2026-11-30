package com.nuvio.app.features.simkl

/**
 * W4 C3 test seam (docs/batch-scope-identity-spec.md, 10.16.5, build-order commit 1). Every hook
 * is null by default and null in production, so production behaviour does not change.
 *
 * - [pauseForTest] is called with a hold-point name (the constants below) where a barrier-mode
 *   body offers a hold. The seam commit declares the names; the barrier bodies that call [pause]
 *   arrive with the path commit, so in this commit nothing calls it.
 * - [clientIdForTest] replaces the generated `SimklConfig.CLIENT_ID` in
 *   [SimklAuthRepository.hasRequiredCredentials] (a blank value refuses the PIN flow).
 * - The HTTP engine seam is [SimklApi.engineForTest], read per call by the production engine.
 */
internal object SimklTestHooks {
    @kotlin.concurrent.Volatile
    var pauseForTest: ((String) -> Unit)? = null

    @kotlin.concurrent.Volatile
    var clientIdForTest: String? = null

    /**
     * W4 C3 part C: the PIN request and poll of the barrier-mode device flow go to this engine
     * instead of `httpRequestRaw` when it is set (the PIN endpoints never reach [SimklApi.client]).
     * Null in production; the base flow body never reads it.
     */
    @kotlin.concurrent.Volatile
    var pinEngineForTest: SimklHttpEngine? = null

    /** Runs [pauseForTest] at [point]; a no-op when it is null. */
    fun pause(point: String) {
        pauseForTest?.invoke(point)
    }

    fun resetForTest() {
        pauseForTest = null
        clientIdForTest = null
        pinEngineForTest = null
        SimklApi.engineForTest = null
    }

    const val AFTER_ENTRY_CHECK = "afterEntryCheck"
    const val AFTER_PRE_SEND = "afterPreSend"
    const val AFTER_EXPIRY_DECISION = "afterExpiryDecision"
    const val INSIDE_VERDICT = "insideVerdict"
    const val INSIDE_PUBLISH = "insidePublish"
    const val BEFORE_FLOW_EFFECT = "beforeFlowEffect"
    const val AFTER_FLOW_CHECK = "afterFlowCheck"
    const val INSIDE_FLOW_START = "insideFlowStart"
    const val BEFORE_FLOW_CANCEL = "beforeFlowCancel"
    const val BEFORE_LOAD_STEP = "beforeLoadStep"
    const val INSIDE_LOAD_STEP = "insideLoadStep"
    const val INSIDE_SNAPSHOT_LOAD = "insideSnapshotLoad"
    const val BEFORE_LOADER_PUBLICATION = "beforeLoaderPublication"
    const val BEFORE_FLOW_HYGIENE = "beforeFlowHygiene"
    const val AFTER_RETIRE_WAKE = "afterRetireWake"

    /** W4 C3 part C: a dropped flow job entering `retireFlow`, before its first wait (no lock held). */
    const val BEFORE_RETIRE_WAIT = "beforeRetireWait"
    const val BEFORE_SNAPSHOT_RETURN = "beforeSnapshotReturn"
    const val BEFORE_SETTINGS_RETURN = "beforeSettingsReturn"
    const val BEFORE_PULL_READ = "beforePullRead"
    const val AFTER_REFRESH_CHECK = "afterRefreshCheck"
    const val AFTER_OUTER_CAPTURE = "afterOuterCapture"
    const val BEFORE_DISCONNECT_CLEAR = "beforeDisconnectClear"

    /** W4 C3 fix round 2 (review B1): a disconnect after its one request capture (stamp and credential generation), before its clear step (no lock held). */
    const val BEFORE_DISCONNECT_STEP = "beforeDisconnectStep"

    /** W4 C3 fix round 2 (review B1): inside the disconnect's request capture, its stamp taken, its generation not yet read (under the commit lock, nothing else). */
    const val INSIDE_DISCONNECT_CAPTURE = "insideDisconnectCapture"

    /** W4 C3 fix round 2 (review A3): the snapshot loader after its publication step, before its `finally` (no lock held). */
    const val AFTER_LOADER_PUBLICATION = "afterLoaderPublication"

    /** W4 C3 fix round 1 (F2): `invalidateProjections` in barrier mode, before its atomic update (no lock held). */
    const val BEFORE_PROJECTION_INVALIDATION = "beforeProjectionInvalidation"

    /** W4 C3 fix round 1 (F3): the snapshot loader under `saveLock`, its claim re-checked, right before the storage read. */
    const val INSIDE_SNAPSHOT_READ = "insideSnapshotRead"

    /** W4 C3 fix round 1 (F4): a refresh inside the refresh gate and `snapshotMutex`, before its capture (no non-suspending lock held). */
    const val BEFORE_REFRESH_CAPTURE = "beforeRefreshCapture"

    /** W4 C3 fix round 3 (review r3 finding 1): a refresh inside the refresh gate and `snapshotMutex`, right after its capture, captured or refused (no non-suspending lock held). */
    const val AFTER_REFRESH_CAPTURE = "afterRefreshCapture"
}
