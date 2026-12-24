package com.duckchess.live.debug

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class WirelessDebuggingPairingCoordinatorTest {
    @Test
    fun extractsSixDigitCodeFromSettingsPairingScreen() {
        assertEquals(
            "123456",
            WirelessDebuggingPairingCoordinator.parsePairingCode(
                "Wireless debugging Pair device with pairing code 123-456"
            )
        )
    }

    @Test
    fun acceptsSpaceOrNoSeparator() {
        assertEquals(
            "908172",
            WirelessDebuggingPairingCoordinator.parsePairingCode(
                "Pairing code for Wireless debugging: 908 172"
            )
        )
        assertEquals(
            "654321",
            WirelessDebuggingPairingCoordinator.parsePairingCode(
                "Wireless debugging Pairing code 654321"
            )
        )
    }

    @Test
    fun rejectsUnrelatedScreenAndMalformedOrLongCodes() {
        assertNull(WirelessDebuggingPairingCoordinator.parsePairingCode("Wi-Fi password 123-456"))
        assertNull(WirelessDebuggingPairingCoordinator.parsePairingCode("Wireless debugging pairing code 12-3456"))
        assertNull(WirelessDebuggingPairingCoordinator.parsePairingCode("Wireless debugging pairing code 1234567"))
    }
}
