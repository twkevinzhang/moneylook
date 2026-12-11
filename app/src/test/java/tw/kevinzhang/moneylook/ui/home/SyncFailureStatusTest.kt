package tw.kevinzhang.moneylook.ui.home

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import tw.kevinzhang.extension_runtime.data.SyncResult

class SyncFailureStatusTest {
    private fun failure(code: String? = null, origin: String = "SCRIPT") =
        SyncResult.Error(message = "fictional", origin = origin, code = code)

    private fun bankRow(error: SyncResult.Error, online: Boolean = true) =
        persistedSyncMessage(syncFailureStatus(error, online))

    @Test
    fun `only an unexplained script failure blames the extension`() {
        assertEquals(SYNC_FAILURE_MESSAGE, bankRow(failure()))
        assertEquals(SYNC_FAILURE_MESSAGE, bankRow(failure("NETWORK_ERROR", "NATIVE_BRIDGE")))
        assertEquals(SYNC_FAILURE_MESSAGE, bankRow(failure(origin = "PARSER")))
    }

    @Test
    fun `causes the user or the bank owns are named on that bank`() {
        assertEquals(CREDENTIAL_REJECTED_MESSAGE, bankRow(failure("CREDENTIAL_REJECTED")))
        assertEquals(BANK_MAINTENANCE_MESSAGE, bankRow(failure("BANK_MAINTENANCE")))
        assertEquals(APP_FAILURE_MESSAGE, bankRow(failure(origin = "RUNTIME")))
    }

    @Test
    fun `app wide causes leave the bank row empty and surface once`() {
        val offline = syncFailureStatus(failure(), online = false)
        val ocrDown = syncFailureStatus(failure("OCR_UNAVAILABLE"), online = true)

        assertNull(persistedSyncMessage(offline))
        assertNull(persistedSyncMessage(ocrDown))
        assertEquals(SyncState.ERROR, persistedSyncState(offline))
        assertEquals(
            listOf(NETWORK_FAILURE_MESSAGE, OCR_FAILURE_MESSAGE),
            globalSyncNotices(listOf(ocrDown, offline, ocrDown, "success", null)),
        )
    }

    @Test
    fun `OCR failing because the phone is offline is reported as offline`() {
        assertEquals(
            listOf(NETWORK_FAILURE_MESSAGE),
            globalSyncNotices(listOf(syncFailureStatus(failure("OCR_UNAVAILABLE"), online = false))),
        )
    }

    @Test
    fun `bank summary ignores banks whose only problem is app wide`() {
        assertEquals(false, isBankRowProblem(syncFailureStatus(failure(), online = false)))
        assertEquals(true, isBankRowProblem(syncFailureStatus(failure(), online = true)))
        assertEquals(true, isBankRowProblem("partial"))
    }
}
