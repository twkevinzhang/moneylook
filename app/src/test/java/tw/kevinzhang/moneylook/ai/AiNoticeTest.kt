package tw.kevinzhang.moneylook.ai

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class AiNoticeTest {
    private class FakeHealth(initial: String? = null) : AiHealthStore {
        override val notice = MutableStateFlow(initial)
        override fun report(message: String?) { notice.value = message }
    }

    @Test
    fun `AI failure is reported with its user message and rethrown`() = runBlocking {
        val health = FakeHealth()
        val error = runCatching {
            health.tracking { throw AiClassificationException(AiFailureCode.RATE_LIMIT) }
        }.exceptionOrNull()

        assertEquals(AiClassificationException::class, error!!::class)
        assertEquals(AiFailureCode.RATE_LIMIT.message, health.notice.value)
    }

    @Test
    fun `next successful AI call clears the notice`() = runBlocking {
        val health = FakeHealth(AiFailureCode.ACCESS_OR_AUTH.message)

        assertEquals(1, health.tracking { 1 })

        assertNull(health.notice.value)
    }

    @Test
    fun `AI call cut off by a timeout is reported as timeout`() = runBlocking {
        val health = FakeHealth()

        runCatching { withTimeout(10) { health.tracking { awaitCancellation() } } }

        assertEquals(AiFailureCode.TIMEOUT.message, health.notice.value)
    }

    @Test
    fun `user cancellation leaves the notice alone`() = runBlocking {
        val health = FakeHealth()

        runCatching { health.tracking { throw CancellationException("stopped by user") } }

        assertNull(health.notice.value)
    }
}
