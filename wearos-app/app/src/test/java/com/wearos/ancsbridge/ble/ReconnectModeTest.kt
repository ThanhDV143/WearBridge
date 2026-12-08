package com.wearos.ancsbridge.ble

import com.wearos.ancsbridge.model.ConnectionState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ReconnectModeTest {

    @Test
    fun `nothing stored keeps the autoConnect default`() {
        assertEquals(ReconnectMode.AUTO_CONNECT, ReconnectMode.fromStored(null))
    }

    @Test
    fun `stored advertise mode is read back`() {
        assertEquals(ReconnectMode.ADVERTISE, ReconnectMode.fromStored("ADVERTISE"))
    }

    @Test
    fun `unknown or differently cased values fall back to autoConnect`() {
        assertEquals(ReconnectMode.AUTO_CONNECT, ReconnectMode.fromStored("advertise"))
        assertEquals(ReconnectMode.AUTO_CONNECT, ReconnectMode.fromStored("SOME_FUTURE_MODE"))
        assertEquals(ReconnectMode.AUTO_CONNECT, ReconnectMode.fromStored(""))
    }

    @Test
    fun `pairing and connected sessions prevent a parallel reconnect`() {
        assertTrue(ConnectionState.Connecting("iPhone").isLinkInUse)
        assertTrue(ConnectionState.Bonding("iPhone").isLinkInUse)
        assertTrue(ConnectionState.Connected("iPhone").isLinkInUse)

        assertFalse(ConnectionState.Idle.isLinkInUse)
        assertFalse(ConnectionState.Disconnected().isLinkInUse)
        assertFalse(ConnectionState.NotificationsUnavailable.isLinkInUse)
        assertFalse(ConnectionState.Error("GATT timeout").isLinkInUse)
    }
}
