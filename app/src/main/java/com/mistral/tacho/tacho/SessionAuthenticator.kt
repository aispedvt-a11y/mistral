package com.mistral.tacho.tacho

import com.mistral.tacho.ble.TachographLink
import com.mistral.tacho.crypto.AesCmac
import java.security.SecureRandom
import javax.crypto.SecretKeyFactory
import javax.crypto.spec.PBEKeySpec

class SessionAuthenticator(private val link: TachographLink, private val pairingPin: String) {

    data class Session(val sessionKey: ByteArray, val tachographId: String)

    suspend fun authenticate(): Session {
        if (pairingPin.isBlank()) {
            throw IllegalStateException("Вкажіть PIN пари, виданий тахографом")
        }
        val pairKey = derivePairingKey(pairingPin)

        val appNonce = ByteArray(NONCE_SIZE)
        SecureRandom().nextBytes(appNonce)

        link.setPlainMode()
        val hello = ByteArray(1 + NONCE_SIZE)
        hello[0] = MSG_AUTH_REQUEST
        System.arraycopy(appNonce, 0, hello, 1, NONCE_SIZE)

        val reply = link.sendReceive(hello, AUTH_TIMEOUT_MS)
        if (reply.size < 1 + NONCE_SIZE + TACHO_ID_SIZE + MAC_SIZE) {
            throw IllegalStateException("Тахограф відхилив запит автентифікації: коротка відповідь (${reply.size} Б)")
        }
        if (reply[0] != MSG_AUTH_CHALLENGE) {
            throw IllegalStateException("Неочікувана відповідь на автентифікацію: код ${reply[0]}")
        }
        val tachoNonce = reply.copyOfRange(1, 1 + NONCE_SIZE)
        val tachoId = reply.copyOfRange(1 + NONCE_SIZE, 1 + NONCE_SIZE + TACHO_ID_SIZE)
            .toString(Charsets.US_ASCII).trim('\u0000', ' ')
        val receivedMac = reply.copyOfRange(reply.size - MAC_SIZE, reply.size)

        val expectedMac = AesCmac.macOf(pairKey, appNonce, tachoNonce)
        if (!expectedMac.contentEquals(receivedMac)) {
            throw IllegalStateException("MAC тахографа не збігається: невірний PIN пари або пристрій")
        }

        val sessionKey = AesCmac.macOf(pairKey, tachoNonce, appNonce).copyOf(SESSION_KEY_BYTES)
        val proof = AesCmac.macOf(sessionKey, tachoNonce)
        val confirm = ByteArray(1 + MAC_SIZE)
        confirm[0] = MSG_AUTH_CONFIRM
        System.arraycopy(proof, 0, confirm, 1, MAC_SIZE)
        link.sendReceive(confirm, AUTH_TIMEOUT_MS)

        link.setSessionKey(sessionKey)
        return Session(sessionKey, tachoId)
    }

    companion object {
        const val MSG_AUTH_REQUEST: Byte = 0x01
        const val MSG_AUTH_CHALLENGE: Byte = 0x02
        const val MSG_AUTH_CONFIRM: Byte = 0x03
        const val NONCE_SIZE = 16
        const val TACHO_ID_SIZE = 8
        const val MAC_SIZE = 16
        const val SESSION_KEY_BYTES = 16
        const val AUTH_TIMEOUT_MS = 10_000L
        private const val PBKDF2_ITERATIONS = 20_000
        private val PBKDF2_SALT = "MistralTachoPairingV1".toByteArray(Charsets.UTF_8)

        fun derivePairingKey(pin: String): ByteArray {
            val spec = PBEKeySpec(pin.toCharArray(), PBKDF2_SALT, PBKDF2_ITERATIONS, 128)
            val factory = SecretKeyFactory.getInstance("PBKDF2WithHmacSHA256")
            return factory.generateSecret(spec).encoded
        }
    }
}
