package tw.kevinzhang.moneylook.security

data class ProtectedSourceFingerprint(val value: String, val keyVersion: Int)

/** Per-install HMAC protection for source metadata recorded in the audit trail. */
interface SourceFingerprintProtector {
    fun fingerprint(vararg components: String): ProtectedSourceFingerprint
}
