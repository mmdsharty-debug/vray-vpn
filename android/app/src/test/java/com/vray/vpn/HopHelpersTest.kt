package com.vray.vpn

import com.vray.vpn.service.quickHopExitIdFromPin
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class QuickHopPinTest {

    @Test
    fun extractsExitIdFromQuickHopPin() {
        assertEquals("exit-123", quickHopExitIdFromPin("chain:quick:exit-123"))
    }

    @Test
    fun rejectsNonQuickHopPins() {
        assertNull(quickHopExitIdFromPin("chain:local:abc"))
        assertNull(quickHopExitIdFromPin("panel-chain-1"))
        assertNull(quickHopExitIdFromPin(null))
    }

    @Test
    fun rejectsEmptyQuickHopExitId() {
        assertNull(quickHopExitIdFromPin("chain:quick:"))
    }
}

class ManualHopNameTest {

    @Test
    fun joinsCountryNamesInRouteOrder() {
        assertEquals(
            "ترکیه ← اتریش",
            uniqueManualHopName(listOf("ترکیه", "اتریش"), emptyList())
        )
    }

    @Test
    fun addsPersianSuffixWhenNameAlreadyExists() {
        assertEquals(
            "ترکیه ← اتریش (۲)",
            uniqueManualHopName(
                listOf("ترکیه", "اتریش"),
                listOf("ترکیه ← اتریش")
            )
        )
    }

    @Test
    fun generatedNameDoesNotExceedLimit() {
        val result = uniqueManualHopName(
            listOf("نام بسیار طولانی کشور اول", "نام بسیار طولانی کشور دوم"),
            listOf("نام بسیار طولانی کشور اول ← نام بسیار طولانی کشور دوم"),
            maxLength = 40
        )
        assertTrue(result.length <= 40)
    }

    @Test
    fun blankCountryPathUsesFallbackName() {
        assertEquals("هاپ دستی", uniqueManualHopName(emptyList(), emptyList()))
    }
}
