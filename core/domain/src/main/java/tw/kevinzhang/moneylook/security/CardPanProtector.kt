package tw.kevinzhang.moneylook.security

data class ProtectedCardPan(
    val ciphertext: ByteArray,
    val iv: ByteArray,
    val fingerprint: String,
) {
    override fun toString(): String = "ProtectedCardPan([REDACTED])"
}

/** Encrypts PANs before they enter Room and provides a stable local-only fingerprint. */
interface CardPanProtector {
    fun protect(pan: String): ProtectedCardPan
    fun reveal(ciphertext: ByteArray, iv: ByteArray): String
}
