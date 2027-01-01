package com.dromav.app.ui.theme

import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class DromavThemeTest {
    @Test
    fun brandedMaterialSchemesKeepNavigationContrastInBothThemes() {
        assertEquals(Color(0xFF006C4C), DromavLightColors.primary)
        assertEquals(Color(0xFF91F0BC), DromavDarkColors.primary)
        assertEquals(Color.Black, DromavDarkColors.background)
        assertEquals(Color.Black, DromavDarkColors.surface)
        assertEquals(Color.Black, DromavDarkColors.surfaceContainerLowest)
        assertEquals(Color.Transparent, DromavDarkColors.surfaceTint)
        assertNotEquals(DromavLightColors.primary, DromavLightColors.surface)
        assertNotEquals(DromavDarkColors.primary, DromavDarkColors.surface)
        assertNotEquals(DromavLightColors.outline, DromavLightColors.background)
        assertNotEquals(DromavDarkColors.outline, DromavDarkColors.background)
    }

    @Test
    fun controlsUseAutomotiveFriendlyMaterialTouchTargets() {
        assertEquals(56.dp, DromavControlMinimumHeight)
        assertEquals(48.dp, DromavCompactControlMinimumHeight)
    }
}
