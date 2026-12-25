package it.belloworld.mercurygram

import androidx.test.platform.app.InstrumentationRegistry
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.telegram.localization.LocalizationUtils
import java.util.Locale

class MgLocalizationAssetTest {

    /** Chinese has no upstream strings.xml, only ours, and its language packs use the plain "zh" locale. */
    @Test
    fun chineseStringsAreFoundAndPacked() {
        for (locale in listOf(Locale("zh"), Locale("zh", "CN"), Locale("zh", "hans"))) {
            assertEquals("localization_zh.bin", LocalizationUtils.getLocalizationAsset(locale))
        }
        val assets = InstrumentationRegistry.getInstrumentation().targetContext.assets
        assertTrue(assets.open("localization_zh.bin").use { it.read() } > 0)
    }
}
