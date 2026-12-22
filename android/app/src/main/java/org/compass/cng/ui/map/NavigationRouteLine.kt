package org.compass.cng.ui.map

import org.compass.cng.domain.model.Coordinate
import org.maplibre.android.maps.Style
import org.maplibre.android.style.sources.GeoJsonSource
import org.maplibre.geojson.Point
import kotlin.math.abs

/**
 * Splits the remaining and travelled route lines at the animated puck, so the remaining line
 * starts exactly under the puck instead of at the last matched fix the puck has already passed.
 *
 * The long parts of the line only change when the puck crosses a route vertex; on display frames
 * only two short head segments (the puck to the adjacent vertices) are replaced.
 */
internal class NavigationRouteLine(geometry: List<Coordinate>) {
    private val points = geometry.map { Point.fromLngLat(it.longitude, it.latitude) }
    private var style: Style? = null
    private var remainingFar: GeoJsonSource? = null
    private var remainingHead: GeoJsonSource? = null
    private var travelledFar: GeoJsonSource? = null
    private var travelledHead: GeoJsonSource? = null
    private var segment = -1
    private var latitude = Double.NaN
    private var longitude = Double.NaN

    /** Places the split at the puck lying on [segment] (route vertex segment to segment + 1). */
    fun update(style: Style, segment: Int, latitude: Double, longitude: Double) {
        if (points.size < 2) return
        if (style !== this.style && !bind(style)) return
        val index = segment.coerceIn(0, points.size - 2)
        val segmentChanged = index != this.segment
        if (!segmentChanged && abs(latitude - this.latitude) < MINIMUM_STEP_DEGREES &&
            abs(longitude - this.longitude) < MINIMUM_STEP_DEGREES
        ) return
        if (segmentChanged) {
            remainingFar?.setGeoJson(lineFeature(points.subList(index + 1, points.size)))
            travelledFar?.setGeoJson(lineFeature(points.subList(0, index + 1)))
        }
        val puck = Point.fromLngLat(longitude, latitude)
        remainingHead?.setGeoJson(lineFeature(listOf(puck, points[index + 1])))
        travelledHead?.setGeoJson(lineFeature(listOf(points[index], puck)))
        this.segment = index
        this.latitude = latitude
        this.longitude = longitude
    }

    private fun bind(style: Style): Boolean {
        val remainingFar = style.getSourceAs<GeoJsonSource>(REMAINING_SOURCE) ?: return false
        val remainingHead = style.getSourceAs<GeoJsonSource>(REMAINING_HEAD_SOURCE) ?: return false
        val travelledFar = style.getSourceAs<GeoJsonSource>(TRAVELLED_SOURCE) ?: return false
        val travelledHead = style.getSourceAs<GeoJsonSource>(TRAVELLED_HEAD_SOURCE) ?: return false
        this.style = style
        this.remainingFar = remainingFar
        this.remainingHead = remainingHead
        this.travelledFar = travelledFar
        this.travelledHead = travelledHead
        segment = -1
        return true
    }

    private companion object {
        /** About 0.1 m: smaller puck steps are invisible at navigation zoom levels. */
        const val MINIMUM_STEP_DEGREES = 1e-6
    }
}

internal const val REMAINING_SOURCE = "navigation-remaining-source"
internal const val REMAINING_HEAD_SOURCE = "navigation-remaining-head-source"
internal const val TRAVELLED_SOURCE = "navigation-travelled-source"
internal const val TRAVELLED_HEAD_SOURCE = "navigation-travelled-head-source"
