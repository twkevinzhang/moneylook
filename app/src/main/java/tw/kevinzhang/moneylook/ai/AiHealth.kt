package tw.kevinzhang.moneylook.ai

import android.content.Context
import dagger.hilt.android.qualifiers.ApplicationContext
import javax.inject.Inject
import javax.inject.Singleton
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.TimeoutCancellationException
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/** Latest AI call outcome, app-wide. AI trouble is the user's to fix, so it never lives on a bank row. */
interface AiHealthStore {
    val notice: StateFlow<String?>
    fun report(message: String?)
}

@Singleton
class PreferencesAiHealthStore @Inject constructor(@ApplicationContext context: Context) : AiHealthStore {
    private val preferences = context.getSharedPreferences("ai_health", Context.MODE_PRIVATE)
    private val state = MutableStateFlow(preferences.getString(KEY, null))
    override val notice: StateFlow<String?> = state

    override fun report(message: String?) {
        if (state.value == message) return
        state.value = message
        preferences.edit().putString(KEY, message).apply()
    }

    private companion object {
        const val KEY = "notice"
    }
}

internal suspend fun <T> AiHealthStore.tracking(call: suspend () -> T): T = try {
    call().also { report(null) }
} catch (error: TimeoutCancellationException) {
    report(AiFailureCode.TIMEOUT.message)
    throw error
} catch (error: CancellationException) {
    throw error
} catch (error: AiClassificationException) {
    report(error.code.message)
    throw error
}
