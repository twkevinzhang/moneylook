package tw.kevinzhang.moneylook.server

import java.nio.file.FileAlreadyExistsException
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.attribute.PosixFilePermission
import java.nio.file.attribute.PosixFilePermissions
import java.security.SecureRandom
import java.util.Base64
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import tw.kevinzhang.moneylook.security.CardPanProtector
import tw.kevinzhang.moneylook.security.ProtectedCardPan
import tw.kevinzhang.moneylook.security.ProtectedSourceFingerprint
import tw.kevinzhang.moneylook.security.SourceFingerprintProtector

/** AES-GCM and HMAC under a master key that lives outside the database, readable by this user only. */
class SecretBox(keyFile: Path) {
    private val random = SecureRandom()
    private val encryptionKey: SecretKeySpec
    private val macKey: SecretKeySpec

    init {
        val master = loadOrCreate(keyFile)
        encryptionKey = SecretKeySpec(hmac(SecretKeySpec(master, MAC), "moneylook.encrypt"), "AES")
        macKey = SecretKeySpec(hmac(SecretKeySpec(master, MAC), "moneylook.fingerprint"), MAC)
        master.fill(0)
    }

    fun encrypt(plain: ByteArray): Pair<ByteArray, ByteArray> {
        val iv = ByteArray(IV_BYTES).also(random::nextBytes)
        return cipher(Cipher.ENCRYPT_MODE, iv).doFinal(plain) to iv
    }

    fun decrypt(ciphertext: ByteArray, iv: ByteArray): ByteArray = cipher(Cipher.DECRYPT_MODE, iv).doFinal(ciphertext)

    /** Self-contained blob: IV followed by ciphertext. */
    fun sealBytes(plain: ByteArray): ByteArray = encrypt(plain).let { (ciphertext, iv) -> iv + ciphertext }

    fun openBytes(sealed: ByteArray): ByteArray =
        decrypt(sealed.copyOfRange(IV_BYTES, sealed.size), sealed.copyOfRange(0, IV_BYTES))

    fun seal(plain: String): String = PREFIX + Base64.getEncoder().encodeToString(sealBytes(plain.toByteArray()))

    fun open(sealed: String): String {
        require(sealed.startsWith(PREFIX)) { "value is not sealed" }
        return openBytes(Base64.getDecoder().decode(sealed.removePrefix(PREFIX))).decodeToString()
    }

    fun fingerprint(value: String): String = hmac(macKey, value).joinToString("") { "%02x".format(it) }

    private fun cipher(mode: Int, iv: ByteArray): Cipher =
        Cipher.getInstance("AES/GCM/NoPadding").apply { init(mode, encryptionKey, GCMParameterSpec(128, iv)) }

    private fun hmac(key: SecretKeySpec, value: String): ByteArray =
        Mac.getInstance(MAC).apply { init(key) }.doFinal(value.toByteArray())

    private fun loadOrCreate(file: Path): ByteArray {
        val ownerOnly = PosixFilePermissions.fromString("rw-------")
        try {
            Files.createFile(file, PosixFilePermissions.asFileAttribute(ownerOnly))
            Files.write(file, ByteArray(KEY_BYTES).also(random::nextBytes))
        } catch (_: FileAlreadyExistsException) {
            // Reuse the existing key; replacing it would strand every sealed value.
        }
        val readableByOthers = Files.getPosixFilePermissions(file) - PosixFilePermission.values()
            .filter { it.name.startsWith("OWNER_") }.toSet()
        check(readableByOthers.isEmpty()) { "master key file must be readable by its owner only" }
        return Files.readAllBytes(file).also { check(it.size == KEY_BYTES) { "master key file is invalid" } }
    }

    private companion object {
        const val MAC = "HmacSHA256"
        const val PREFIX = "v1:"
        const val IV_BYTES = 12
        const val KEY_BYTES = 32
    }
}

class ServerCardPanProtector(private val box: SecretBox) : CardPanProtector {
    override fun protect(pan: String): ProtectedCardPan {
        val (ciphertext, iv) = box.encrypt(pan.toByteArray(Charsets.US_ASCII))
        return ProtectedCardPan(ciphertext, iv, box.fingerprint("pan\u001f$pan"))
    }

    override fun reveal(ciphertext: ByteArray, iv: ByteArray): String =
        box.decrypt(ciphertext, iv).toString(Charsets.US_ASCII)
}

class ServerFingerprintProtector(private val box: SecretBox) : SourceFingerprintProtector {
    override fun fingerprint(vararg components: String): ProtectedSourceFingerprint =
        ProtectedSourceFingerprint(
            box.fingerprint("source\u001f" + components.joinToString("\u001f") { "${it.length}:$it" }),
            1,
        )
}
