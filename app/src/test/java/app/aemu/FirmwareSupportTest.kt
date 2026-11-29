package app.aemu

import app.aemu.core.FirmwareSupport
import app.aemu.core.Kernel64
import app.aemu.core.UnsupportedFirmwareException
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

class FirmwareSupportTest {
    @Test
    fun acceptsOnlyAndroid7Through17() {
        assertFalse(FirmwareSupport.isSupported(0))
        assertFalse(FirmwareSupport.isSupported(23))
        assertTrue(FirmwareSupport.isSupported(24))
        assertTrue(FirmwareSupport.isSupported(32))
        assertTrue(FirmwareSupport.isSupported(37))
        assertFalse(FirmwareSupport.isSupported(38))
    }

    @Test
    fun rejectsOutOfRangeAndUnknownVersions() {
        for (api in listOf(0, 23, 38)) {
            assertThrows(UnsupportedFirmwareException::class.java) {
                FirmwareSupport.requireSupported(api)
            }
        }
    }

    @Test
    fun keepsAndroid12LOnKernel31() {
        assertEquals(Kernel64.A12, Kernel64.forApi(32))
    }
}
