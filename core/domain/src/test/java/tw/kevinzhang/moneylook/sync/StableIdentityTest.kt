package tw.kevinzhang.moneylook.sync

import org.junit.Assert.assertEquals
import org.junit.Test
import tw.kevinzhang.extension_runtime.data.AccountData

/** Android and the server must derive the same IDs; the expected values were computed outside the JVM. */
class StableIdentityTest {
    private val extensionId = "tw.example.bank::https://example.test/repo"

    @Test
    fun accountAndTransferIdsArePinned() {
        val accountId = stableAccountId(extensionId, AccountData(name = "demo", balance = 0.0, currency = "TWD", no = "0001"))

        assertEquals(
            "tw.example.bank::https://example.test/repo::b0720cc863b39fde1a9d3224b4defe229b115039519f434374f36531aad2ab31",
            accountId,
        )
        assertEquals(
            "tw.example.bank::https://example.test/repo::b0720cc863b39fde1a9d3224b4defe229b115039519f434374f36531aad2ab31::txn::0cfa64c44c28c455c2f394f82cc1fa29945cfd817612ae90a700fd6935e15b36",
            stableTransferId(accountId, "src-1", "2026-01-02", "demo", -1.0, null, ""),
        )
    }
}
