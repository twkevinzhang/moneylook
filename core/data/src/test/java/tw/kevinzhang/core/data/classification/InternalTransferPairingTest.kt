package tw.kevinzhang.core.data.classification

import org.junit.Assert.assertEquals
import org.junit.Test

class InternalTransferPairingTest {
    private fun fact(id: String, account: String, amount: Double, time: String, currency: String = "TWD") =
        PairingFact(id, account, currency, amount, time)

    @Test fun timedSidesPairWithinOneHourOnly() {
        val pairs = internalTransferPairs(listOf(
            fact("out", "a", -4000.0, "2026-08-07 16:54:57"),
            fact("in", "b", 4000.0, "2026-08-07T17:54:57+08:00"),
            fact("late-out", "a", -500.0, "2026-08-07 10:00:00"),
            fact("late-in", "b", 500.0, "2026-08-07 11:00:01"),
        ))
        assertEquals(mapOf("out" to "in", "in" to "out"), pairs)
    }

    @Test fun dateOnlySidePairsOnSameCalendarDayOnly() {
        val pairs = internalTransferPairs(listOf(
            fact("card-pay", "bank", -4072.0, "2026-11-23 16:29:45"),
            fact("card-recv", "card", 4072.0, "2026-11-23T00:00:00+08:00"),
            fact("next-out", "bank", -900.0, "2026-11-23"),
            fact("next-in", "card", 900.0, "2026-11-24"),
        ))
        assertEquals(mapOf("card-pay" to "card-recv", "card-recv" to "card-pay"), pairs)
    }

    @Test fun requiresDifferentAccountSameCurrencyAndOppositeAmount() {
        val pairs = internalTransferPairs(listOf(
            fact("same-a", "a", -100.0, "2026-01-01"), fact("same-b", "a", 100.0, "2026-01-01"),
            fact("fx-a", "a", -200.0, "2026-01-01"), fact("fx-b", "b", 200.0, "2026-01-01", "USD"),
            fact("sign-a", "a", -300.0, "2026-01-01"), fact("sign-b", "b", -300.0, "2026-01-01"),
            fact("cent-a", "a", -400.0, "2026-01-01"), fact("cent-b", "b", 400.01, "2026-01-01"),
        ))
        assertEquals(emptyMap<String, String>(), pairs)
    }

    @Test fun ambiguousCandidatesLeaveEveryoneUnpaired() {
        val pairs = internalTransferPairs(listOf(
            fact("out", "a", -10000.0, "2026-12-06 13:41:09"),
            fact("dup-1", "b", 10000.0, "2026-12-06 13:41:13"),
            fact("dup-2", "b", 10000.0, "2026-12-06 13:41:13"),
        ))
        assertEquals(emptyMap<String, String>(), pairs)
    }

    @Test fun ignoresZeroAndUnparseableRows() {
        val pairs = internalTransferPairs(listOf(
            fact("zero-a", "a", 0.0, "2026-01-01"), fact("zero-b", "b", -0.0, "2026-01-01"),
            fact("bad-a", "a", -50.0, "not a date"), fact("bad-b", "b", 50.0, "2026-01-01"),
        ))
        assertEquals(emptyMap<String, String>(), pairs)
    }
}
