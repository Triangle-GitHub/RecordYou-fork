package com.bnyro.recorder

import com.bnyro.recorder.util.SegmentNaming
import com.bnyro.recorder.util.SegmentRecord
import com.bnyro.recorder.util.SegmentRegistry
import com.bnyro.recorder.util.SegmentState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File

/** Regression tests for the segment model that replaced the ambiguous tmp-file scan. */
class SegmentModelTest {
    @get:Rule
    val folder = TemporaryFolder()

    @Test
    fun segmentNamesCarrySessionAndIndexWithLegacyCompat() {
        assertEquals("pending_1000_2.wav", SegmentNaming.pendingName(1000, 2))
        assertEquals("ready_1000_2.wav", SegmentNaming.readyName(1000, 2))
        assertEquals(SegmentNaming.Parsed(1000, 2), SegmentNaming.parsePending("pending_1000_2.wav"))
        assertEquals(SegmentNaming.Parsed(1000, 2), SegmentNaming.parseReady("ready_1000_2.wav"))
        // Pre-segment files had no index; they stay recoverable as segment 1.
        assertEquals(SegmentNaming.Parsed(1730000000000, 1), SegmentNaming.parsePending("pending_1730000000000.wav"))
        assertEquals(SegmentNaming.Parsed(1730000000000, 1), SegmentNaming.parseReady("ready_1730000000000.wav"))
        // Prefixes distinguish active/interrupted recordings from finished segments.
        assertNull(SegmentNaming.parsePending("ready_1000_1.wav"))
        assertNull(SegmentNaming.parseReady("pending_1000_1.wav"))
        assertNull(SegmentNaming.parsePending("pending_bad_1.wav"))
        assertNull(SegmentNaming.parsePending("pending_1000_0.wav"))
    }

    @Test
    fun registrySurvivesReloadAndTracksTransitions() {
        val store = File(folder.root, "segments.properties")
        val registry = SegmentRegistry(store)
        val source = File(folder.root, "ready_1000_1.wav").apply { writeBytes(ByteArray(64)) }
        val ready = SegmentRecord(
            sessionStart = 1000,
            index = 1,
            sourcePath = source.absolutePath,
            state = SegmentState.READY,
            sourceBytes = 64
        )
        registry.put(ready)

        val publishing = registry.update(ready.id) {
            it.copy(
                state = SegmentState.PUBLISHING,
                destTreeUri = "content://example/tree/primary%3ARecordYou",
                destFinalName = "2026-11-01_09-00-00.wav",
                destTempName = "2026-11-01_09-00-00.wav.part",
                copiedBytes = 32
            )
        }!!
        assertEquals(SegmentState.PUBLISHING, publishing.state)
        assertEquals(32L, registry.get(ready.id)?.copiedBytes)

        // A fresh registry instance (process restart) must see the same checkpoint.
        val reloaded = SegmentRegistry(store)
        val persisted = reloaded.get(ready.id)!!
        assertEquals(SegmentState.PUBLISHING, persisted.state)
        assertEquals("2026-11-01_09-00-00.wav", persisted.destFinalName)
        assertEquals("2026-11-01_09-00-00.wav.part", persisted.destTempName)
        assertEquals(32L, persisted.copiedBytes)
        assertEquals(64L, persisted.sourceBytes)

        // A failed segment keeps its source + checkpoint; retry only clears the error/retries.
        val failed = reloaded.update(ready.id) {
            it.copy(state = SegmentState.FAILED, retries = 1, error = "no space")
        }!!
        assertEquals(SegmentState.FAILED, failed.state)
        assertEquals("no space", failed.error)
        assertEquals(32L, SegmentRegistry(store).get(ready.id)?.copiedBytes)

        reloaded.remove(ready.id)
        assertNull(SegmentRegistry(store).get(ready.id))
    }

    @Test
    fun registryKeepsSegmentsOfOneSessionInOrder() {
        val store = File(folder.root, "segments.properties")
        val registry = SegmentRegistry(store)
        registry.put(
            SegmentRecord(2000, 2, "/tmp/ready_2000_2.wav", SegmentState.READY)
        )
        registry.put(
            SegmentRecord(2000, 1, "/tmp/ready_2000_1.wav", SegmentState.READY)
        )
        assertEquals(listOf(1, 2), registry.snapshot().map { it.index })
    }
}
