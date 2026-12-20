package kz.bake.navigator

import org.maplibre.android.geometry.LatLng
import org.maplibre.geojson.Point
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt

// CRITICAL: DO NOT MODIFY SNAP-TO-ROUTE MAGNET LOGIC
class RouteMagnet {
    companion object {
        private const val SNAP_RADIUS_METERS = 25.0
        private const val METERS_PER_DEGREE = 111320.0
    }

    data class Match(
        val position: LatLng,
        val bearing: Double,
        val segmentIndex: Int,
        val distanceMeters: Double
    )

    /**
     * Returns the exact projection onto the active route when GPS is within
     * 25 metres. Outside that radius returns null so the caller may use raw GPS.
     */
    fun snap(
        route: List<Point>,
        gps: LatLng,
        travelBearing: Double? = null
    ): Match? {
        if (route.size < 2) return null

        val latScale = METERS_PER_DEGREE
        val lonScale = latScale * cos(Math.toRadians(gps.latitude))
        if (kotlin.math.abs(lonScale) < 0.001) return null

        var bestDistanceSquared = Double.MAX_VALUE
        var bestHeadingDifference = Double.MAX_VALUE
        var bestMatch: Match? = null

        for (index in 0 until route.lastIndex) {
            val a = route[index]
            val b = route[index + 1]

            val ax = (a.latitude() - gps.latitude) * latScale
            val ay = (a.longitude() - gps.longitude) * lonScale
            val bx = (b.latitude() - gps.latitude) * latScale
            val by = (b.longitude() - gps.longitude) * lonScale
            val dx = bx - ax
            val dy = by - ay
            val lengthSquared = dx * dx + dy * dy
            if (lengthSquared < 0.001) continue

            val t = (-(ax * dx + ay * dy) / lengthSquared).coerceIn(0.0, 1.0)
            val projectedX = ax + t * dx
            val projectedY = ay + t * dy
            val distanceSquared = projectedX * projectedX + projectedY * projectedY
            val segmentBearing = (Math.toDegrees(atan2(dy, dx)) + 360.0) % 360.0
            val headingDifference = travelBearing?.let {
                angularDifference(it, segmentBearing)
            } ?: 0.0

            if (distanceSquared < bestDistanceSquared - 4.0 ||
                (kotlin.math.abs(distanceSquared - bestDistanceSquared) <= 4.0 &&
                    headingDifference < bestHeadingDifference)
            ) {
                bestDistanceSquared = distanceSquared
                bestHeadingDifference = headingDifference
                bestMatch = Match(
                    position = LatLng(
                        gps.latitude + projectedX / latScale,
                        gps.longitude + projectedY / lonScale
                    ),
                    bearing = segmentBearing,
                    segmentIndex = index,
                    distanceMeters = sqrt(distanceSquared)
                )
            }
        }

        return bestMatch?.takeIf { it.distanceMeters <= SNAP_RADIUS_METERS }
    }

    private fun angularDifference(a: Double, b: Double): Double =
        kotlin.math.abs(((a - b + 540.0) % 360.0) - 180.0)
}
