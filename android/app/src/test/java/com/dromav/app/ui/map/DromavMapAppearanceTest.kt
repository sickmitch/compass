package com.dromav.app.ui.map

import com.dromav.app.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class DromavMapAppearanceTest {
    @Test
    fun dayAndNightResolveIndependentDeploymentStyles() {
        val day = resolveDromavMapAppearance(
            theme = DromavMapTheme.DAY,
            dayStyleUrl = "https://maps.example/day.json",
            nightStyleUrl = "https://maps.example/night.json",
        )
        val night = resolveDromavMapAppearance(
            theme = DromavMapTheme.NIGHT,
            dayStyleUrl = "https://maps.example/day.json",
            nightStyleUrl = "https://maps.example/night.json",
        )

        assertEquals("https://maps.example/day.json", day.styleUrl)
        assertEquals("https://maps.example/night.json", night.styleUrl)
        assertEquals(0xFF009DFF.toInt(), night.palette.route)
        assertNotEquals(day.palette.route, night.palette.route)
        assertNotEquals(day.palette.markerStroke, night.palette.markerStroke)
        assertNotEquals(day.palette.cng, day.palette.selectedCng)
        assertNotEquals(night.palette.cng, night.palette.selectedCng)
    }

    @Test
    fun loadColorMatchesTheBundledStyleBackground() {
        DromavMapTheme.entries.forEach { theme ->
            val appearance = resolveDromavMapAppearance(
                theme = theme,
                dayStyleUrl = "dromav-day.json",
                nightStyleUrl = "dromav-night.json",
            )
            val style = File("src/main/assets/${appearance.styleUrl}").readText()
            val background = requireNotNull(
                Regex("\"background-color\"\\s*:\\s*\"#([0-9a-fA-F]{6})\"").find(style),
            ).groupValues[1]
            assertEquals(0xFF000000.toInt() or background.toInt(16), appearance.loadColor)
        }
    }

    @Test
    fun logClassificationDoesNotExposeRemoteStyleUrl() {
        assertEquals("bundled", mapStyleSource("asset://dromav-day.json"))
        assertEquals("remote_https", mapStyleSource("https://secret.example/style?token=value"))
        assertEquals("custom", mapStyleSource("file:///tmp/style.json"))
    }

    @Test
    fun navigationPuckUsesTheDoubledIconScale() {
        assertEquals(1.10f, NAVIGATION_PUCK_ICON_SCALE)
        assertEquals(0.55f, NAVIGATION_PUCK_MIN_ICON_SCALE)
        assertEquals(NAVIGATION_PUCK_ICON_SCALE * 0.5f, NAVIGATION_PUCK_MIN_ICON_SCALE)
        assert(NAVIGATION_PUCK_MIN_SCALE_ZOOM < NAVIGATION_PUCK_FULL_SCALE_ZOOM)
    }

    @Test
    fun navigationPuckUsesMaterialDayAndNightAssets() {
        val day = resolveDromavMapAppearance(
            theme = DromavMapTheme.DAY,
            dayStyleUrl = "asset://day.json",
            nightStyleUrl = "asset://night.json",
        )
        val night = resolveDromavMapAppearance(
            theme = DromavMapTheme.NIGHT,
            dayStyleUrl = "asset://day.json",
            nightStyleUrl = "asset://night.json",
        )

        assertEquals(R.drawable.ic_navigation_vehicle, day.navigationPuckDrawableRes())
        assertEquals(R.drawable.ic_navigation_vehicle_night, night.navigationPuckDrawableRes())
        assertNotEquals(day.navigationPuckDrawableRes(), night.navigationPuckDrawableRes())
    }

    @Test
    fun activeNavigationRouteUsesHighVisibilityLineAndDirectionalChevrons() {
        assertEquals(0xFF79FFA8.toInt(), NAVIGATION_REMAINING_ROUTE_COLOR)
        assertTrue(NAVIGATION_REMAINING_ROUTE_WIDTH > 7f)
        assertTrue(NAVIGATION_ROUTE_CHEVRON_SPACING > 0f)
        assertTrue(NAVIGATION_ROUTE_CHEVRON_SCALE > 0f)
    }
}
