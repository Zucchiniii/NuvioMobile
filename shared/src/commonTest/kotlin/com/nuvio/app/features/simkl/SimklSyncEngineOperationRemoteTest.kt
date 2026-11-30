package com.nuvio.app.features.simkl

import kotlinx.coroutines.test.runTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

/**
 * W4 C3 (10.16.5 `SimklSyncEngineOperationRemoteTest`): `synchronize(current, remote)` sends every
 * request of the run, the bootstrap and playback requests of an initial sync included, to the
 * operation's remote, never to the engine's field remote. Both initial-sync call sites: an
 * uninitialized snapshot, and an initialized one with no watermark.
 * Break: `initialSync()` reading the field remote.
 */
class SimklSyncEngineOperationRemoteTest {
    private class RecordingRemote(val name: String) : SimklSyncRemote {
        val calls = mutableListOf<String>()

        override suspend fun fetchActivities(): SimklActivities {
            calls += "activities"
            return SimklActivities(all = "2026-01-01T00:00:00Z")
        }

        override suspend fun fetchAllItems(request: SimklAllItemsRequest): SimklAllItemsResponse {
            calls += "all-items:${request.type?.apiValue}"
            return SimklAllItemsResponse()
        }

        override suspend fun fetchPlayback(): List<SimklPlaybackSession> {
            calls += "playback"
            return emptyList()
        }
    }

    private val bootstrapAndRest = SimklMediaType.entries.map { "all-items:${it.apiValue}" } + listOf("playback", "activities")

    @Test
    fun anUninitializedSnapshotSyncsOnTheOperationsRemote() = runTest {
        val field = RecordingRemote("field")
        val operation = RecordingRemote("operation")
        val engine = SimklSyncEngine(remote = field, nowEpochMs = { 1L })
        engine.synchronize(SimklSyncSnapshot(), operation)
        assertEquals(bootstrapAndRest, operation.calls)
        assertTrue(field.calls.isEmpty(), "nothing on the field remote")
    }

    @Test
    fun aSnapshotWithNoWatermarkSyncsOnTheOperationsRemote() = runTest {
        val field = RecordingRemote("field")
        val operation = RecordingRemote("operation")
        val engine = SimklSyncEngine(remote = field, nowEpochMs = { 1L })
        engine.synchronize(SimklSyncSnapshot(isInitialized = true, watermark = null), operation)
        assertEquals(listOf("activities") + bootstrapAndRest, operation.calls)
        assertTrue(field.calls.isEmpty(), "nothing on the field remote")
    }
}
