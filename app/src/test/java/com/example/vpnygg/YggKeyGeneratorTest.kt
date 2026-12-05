package com.example.vpnygg

import com.example.vpnygg.ygg.YggKeyGenerator
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.security.SecureRandom

class YggKeyGeneratorTest {
    @Test
    fun generatedKeyHasExpectedShape() {
        val key = YggKeyGenerator.generate(SecureRandom())

        assertEquals(128, key.privateKeyHex.length)
        assertEquals(64, key.publicKeyHex.length)
        assertTrue(key.privateKeyHex.endsWith(key.publicKeyHex))
        assertTrue(key.address.startsWith("02"))
        assertTrue(Regex("^[0-9a-f]{4}(:[0-9a-f]{4}){7}$").matches(key.address))
    }

    @Test
    fun generatedKeysAreDifferent() {
        val first = YggKeyGenerator.generate(SecureRandom())
        val second = YggKeyGenerator.generate(SecureRandom())

        assertNotEquals(first.privateKeyHex, second.privateKeyHex)
        assertNotEquals(first.publicKeyHex, second.publicKeyHex)
        assertNotEquals(first.address, second.address)
    }

    @Test
    fun fromSeedIsDeterministicAndCombinesSeedWithPublicKey() {
        val seed = ByteArray(32) { (it + 1).toByte() }
        val publicKey = ByteArray(32) { (255 - it).toByte() }

        val first = YggKeyGenerator.fromSeed(seed, publicKey)
        val second = YggKeyGenerator.fromSeed(seed, publicKey)

        assertEquals(first, second)
        assertEquals(seed.toHex() + publicKey.toHex(), first.privateKeyHex)
        assertEquals(publicKey.toHex(), first.publicKeyHex)
        assertTrue(first.address.startsWith("02"))
    }

    @Test
    fun formatsIpv6AsEightLowercaseGroups() {
        val bytes = ByteArray(16) { it.toByte() }

        assertEquals(
            "0001:0203:0405:0607:0809:0a0b:0c0d:0e0f",
            YggKeyGenerator.formatIpv6(bytes),
        )
    }

    @Test(expected = IllegalArgumentException::class)
    fun rejectsNonSixteenByteAddress() {
        YggKeyGenerator.formatIpv6(ByteArray(15))
    }

    private fun ByteArray.toHex(): String = joinToString("") { "%02x".format(it) }
}
