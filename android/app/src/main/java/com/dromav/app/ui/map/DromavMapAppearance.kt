package com.dromav.app.ui.map

import androidx.compose.runtime.Composable
import com.dromav.app.BuildConfig
import com.dromav.app.R
import com.dromav.app.ui.theme.LocalDromavDarkTheme

internal enum class DromavMapTheme {
    DAY,
    NIGHT,
}

internal data class DromavMapPalette(
    val route: Int,
    val travelledRoute: Int,
    val origin: Int,
    val destination: Int,
    val cng: Int,
    val selectedCng: Int,
    val markerStroke: Int,
    val markerText: Int,
)

internal data class DromavMapAppearance(
    val theme: DromavMapTheme,
    val styleUrl: String,
    val palette: DromavMapPalette,
    /** Covers a new map until its style is drawn; matches the bundled style background. */
    val loadColor: Int,
)

@Composable
internal fun dromavMapAppearance(): DromavMapAppearance = resolveDromavMapAppearance(
    theme = if (LocalDromavDarkTheme.current) DromavMapTheme.NIGHT else DromavMapTheme.DAY,
    dayStyleUrl = BuildConfig.COMPASS_MAP_DAY_STYLE_URL,
    nightStyleUrl = BuildConfig.COMPASS_MAP_NIGHT_STYLE_URL,
)

internal fun resolveDromavMapAppearance(
    theme: DromavMapTheme,
    dayStyleUrl: String,
    nightStyleUrl: String,
): DromavMapAppearance = when (theme) {
    DromavMapTheme.DAY -> DromavMapAppearance(
        theme = theme,
        styleUrl = dayStyleUrl,
        palette = DromavMapPalette(
            route = 0xFF006C4C.toInt(),
            travelledRoute = 0xFF69716C.toInt(),
            origin = 0xFF08783E.toInt(),
            destination = 0xFFB73024.toInt(),
            cng = 0xFF006D5B.toInt(),
            selectedCng = 0xFFE28719.toInt(),
            markerStroke = 0xFFFFFFFF.toInt(),
            markerText = 0xFFFFFFFF.toInt(),
        ),
        loadColor = 0xFFF5F3ED.toInt(),
    )
    DromavMapTheme.NIGHT -> DromavMapAppearance(
        theme = theme,
        styleUrl = nightStyleUrl,
        palette = DromavMapPalette(
            route = 0xFF009DFF.toInt(),
            travelledRoute = 0xFF718078.toInt(),
            origin = 0xFF50E28B.toInt(),
            destination = 0xFFFF7769.toInt(),
            cng = 0xFF35CDA0.toInt(),
            selectedCng = 0xFFFFC857.toInt(),
            markerStroke = 0xFF071A12.toInt(),
            markerText = 0xFF071A12.toInt(),
        ),
        loadColor = 0xFF090C0A.toInt(),
    )
}

internal fun mapStyleSource(styleUrl: String): String = when {
    styleUrl.startsWith("asset://") -> "bundled"
    styleUrl.startsWith("https://") -> "remote_https"
    else -> "custom"
}

internal fun DromavMapAppearance.navigationPuckDrawableRes(): Int = when (theme) {
    DromavMapTheme.DAY -> R.drawable.ic_navigation_vehicle
    DromavMapTheme.NIGHT -> R.drawable.ic_navigation_vehicle_night
}

internal fun DromavMapAppearance.navigationRouteColor(): Int = when (theme) {
    DromavMapTheme.DAY -> 0xFF006C4C.toInt()
    DromavMapTheme.NIGHT -> NAVIGATION_REMAINING_ROUTE_COLOR
}
