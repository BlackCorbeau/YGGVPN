package com.example.vpnygg

import com.example.vpnygg.util.Validation
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ValidationTest {
    @Test
    fun validatesPorts() {
        assertFalse(Validation.isValidPort(0))
        assertTrue(Validation.isValidPort(1))
        assertTrue(Validation.isValidPort(65535))
        assertFalse(Validation.isValidPort(65536))

        assertFalse(Validation.isValidLocalPort(1023))
        assertTrue(Validation.isValidLocalPort(1024))
        assertTrue(Validation.isValidLocalPort(65535))
        assertFalse(Validation.isValidLocalPort(-1))
    }

    @Test
    fun recognizesYggdrasilIpv6Range() {
        assertTrue(Validation.isYggdrasilIpv6("200:aaaa:bbbb::1"))
        assertTrue(Validation.isYggdrasilIpv6("[200:aaaa:bbbb::1]"))
        assertFalse(Validation.isYggdrasilIpv6("2001:db8::1"))
        assertFalse(Validation.isYggdrasilIpv6("8.8.8.8"))
        assertFalse(Validation.isYggdrasilIpv6("not-an-ip"))
    }

    @Test
    fun normalizesBracketedIpv6() {
        assertEquals("200:aaaa::1", Validation.normalizeYggdrasilIpv6("[200:aaaa::1]"))
        assertEquals("200:aaaa::1", Validation.normalizeYggdrasilIpv6(" 200:aaaa::1 "))
    }

    @Test
    fun validatesHosts() {
        assertTrue(Validation.isValidHost("c.example.com"))
        assertTrue(Validation.isValidHost("127.0.0.1"))
        assertTrue(Validation.isValidHost("[200:aaaa::1]"))
        assertFalse(Validation.isValidHost(""))
        assertFalse(Validation.isValidHost("bad host"))
        assertFalse(Validation.isValidHost("-leading.example"))
    }

    @Test
    fun parsesPeerHostAndPort() {
        assertEquals("example.com" to 443, Validation.parsePeerHostPort("example.com:443"))
        assertEquals("200:aaaa::1" to 8443, Validation.parsePeerHostPort("[200:aaaa::1]:8443"))
        assertEquals("example.com" to 443, Validation.parsePeerHostPort("example.com:443/path"))
        assertNull(Validation.parsePeerHostPort("example.com"))
        assertNull(Validation.parsePeerHostPort("example.com:0"))
        assertNull(Validation.parsePeerHostPort("example.com:notaport"))
        assertNull(Validation.parsePeerHostPort(":443"))
    }

    @Test
    fun validatesAndNormalizesPeerUris() {
        assertTrue(Validation.isValidPeerUri("tcp://example.com:443"))
        assertTrue(Validation.isValidPeerUri("tls://[200:aaaa::1]:8443"))
        assertTrue(Validation.isValidPeerUri("example.com:443"))
        assertFalse(Validation.isValidPeerUri(""))
        assertFalse(Validation.isValidPeerUri("tcp://example.com"))
        assertFalse(Validation.isValidPeerUri("http://example.com:80"))

        assertEquals("tcp://example.com:443", Validation.normalizePeerUri("example.com:443"))
        assertEquals("tls://example.com:443", Validation.normalizePeerUri(" tls://example.com:443 "))
    }
}
