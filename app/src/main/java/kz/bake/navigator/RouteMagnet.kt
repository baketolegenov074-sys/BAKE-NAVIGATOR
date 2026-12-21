package kz.bake.navigator

import android.animation.ValueAnimator
import android.view.animation.LinearInterpolator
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
        private const val SNAP_RADIUS_METERS = 18.0
        private const val METERS_PER_DEGREE = 111320.0
        private const val ANIMATION_DURATION_MS = 950L
        private const val STOP_SPEED_KMH = 3.0
    }

    data class Match(
        val position: LatLng,
        val bearing: Double,
        val segmentIndex: Int,
        val distanceMeters: Double,
        val routeProgressMeters: Double
    )

    private var displayedPosition: LatLng? = null
    private var displayedBearing: Double = 0.0
    private var lastAcceptedMatch: Match? = null
    private var markerAnimator: ValueAnimator? = null

    /** GPS within 18m is projected onto the active route; outside releases the magnet. */
    fun snap(
        route: List<Point>,
        gps: LatLng,
        travelBearing: Double? = null,
        speedKmh: Double = Double.POSITIVE_INFINITY
    ): Match? {
        if (route.size < 2) return null
        if (speedKmh < STOP_SPEED_KMH) return lastAcceptedMatch

        val latScale = METERS_PER_DEGREE
        val lonScale = latScale * cos(Math.toRadians(gps.latitude))
        if (kotlin.math.abs(lonScale) < 0.001) return null

        var bestDistanceSquared = Double.MAX_VALUE
        var bestHeadingDifference = Double.MAX_VALUE
        var bestMatch: Match? = null
        var cumulativeDistance = 0.0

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
            val segmentLength = sqrt(lengthSquared)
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
                    distanceMeters = sqrt(distanceSquared),
                    routeProgressMeters = cumulativeDistance + segmentLength * t
                )
            }
            cumulativeDistance += segmentLength
        }

        val candidate = bestMatch?.takeIf { it.distanceMeters <= SNAP_RADIUS_METERS } ?: return null
        val previous = lastAcceptedMatch
        // Never allow GPS noise to move the marker backwards along the route.
        if (previous != null && candidate.routeProgressMeters < previous.routeProgressMeters) {
            return previous
        }
        lastAcceptedMatch = candidate
        return candidate
    }

    /**
     * Animates at display refresh rate from the currently visible marker to
     * the next accepted route point. Low speed freezes both position and heading.
     */
    fun animateTo(
        target: LatLng,
        bearing: Double,
        speedKmh: Double,
        onFrame: (LatLng, Double) -> Unit
    ) {
        if (speedKmh < STOP_SPEED_KMH && displayedPosition != null) return

        markerAnimator?.cancel()
        val from = displayedPosition ?: target
        val startBearing = displayedBearing
        val delta = ((bearing - startBearing + 540.0) % 360.0) - 180.0

        if (displayedPosition == null) {
            displayedPosition = target
            displayedBearing = bearing
            onFrame(target, bearing)
            return
        }

        markerAnimator = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = ANIMATION_DURATION_MS
            interpolator = LinearInterpolator()
            addUpdateListener { animator ->
                val t = animator.animatedValue as Float
                val position = LatLng(
                    from.latitude + (target.latitude - from.latitude) * t,
                    from.longitude + (target.longitude - from.longitude) * t
                )
                val angle = (startBearing + delta * t + 360.0) % 360.0
                displayedPosition = position
                displayedBearing = angle
                onFrame(position, angle)
            }
            start()
        }
    }

    /** Seeds the visible marker when navigation starts or GPS is used outside navigation. */
    fun seed(position: LatLng, bearing: Double?) {
        markerAnimator?.cancel()
        displayedPosition = position
        if (bearing != null) displayedBearing = bearing
    }

    /** Seed the magnet with a verified projection onto the active route. */
    fun seedRouteMatch(match: Match) {
        markerAnimator?.cancel()
        markerAnimator = null
        lastAcceptedMatch = match
        displayedPosition = match.position
        displayedBearing = match.bearing
    }

    /** Last accepted route projection; used during short GPS dropouts. */
    fun currentMatch(): Match? = lastAcceptedMatch

    /** Call only when a new route/navigation session replaces the previous route. */
    fun reset(position: LatLng? = null, bearing: Double? = null) {
        markerAnimator?.cancel()
        markerAnimator = null
        lastAcceptedMatch = null
        displayedPosition = position
        if (bearing != null) displayedBearing = bearing
    }

    fun cancelAnimation() {
        markerAnimator?.cancel()
        markerAnimator = null
    }

    private fun angularDifference(a: Double, b: Double): Double =
        kotlin.math.abs(((a - b + 540.0) % 360.0) - 180.0)
}
