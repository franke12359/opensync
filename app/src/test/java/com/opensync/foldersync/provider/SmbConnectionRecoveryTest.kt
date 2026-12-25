package com.opensync.foldersync.provider

import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import java.io.IOException
import java.net.SocketException

class SmbConnectionRecoveryTest {

    @Test
    fun wrappedTransportFailureReconnectsAndRetriesOnlyOnce() {
        var attempts = 0
        var resets = 0
        var reconnects = 0

        val result = SmbConnectionRecovery.execute(
            retryTransportFailure = true,
            resetConnection = { resets++ },
            reconnect = { reconnects++ }
        ) {
            attempts++
            if (attempts == 1) throw IOException("SMB stream failed", SocketException("connection closed"))
            "recovered"
        }

        assertEquals("recovered", result)
        assertEquals(2, attempts)
        assertEquals(1, resets)
        assertEquals(1, reconnects)
    }

    @Test
    fun interruptedMutationInvalidatesConnectionWithoutReplaying() {
        var attempts = 0
        var resets = 0
        var reconnects = 0

        assertThrows(SocketException::class.java) {
            SmbConnectionRecovery.execute(
                retryTransportFailure = false,
                resetConnection = { resets++ },
                reconnect = { reconnects++ }
            ) {
                attempts++
                throw SocketException("connection closed")
            }
        }

        assertEquals(1, attempts)
        assertEquals(1, resets)
        assertEquals(0, reconnects)
    }

    @Test
    fun nonTransportFailureDoesNotTriggerReconnect() {
        var resets = 0
        var reconnects = 0

        assertThrows(IllegalArgumentException::class.java) {
            SmbConnectionRecovery.execute(
                retryTransportFailure = true,
                resetConnection = { resets++ },
                reconnect = { reconnects++ }
            ) {
                throw IllegalArgumentException("invalid SMB path")
            }
        }

        assertEquals(0, resets)
        assertEquals(0, reconnects)
    }
}