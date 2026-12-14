package com.ziribrowser

import com.ziribrowser.ui.WallpaperPresets
import com.ziribrowser.ui.presetLuminance
import com.ziribrowser.ui.readableFade
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class WallpaperContrastTest {
    @Test fun darkPictureUnderLightThemeIsFadedEnough() {
        val f = readableFade(0.55f, 0.2f, 0.98f, light = true)
        assertTrue(f > 0.5f)
        // the composite must end up light
        assertTrue(0.2f * (1 - f) + 0.98f * f >= 0.69f)
    }

    @Test fun brightPictureUnderDarkThemeIsDarkened() {
        val f = readableFade(0.55f, 0.85f, 0.02f, light = false)
        assertTrue(0.85f * (1 - f) + 0.02f * f <= 0.37f)
    }

    @Test fun usersHigherFadeIsKept() {
        assertEquals(0.9f, readableFade(0.9f, 0.5f, 0.98f, light = true), 0.001f)
    }

    @Test fun easyCombinationsAreLeftAlone() {
        assertEquals(0.3f, readableFade(0.3f, 0.95f, 0.98f, light = true), 0.001f)
        assertEquals(0.3f, readableFade(0.3f, 0.05f, 0.02f, light = false), 0.001f)
    }

    @Test fun presetBrightnessIsSensible() {
        val dark = WallpaperPresets.first { it.id == "midnight" }
        val bright = WallpaperPresets.first { it.id == "sand" }
        assertTrue(presetLuminance(dark) < 0.3f)
        assertTrue(presetLuminance(bright) > 0.6f)
    }
}
