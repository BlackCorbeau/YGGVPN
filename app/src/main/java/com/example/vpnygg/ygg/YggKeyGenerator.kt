package com.example.vpnygg.ygg

import org.bouncycastle.crypto.generators.Ed25519KeyPairGenerator
import org.bouncycastle.crypto.params.Ed25519KeyGenerationParameters
import org.bouncycastle.crypto.params.Ed25519PrivateKeyParameters
import org.bouncycastle.crypto.params.Ed25519PublicKeyParameters
import java.security.MessageDigest
import java.security.SecureRandom

/**
 * Yggdrasil identity is an Ed25519 key pair. The overlay address is derived
 * from SHA-512(publicKey): the first 16 bytes become the IPv6 address with
 * the 0x02 prefix (Yggdrasil's 200::/7 range).
 */
object YggKeyGenerator {
    data class KeyMaterial(
        val privateKeyHex: String,
        val publicKeyHex: String,
        val address: String,
    )

    fun generate(random: SecureRandom = SecureRandom()): KeyMaterial {
        val generator = Ed25519KeyPairGenerator()
        generator.init(Ed25519KeyGenerationParameters(random))
        val pair = generator.generateKeyPair()
        val privateKey = pair.private as Ed25519PrivateKeyParameters
        val publicKey = pair.public as Ed25519PublicKeyParameters
        return fromSeed(privateKey.encoded, publicKey.encoded)
    }

    fun fromSeed(seed: ByteArray, publicKey: ByteArray): KeyMaterial {
        val digest = MessageDigest.getInstance("SHA-512").digest(publicKey)
        val addressBytes = digest.copyOfRange(0, 16)
        addressBytes[0] = 0x02
        // Yggdrasil native config expects a 64-byte Ed25519 private key:
        // 32-byte seed followed by the 32-byte public key.
        val fullPrivate = seed + publicKey
        return KeyMaterial(
            privateKeyHex = fullPrivate.toHex(),
            publicKeyHex = publicKey.toHex(),
            address = formatIpv6(addressBytes),
        )
    }

    fun formatIpv6(bytes: ByteArray): String {
        require(bytes.size == 16)
        return bytes.toList()
            .chunked(2)
            .joinToString(":") { pair ->
                "%02x%02x".format(pair[0], pair[1])
            }
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
