package com.backrecorderapp.ui.keepalive

import com.backrecorderapp.R
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Locale

class DeviceVendorTest {

    @Test
    fun eachRequiredManufacturerMapsToItsOwnGuide() {
        assertEquals(DeviceVendor.XIAOMI, DeviceVendor.from("Xiaomi", "Redmi"))
        assertEquals(DeviceVendor.SAMSUNG, DeviceVendor.from("samsung", "samsung"))
        assertEquals(DeviceVendor.HUAWEI, DeviceVendor.from("HUAWEI", "HUAWEI"))
        assertEquals(DeviceVendor.ONEPLUS, DeviceVendor.from("OnePlus", "OnePlus"))
        assertEquals(DeviceVendor.OPPO, DeviceVendor.from("OPPO", "OPPO"))
        assertEquals(DeviceVendor.OPPO, DeviceVendor.from("realme", "realme"))
        assertEquals(DeviceVendor.VIVO, DeviceVendor.from("vivo", "vivo"))
    }

    @Test
    fun subBrandIsRecognisedFromBrandWhenManufacturerIsUnknown() {
        assertEquals(DeviceVendor.HUAWEI, DeviceVendor.from("HONOR-OEM", "HONOR"))
        assertEquals(DeviceVendor.VIVO, DeviceVendor.from(null, "iQOO"))
        assertEquals(DeviceVendor.XIAOMI, DeviceVendor.from("", "POCO"))
    }

    @Test
    fun manufacturerWinsOverBrandWhenBothAreKnown() {
        assertEquals(DeviceVendor.XIAOMI, DeviceVendor.from("Xiaomi", "vivo"))
    }

    @Test
    fun unknownOrMissingManufacturerFallsBackToGeneric() {
        assertEquals(DeviceVendor.GENERIC, DeviceVendor.from("Google", "google"))
        assertEquals(DeviceVendor.GENERIC, DeviceVendor.from(null, null))
        assertEquals(DeviceVendor.GENERIC, DeviceVendor.from("  ", ""))
    }

    @Test
    fun matchingIgnoresSurroundingWhitespace() {
        assertEquals(DeviceVendor.SAMSUNG, DeviceVendor.from(" Samsung ", null))
    }

    @Test
    fun matchingDoesNotDependOnTheDefaultLocale() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.forLanguageTag("tr-TR"))
        try {
            assertEquals(DeviceVendor.XIAOMI, DeviceVendor.from("XIAOMI", null))
            assertEquals(DeviceVendor.VIVO, DeviceVendor.from("VIVO", null))
        } finally {
            Locale.setDefault(previous)
        }
    }

    @Test
    fun everyGuideHasStepsAndADontKillMyAppLink() {
        DeviceVendor.entries.forEach { vendor ->
            assertTrue("$vendor has no steps", vendor.steps.isNotEmpty())
            assertTrue(vendor.dontKillMyAppUrl.startsWith("https://dontkillmyapp.com/"))
        }
    }

    @Test
    fun everyNamedVendorOffersADeepLinkAndGenericOffersNone() {
        DeviceVendor.entries.filter { it != DeviceVendor.GENERIC }.forEach { vendor ->
            assertTrue("$vendor has no deep link", vendor.settingsTargets.isNotEmpty())
        }
        assertTrue(DeviceVendor.GENERIC.settingsTargets.isEmpty())
        assertEquals(R.string.keep_alive_vendor_generic, DeviceVendor.GENERIC.displayName)
    }
}
