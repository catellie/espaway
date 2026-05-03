package se.petersson.hasper.esphome

import android.util.Log
import com.google.crypto.tink.subtle.X25519
import java.io.InputStream
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import javax.crypto.Cipher
import javax.crypto.spec.IvParameterSpec
import javax.crypto.spec.SecretKeySpec

/**
 * Noise_NNpsk0_25519_ChaChaPoly_SHA256 frame helper for ESPHome native API.
 *
 * Implements the full Noise handshake and subsequent encrypted framing.
 */
class NoiseFrameHelper(private val psk: ByteArray) {

    companion object {
        private const val TAG = "ESPAway-Noise"
        private val PROTOCOL_NAME = "Noise_NNpsk0_25519_ChaChaPoly_SHA256".toByteArray()
        private val PROLOGUE = "NoiseAPIInit".toByteArray() + byteArrayOf(0x00, 0x00)
    }

    // Noise symmetric state
    private var h = ByteArray(32) // handshake hash
    private var ck = ByteArray(32) // chaining key
    private var k: ByteArray? = null // cipher key (null = no key set)
    private var n: Long = 0 // cipher nonce

    // Transport state (after handshake)
    private var sendKey: ByteArray? = null
    private var recvKey: ByteArray? = null
    private var sendNonce: Long = 0
    private var recvNonce: Long = 0

    /**
     * Perform the Noise handshake over the given streams.
     * Returns true if the handshake succeeded.
     */
    fun performHandshake(input: InputStream, output: OutputStream): Boolean {
        try {
            // === Initialize Noise state ===
            h = sha256(PROTOCOL_NAME)
            ck = h.copyOf()
            k = null
            n = 0

            // MixHash(prologue)
            mixHash(PROLOGUE)

            // psk token: MixKeyAndHash(psk)
            mixKeyAndHash(psk)

            // e token: generate ephemeral keypair
            val localEphemeralPriv = X25519.generatePrivateKey()
            val localEphemeralPub = X25519.publicFromPrivate(localEphemeralPriv)

            // MixHash(e.public_key)
            mixHash(localEphemeralPub)
            // psk already processed → also MixKey(e.public_key)
            mixKey(localEphemeralPub)

            // EncryptAndHash(empty payload)
            val encryptedEmpty = encryptAndHash(ByteArray(0))

            // === Send hello + handshake in one write (matching Python client) ===
            val noiseMsg = byteArrayOf(0x00) + localEphemeralPub + encryptedEmpty
            val helloFrame = byteArrayOf(0x01, 0x00, 0x00) // empty hello
            val handshakeFrame = ByteArray(3 + noiseMsg.size)
            handshakeFrame[0] = 0x01
            handshakeFrame[1] = ((noiseMsg.size shr 8) and 0xFF).toByte()
            handshakeFrame[2] = (noiseMsg.size and 0xFF).toByte()
            System.arraycopy(noiseMsg, 0, handshakeFrame, 3, noiseMsg.size)
            output.write(helloFrame + handshakeFrame)
            output.flush()
            Log.d(TAG, "Sent hello+handshake (${helloFrame.size} + ${handshakeFrame.size} bytes)")

            // === Read server hello (device name + MAC) ===
            val serverHello = readHandshakeFrame(input)
            if (serverHello == null || serverHello.isEmpty()) {
                Log.e(TAG, "Empty server hello")
                return false
            }

            // First byte: chosen protocol (0x01 = Noise supported)
            val chosenProto = serverHello[0].toInt() and 0xFF
            if (chosenProto != 0x01) {
                Log.e(TAG, "Server does not support noise protocol (chosen=$chosenProto)")
                return false
            }

            val serverInfo = String(serverHello, 1, serverHello.size - 1).replace('\u0000', ' ').trim()
            Log.i(TAG, "Server hello: $serverInfo")

            // === Step 4: Read server noise handshake response ===

            val serverFrame = readHandshakeFrame(input)
            if (serverFrame == null || serverFrame.isEmpty()) {
                Log.e(TAG, "Empty server handshake response")
                return false
            }

            // First byte: 0x00 = success, non-zero = error
            if (serverFrame[0] != 0x00.toByte()) {
                val errorMsg = String(serverFrame, 1, serverFrame.size - 1)
                Log.e(TAG, "Server noise handshake error: $errorMsg")
                return false
            }

            val serverData = serverFrame.copyOfRange(1, serverFrame.size)
            if (serverData.size < 48) { // 32 (key) + 16 (min encrypted payload with tag)
                Log.e(TAG, "Server noise data too short: ${serverData.size} bytes")
                return false
            }

            // e token: server ephemeral key (first 32 bytes)
            val remoteEphemeralPub = serverData.copyOfRange(0, 32)
            val encryptedPayload = serverData.copyOfRange(32, serverData.size)

            // MixHash(re.public_key)
            mixHash(remoteEphemeralPub)
            // psk already processed → also MixKey(re.public_key)
            mixKey(remoteEphemeralPub)

            // ee token: MixKey(DH(e_local, e_remote))
            val dhResult = X25519.computeSharedSecret(localEphemeralPriv, remoteEphemeralPub)
            mixKey(dhResult)

            // DecryptAndHash(server encrypted payload)
            val decrypted = decryptAndHash(encryptedPayload)
            if (decrypted == null) {
                Log.e(TAG, "Failed to decrypt server handshake payload")
                return false
            }
            Log.d(TAG, "Server handshake decrypted OK (${decrypted.size} bytes)")

            // Split: derive transport keys
            // In Noise: k1 = initiator→responder, k2 = responder→initiator
            val (k1, k2) = hkdfSplit()
            sendKey = k1
            recvKey = k2
            sendNonce = 0
            recvNonce = 0

            Log.i(TAG, "Noise handshake complete")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Handshake failed: ${e.message}", e)
            return false
        }
    }

    /**
     * Send an encrypted data frame (post-handshake).
     * Frame format: 0x01 + 2-byte big-endian length + encrypted(payload)
     */
    fun sendFrame(output: OutputStream, data: ByteArray) {
        val key = sendKey ?: throw IllegalStateException("Not connected")
        Log.d(TAG, "sendFrame: plaintext=${data.size} bytes, sendNonce=$sendNonce")
        val encrypted = chaChaPoly1305Encrypt(key, sendNonce, data)
        sendNonce++

        val frame = ByteArray(3 + encrypted.size)
        frame[0] = 0x01
        frame[1] = ((encrypted.size shr 8) and 0xFF).toByte()
        frame[2] = (encrypted.size and 0xFF).toByte()
        System.arraycopy(encrypted, 0, frame, 3, encrypted.size)
        output.write(frame)
        output.flush()
    }

    /**
     * Read and decrypt a data frame (post-handshake).
     * Returns the decrypted payload, or null on error.
     */
    fun readFrame(input: InputStream): ByteArray? {
        val key = recvKey ?: throw IllegalStateException("Not connected")

        // Read header: 1-byte marker + 2-byte length
        val header = readExact(input, 3) ?: run {
            Log.e(TAG, "readFrame: failed to read header")
            return null
        }
        val marker = header[0].toInt() and 0xFF
        if (marker != 0x01) {
            Log.e(TAG, "Bad frame marker: 0x${String.format("%02X", header[0])}")
            return null
        }
        val length = ((header[1].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
        Log.d(TAG, "readFrame: marker=0x${String.format("%02X", marker)}, length=$length, recvNonce=$recvNonce")
        if (length == 0) return ByteArray(0)
        if (length > 65536) {
            Log.e(TAG, "Frame too large: $length")
            return null
        }

        val encrypted = readExact(input, length) ?: run {
            Log.e(TAG, "readFrame: failed to read $length bytes of encrypted data")
            return null
        }
        val decrypted = chaChaPoly1305Decrypt(key, recvNonce, encrypted)
        if (decrypted != null) {
            val hexDump = decrypted.joinToString(" ") { String.format("%02X", it) }
            Log.d(TAG, "readFrame: decrypted ${decrypted.size} bytes: [$hexDump]")
            recvNonce++
        } else {
            Log.e(TAG, "readFrame: decrypt failed (nonce=$recvNonce, encrypted=${encrypted.size} bytes)")
        }
        return decrypted
    }

    // ── Noise primitives ──

    private fun mixHash(data: ByteArray) {
        h = sha256(h + data)
    }

    /** MixKey: ck, k = HKDF2(ck, input); n = 0 */
    private fun mixKey(data: ByteArray) {
        val (newCk, newK) = hkdf2(ck, data)
        ck = newCk
        k = newK
        n = 0
    }

    /** MixKeyAndHash: ck, temp_h, k = HKDF3(ck, input); MixHash(temp_h); n = 0 */
    private fun mixKeyAndHash(data: ByteArray) {
        val (newCk, tempH, newK) = hkdf3(ck, data)
        ck = newCk
        mixHash(tempH)
        k = newK
        n = 0
    }

    /** EncryptAndHash: encrypt plaintext with current k,n,h as AAD; update h */
    private fun encryptAndHash(plaintext: ByteArray): ByteArray {
        val cipherKey = k
        val ciphertext = if (cipherKey != null) {
            val ct = chaChaPoly1305Encrypt(cipherKey, n, plaintext, h)
            n++
            ct
        } else {
            plaintext // No key set → plaintext passes through
        }
        mixHash(ciphertext)
        return ciphertext
    }

    /** DecryptAndHash: decrypt ciphertext with current k,n,h as AAD; update h */
    private fun decryptAndHash(ciphertext: ByteArray): ByteArray? {
        val cipherKey = k
        val plaintext = if (cipherKey != null) {
            if (ciphertext.size < 16) return null // Too short for auth tag
            val pt = chaChaPoly1305Decrypt(cipherKey, n, ciphertext, h) ?: return null
            n++
            pt
        } else {
            ciphertext // No key set → ciphertext passes through
        }
        mixHash(ciphertext)
        return plaintext
    }

    private fun hkdfSplit(): Pair<ByteArray, ByteArray> {
        return hkdf2(ck, ByteArray(0))
    }

    // ── HKDF (RFC 5869 with SHA256) ──

    private fun hkdf2(chainingKey: ByteArray, inputMaterial: ByteArray): Pair<ByteArray, ByteArray> {
        val tempKey = hmacSha256(chainingKey, inputMaterial)
        val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        return Pair(out1, out2)
    }

    private fun hkdf3(chainingKey: ByteArray, inputMaterial: ByteArray): Triple<ByteArray, ByteArray, ByteArray> {
        val tempKey = hmacSha256(chainingKey, inputMaterial)
        val out1 = hmacSha256(tempKey, byteArrayOf(0x01))
        val out2 = hmacSha256(tempKey, out1 + byteArrayOf(0x02))
        val out3 = hmacSha256(tempKey, out2 + byteArrayOf(0x03))
        return Triple(out1, out2, out3)
    }

    // ── Crypto primitives ──

    private fun sha256(data: ByteArray): ByteArray {
        return MessageDigest.getInstance("SHA-256").digest(data)
    }

    private fun hmacSha256(key: ByteArray, data: ByteArray): ByteArray {
        val mac = javax.crypto.Mac.getInstance("HmacSHA256")
        mac.init(SecretKeySpec(key, "HmacSHA256"))
        return mac.doFinal(data)
    }

    private fun chaChaPoly1305Encrypt(key: ByteArray, nonce: Long, plaintext: ByteArray, aad: ByteArray? = null): ByteArray {
        val cipher = Cipher.getInstance("ChaCha20-Poly1305")
        val nonceBytes = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(0).putLong(nonce).array()
        cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonceBytes))
        if (aad != null) cipher.updateAAD(aad)
        return cipher.doFinal(plaintext)
    }

    private fun chaChaPoly1305Decrypt(key: ByteArray, nonce: Long, ciphertext: ByteArray, aad: ByteArray? = null): ByteArray? {
        return try {
            val cipher = Cipher.getInstance("ChaCha20-Poly1305")
            val nonceBytes = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
                .putInt(0).putLong(nonce).array()
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "ChaCha20"), IvParameterSpec(nonceBytes))
            if (aad != null) cipher.updateAAD(aad)
            cipher.doFinal(ciphertext)
        } catch (e: Exception) {
            Log.e(TAG, "Decrypt failed: ${e.message}")
            null
        }
    }

    // ── I/O helpers ──

    private fun sendHandshakeFrame(output: OutputStream, payload: ByteArray) {
        val frame = ByteArray(3 + payload.size)
        frame[0] = 0x01 // Noise protocol marker
        frame[1] = ((payload.size shr 8) and 0xFF).toByte()
        frame[2] = (payload.size and 0xFF).toByte()
        System.arraycopy(payload, 0, frame, 3, payload.size)
        output.write(frame)
        output.flush()
    }

    private fun readHandshakeFrame(input: InputStream): ByteArray? {
        val header = readExact(input, 3) ?: return null
        if (header[0] != 0x01.toByte()) {
            Log.e(TAG, "Expected Noise marker 0x01, got 0x${String.format("%02X", header[0])}")
            return null
        }
        val length = ((header[1].toInt() and 0xFF) shl 8) or (header[2].toInt() and 0xFF)
        if (length == 0) return ByteArray(0)
        return readExact(input, length)
    }

    private fun readExact(input: InputStream, count: Int): ByteArray? {
        val buf = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val n = input.read(buf, offset, count - offset)
            if (n < 0) return null
            offset += n
        }
        return buf
    }
}
