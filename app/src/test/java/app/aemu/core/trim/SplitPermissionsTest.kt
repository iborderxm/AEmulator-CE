package app.aemu.core.trim

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SplitPermissionsTest {
    private val gms = "com.google.android.gms"

    private val doc = """
        <?xml version="1.0" encoding="utf-8"?>
        <permissions>
            <split-permission name="com.google.android.gms.permission.ACTIVITY_RECOGNITION"
                              targetSdk="29">
                <new-permission name="android.permission.ACTIVITY_RECOGNITION" />
            </split-permission>
        </permissions>
    """.trimIndent()

    @Test
    fun removesSplitWhoseProviderWasDeleted() {
        val (out, dropped) = pruneSplitPermissionsXml(doc, setOf(gms))
        assertEquals(listOf("com.google.android.gms.permission.ACTIVITY_RECOGNITION"), dropped)
        assertFalse(out.contains("<split-permission"))
        assertTrue(out.contains("<permissions>"))
    }

    @Test
    fun keepsSplitsOfSurvivingPackages() {
        val (out, dropped) = pruneSplitPermissionsXml(doc, setOf("com.example.other"))
        assertTrue(dropped.isEmpty())
        assertEquals(doc, out)
    }

    @Test
    fun noOpWhenNothingRemoved() {
        val (out, dropped) = pruneSplitPermissionsXml(doc, emptySet())
        assertTrue(dropped.isEmpty())
        assertEquals(doc, out)
    }

    @Test
    fun leavesPlainPermissionsUntouched() {
        val plain = "<permissions><feature name=\"android.hardware.wifi\" /></permissions>"
        val (out, dropped) = pruneSplitPermissionsXml(plain, setOf(gms))
        assertTrue(dropped.isEmpty())
        assertEquals(plain, out)
    }

    @Test
    fun removesOnlyTargetedSplitInMixedDocument() {
        val mixed = """
            <permissions>
                <split-permission name="com.google.android.gms.permission.ACTIVITY_RECOGNITION" targetSdk="29">
                    <new-permission name="android.permission.ACTIVITY_RECOGNITION" />
                </split-permission>
                <split-permission name="com.example.keep.permission.LEGACY" targetSdk="30">
                    <new-permission name="com.example.keep.permission.MODERN" />
                </split-permission>
            </permissions>
        """.trimIndent()
        val (out, dropped) = pruneSplitPermissionsXml(mixed, setOf(gms))
        assertEquals(1, dropped.size)
        assertFalse(out.contains("ACTIVITY_RECOGNITION"))
        assertTrue(out.contains("com.example.keep.permission.LEGACY"))
        assertTrue(out.contains("<split-permission"))
    }

    @Test
    fun frameworkSplitIsNeverTouched() {
        // android (framework-res) is critical and can never be a removed package
        val framework = """
            <permissions>
                <split-permission name="android.permission.READ_EXTERNAL_STORAGE" targetSdk="29">
                    <new-permission name="android.permission.READ_MEDIA_IMAGES" />
                </split-permission>
            </permissions>
        """.trimIndent()
        val (out, dropped) = pruneSplitPermissionsXml(framework, setOf(gms))
        assertTrue(dropped.isEmpty())
        assertEquals(framework, out)
    }
}
