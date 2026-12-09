package com.esp32nav.companion

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertTrue
import org.junit.Test

class NetworkClientTest {
    @Test
    fun sharedClientUsesMobileFriendlyTimeoutsAndRedirects() {
        val client = NetworkClient.shared

        assertEquals(20_000, client.connectTimeoutMillis)
        assertEquals(25_000, client.readTimeoutMillis)
        assertEquals(20_000, client.writeTimeoutMillis)
        assertEquals(35_000, client.callTimeoutMillis)
        assertTrue(client.followRedirects)
        assertTrue(client.followSslRedirects)
        assertTrue(client.retryOnConnectionFailure)
        assertNotSame(okhttp3.Dns.SYSTEM, client.dns)
    }
}
