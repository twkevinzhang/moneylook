package tw.kevinzhang.core.data.classification

import java.time.Duration
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.OffsetDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToLong

/** Minimal projection for pairing; it carries no account number, balance or description. */
data class PairingFact(
    val id: String,
    val accountId: String,
    val currency: String,
    val amount: Double,
    val txnDateTime: String,
)

private val TAIPEI: ZoneId = ZoneId.of("Asia/Taipei")
private val TIMED_WINDOW: Duration = Duration.ofHours(1)
private val LOCAL_FORMATS = listOf("yyyy-MM-dd HH:mm:ss", "yyyy-MM-dd'T'HH:mm:ss", "yyyy-MM-dd HH:mm", "yyyy-MM-dd'T'HH:mm")
    .map { DateTimeFormatter.ofPattern(it, Locale.ROOT) }

private data class PairingMoment(val date: LocalDate, val time: LocalDateTime?)

/** Banks without a time of day export midnight; that midnight is a date, not an instant. */
private fun parseMoment(value: String): PairingMoment? {
    val text = value.trim()
    val local = runCatching { OffsetDateTime.parse(text).atZoneSameInstant(TAIPEI).toLocalDateTime() }.getOrNull()
        ?: LOCAL_FORMATS.firstNotNullOfOrNull { runCatching { LocalDateTime.parse(text, it) }.getOrNull() }
        ?: runCatching { LocalDate.parse(text).atStartOfDay() }.getOrNull()
        ?: return null
    return PairingMoment(local.toLocalDate(), local.takeUnless { it.toLocalTime() == LocalTime.MIDNIGHT })
}

private fun sameMoment(a: PairingMoment, b: PairingMoment): Boolean =
    if (a.time != null && b.time != null) Duration.between(a.time, b.time).abs() <= TIMED_WINDOW
    else a.date == b.date

/**
 * Pairs own-account transfers seen from both sides: different accounts, same currency, exactly
 * opposite amounts, within one hour when both sides carry a time, otherwise on the same day.
 * Each side must be the other's only candidate, so duplicates or coincidences stay unpaired.
 */
fun internalTransferPairs(facts: List<PairingFact>): Map<String, String> {
    data class Row(val fact: PairingFact, val currency: String, val cents: Long, val moment: PairingMoment)
    val rows = facts.mapNotNull { fact ->
        val currency = fact.currency.trim().uppercase(Locale.ROOT)
        if (currency.isEmpty() || !fact.amount.isFinite() || fact.amount == 0.0) return@mapNotNull null
        Row(fact, currency, (fact.amount * 100).roundToLong(), parseMoment(fact.txnDateTime) ?: return@mapNotNull null)
    }
    val neighbours = mutableMapOf<String, MutableSet<String>>()
    rows.groupBy { it.currency to abs(it.cents) }.values.forEach { bucket ->
        val incoming = bucket.filter { it.cents > 0 }
        val outgoing = bucket.filter { it.cents < 0 }
        for (i in incoming) for (o in outgoing) {
            if (i.fact.accountId != o.fact.accountId && sameMoment(i.moment, o.moment)) {
                neighbours.getOrPut(i.fact.id, ::mutableSetOf).add(o.fact.id)
                neighbours.getOrPut(o.fact.id, ::mutableSetOf).add(i.fact.id)
            }
        }
    }
    return buildMap {
        neighbours.forEach { (id, candidates) ->
            val other = candidates.singleOrNull() ?: return@forEach
            if (neighbours[other]?.singleOrNull() == id) put(id, other)
        }
    }
}
