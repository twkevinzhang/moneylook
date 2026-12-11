package tw.kevinzhang.moneylook.ui.home

import org.junit.Assert.assertEquals
import org.junit.Test

class MergedSyncStateTest {
    @Test
    fun `idle left by a manual sync does not hide the failed last run`() {
        assertEquals(SyncState.ERROR, mergedSyncState(null, SyncState.IDLE, "error"))
        assertEquals(SyncState.PARTIAL, mergedSyncState(null, SyncState.IDLE, "partial"))
    }

    @Test
    fun `running work and form errors still win over the last run`() {
        assertEquals(SyncState.SYNCING, mergedSyncState(SyncState.SYNCING, SyncState.IDLE, "error"))
        assertEquals(SyncState.ERROR, mergedSyncState(null, SyncState.ERROR, "success"))
        assertEquals(SyncState.IDLE, mergedSyncState(null, SyncState.IDLE, "success"))
    }
}
