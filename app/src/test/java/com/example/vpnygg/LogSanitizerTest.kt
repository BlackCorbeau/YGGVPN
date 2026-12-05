package com.example.vpnygg

import com.example.vpnygg.data.LogSanitizer
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class LogSanitizerTest {
    private val sanitizer = LogSanitizer()

    @Test
    fun redactsUuid() {
        val message = sanitizer.sanitize(
            "proxy uuid=11111111-2222-3333-4444-555555555555 connected",
        )

        assertEquals("proxy uuid=<uuid> connected", message)
    }

    @Test
    fun redactsLongHexValues() {
        val hex = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        val message = sanitizer.sanitize("reality public-key: $hex")

        assertEquals("reality public-key: <hex>", message)
    }

    @Test
    fun redactsUrlQueryString() {
        val message = sanitizer.sanitize(
            "GET https://sub.example.com/clash?token=secret&id=42 failed",
        )

        assertEquals("GET https://sub.example.com/clash?<скрыто> failed", message)
    }

    @Test
    fun redactsSecretFields() {
        val message = sanitizer.sanitize(
            "password: hunter2 token=abc private-key=12345 secret = value",
        )

        assertFalse(message.contains("hunter2"))
        assertFalse(message.contains("abc"))
        assertFalse(message.contains("12345"))
        assertFalse(message.contains("value"))
        assertTrue(message.contains("<скрыто>"))
    }

    @Test
    fun keepsOrdinaryTextUntouched() {
        val message = "Yggstack запущен на 127.0.0.1:1080, пиров: 3"

        assertEquals(message, sanitizer.sanitize(message))
    }
}
