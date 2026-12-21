package kz.bake.navigator

import android.content.Context
import android.net.Uri
import android.os.ParcelFileDescriptor
import java.io.File
import java.io.FileInputStream
import java.io.BufferedInputStream
import java.util.zip.ZipInputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.channels.FileChannel
import java.util.PriorityQueue
import kotlin.math.*

/**
 * Memory-mapped reader for BAKEIDX1. The 505 MB Kazakhstan graph stays on disk;
 * only the active route search is held in ordinary memory.
 */
class CompactGraphRouter(private val context: Context) : AutoCloseable {
    data class Route(
        val coordinates: List<Pair<Double, Double>>,
        val distanceMeters: Long,
        val durationSeconds: Long,
        val roadNames: List<String>,
        val edgeIndices: List<Int>,
        val segmentSpeedsKmh: List<Int>
    )
    private data class Candidate(val index: Int, val distance: Double)
    private data class QueueItem(val node: Int, val cost: Long, val estimate: Long)
    private var channel: FileChannel? = null
    private var mapped: ByteBuffer? = null
    private var nodeCount = 0
    private var edgeCount = 0
    private var nameCount = 0
    private var spatialCount = 0
    private var nodesOffset = 40L
    private var edgesOffset = 0L
    private var spatialOffset = 0L
    private var names: List<String> = emptyList()

    @Synchronized
    fun open(uri: Uri) {
        close()
        val target = File(context.filesDir, "kazakhstan.bri")
        val raw = requireNotNull(context.contentResolver.openInputStream(uri)) { "Не удалось открыть файл графа" }
        BufferedInputStream(raw).use { input ->
            input.mark(4)
            val signature = ByteArray(4)
            val read = input.read(signature)
            input.reset()
            if (read == 4 && signature[0] == 'P'.code.toByte() && signature[1] == 'K'.code.toByte()) {
                ZipInputStream(input).use { zip ->
                    var entry = zip.nextEntry
                    var found = false
                    while (entry != null) {
                        if (!entry.isDirectory && entry.name.substringAfterLast('/') == "kazakhstan.bri") {
                            target.outputStream().use { output -> zip.copyTo(output, 1024 * 1024) }
                            found = true
                            break
                        }
                        zip.closeEntry()
                        entry = zip.nextEntry
                    }
                    require(found) { "В ZIP не найден kazakhstan.bri" }
                }
            } else {
                target.outputStream().use { output -> input.copyTo(output, 1024 * 1024) }
            }
        }
        openFile(target)
    }

    @Synchronized
    fun openBundledFile(file: File) = openFile(file)

    private fun openFile(file: File) {
        require(file.isFile && file.length() in 41..Int.MAX_VALUE.toLong()) { "Неверный размер файла графа" }
        val ch = FileInputStream(file).channel
        try {
            val data = ch.map(FileChannel.MapMode.READ_ONLY, 0, ch.size()).order(ByteOrder.LITTLE_ENDIAN)
            require(String(ByteArray(8) { data.get(it) }) == "BAKEIDX1") { "Неверный формат графа BAKE" }
            require(data.getInt(8) == 1) { "Версия графа не поддерживается" }
            nodeCount = data.getLong(12).toInt()
            edgeCount = data.getLong(20).toInt()
            nameCount = data.getInt(28)
            spatialCount = data.getLong(32).toInt()
            require(nodeCount > 0 && edgeCount > 0 && nameCount > 0 && spatialCount == nodeCount) { "Повреждённый заголовок графа" }
            edgesOffset = nodesOffset + nodeCount.toLong() * 40L
            var cursor = edgesOffset + edgeCount.toLong() * 16L
            val parsedNames = ArrayList<String>(nameCount)
            repeat(nameCount) {
                require(cursor + 2 <= ch.size()) { "Повреждённый список названий дорог" }
                val length = data.getShort(cursor.toInt()).toInt() and 0xffff
                cursor += 2
                require(cursor + length <= ch.size()) { "Повреждённое название дороги" }
                val bytes = ByteArray(length)
                val view = data.duplicate()
                view.position(cursor.toInt())
                view.get(bytes)
                parsedNames.add(String(bytes, Charsets.UTF_8))
                cursor += length
            }
            spatialOffset = cursor
            require(spatialOffset + spatialCount.toLong() * 16L <= ch.size()) { "Неполный индекс координат" }
            names = parsedNames
            channel = ch
            mapped = data
        } catch (e: Exception) {
            ch.close()
            throw e
        }
    }

    @Synchronized
    fun isReady(): Boolean = mapped != null

    fun calculate(
        startLat: Double, startLon: Double, endLat: Double, endLon: Double,
        excludedEdgeIndex: Int? = null, endRoadName: String? = null,
        excludedEdgeIndices: Set<Int> = emptySet(),
        preferMajorRoads: Boolean = false,
        checkCancelled: () -> Unit = {}
    ): Route {
        val data = requireNotNull(mapped) { "Сначала загрузите граф Казахстана" }
        val originSnap = snapToRoad(startLat, startLon, 100.0)
        val endSnap = snapToRoad(endLat, endLon, 180.0, preferredRoadName = endRoadName)
        val start = if (originSnap != null) Candidate(originSnap.toNode, 0.0) else nearest(data, startLat, startLon)
        // Finish at the start-node of the directed edge; append its exact projected point below.
        val end = if (endSnap != null) Candidate(endSnap.fromNode, 0.0) else nearest(data, endLat, endLon)
        require(start.index != end.index || endSnap != null) { "Начало и финиш находятся слишком близко" }
        val initialDistance = originSnap?.let { (it.edgeDistance * (1.0 - it.fraction)).roundToLong().coerceAtLeast(0L) } ?: 0L

        val distances = HashMap<Int, Long>(65_536)
        val previous = HashMap<Int, Int>(65_536)
        val previousEdge = HashMap<Int, Int>(65_536)
        val queue = PriorityQueue<QueueItem>(compareBy<QueueItem> { it.estimate }.thenBy { it.cost })
        distances[start.index] = initialDistance
        queue.add(QueueItem(start.index, initialDistance, initialDistance + heuristic(data, start.index, end.index)))
        var reached = false
        var visited = 0
        while (queue.isNotEmpty()) {
            if ((visited and 1023) == 0) checkCancelled()
            val current = queue.poll()
            if (distances[current.node] != current.cost) continue
            if (current.node == end.index) { reached = true; break }
            if (++visited > 2_000_000) error("Поиск маршрута превысил безопасный лимит")
            val nodeBase = nodesOffset.toInt() + current.node * 40
            val first = data.getLong(nodeBase + 24).toInt()
            val count = data.getInt(nodeBase + 32)
            for (j in 0 until count) {
                val edgeIndex = first + j
                if (edgeIndex == excludedEdgeIndex || edgeIndex in excludedEdgeIndices) continue
                val edgeBase = edgesOffset.toInt() + edgeIndex * 16
                val next = data.getInt(edgeBase)
                val distance = data.getInt(edgeBase + 4).toLong() and 0xffffffffL
                val speed = normalizeSpeedKmh(data.getShort(edgeBase + 8).toInt() and 0xffff)
                if (speed == 0) continue
                val roadClassPenalty = when {
                    !preferMajorRoads -> 1.0
                    speed <= 20 -> 3.5
                    speed <= 40 -> 1.8
                    else -> 1.0
                }
                val nextCost = current.cost + (distance * roadClassPenalty).roundToLong()
                if (nextCost < (distances[next] ?: Long.MAX_VALUE)) {
                    distances[next] = nextCost
                    previous[next] = current.node
                    previousEdge[next] = edgeIndex
                    queue.add(QueueItem(next, nextCost, nextCost + heuristic(data, next, end.index)))
                }
            }
        }
        check(reached) { "Маршрут по локальному графу не найден" }
        val routeNodes = ArrayList<Int>()
        val routeEdges = ArrayList<Int>()
        var cursor = end.index
        routeNodes.add(cursor)
        while (cursor != start.index) {
            routeEdges.add(previousEdge[cursor] ?: error("Ошибка восстановления маршрута"))
            cursor = previous[cursor] ?: error("Неполный маршрут")
            routeNodes.add(cursor)
        }
        routeNodes.reverse()
        routeEdges.reverse()
        if (originSnap != null) routeEdges.add(0, originSnap.edgeIndex)
        if (endSnap != null) routeEdges.add(endSnap.edgeIndex)
        val coordinates = ArrayList<Pair<Double, Double>>(routeNodes.size + (if (originSnap != null) 1 else 0) + (if (endSnap != null) 1 else 0))
        if (originSnap != null) coordinates.add(originSnap.latitude to originSnap.longitude)
        for (index in routeNodes) {
            val base = nodesOffset.toInt() + index * 40
            coordinates.add(data.getDouble(base + 8) to data.getDouble(base + 16))
        }
        if (endSnap != null) coordinates.add(endSnap.latitude to endSnap.longitude)
        var duration = 0L
        val roadNames = ArrayList<String>()
        for ((edgePosition, edgeIndex) in routeEdges.withIndex()) {
            val base = edgesOffset.toInt() + edgeIndex * 16
            val fullDistance = data.getInt(base + 4).toLong() and 0xffffffffL
            val speed = normalizeSpeedKmh(data.getShort(base + 8).toInt() and 0xffff).coerceAtLeast(1)
            val segmentDistance = when {
                endSnap != null && edgePosition == routeEdges.lastIndex -> (fullDistance * endSnap.fraction).roundToLong()
                originSnap != null && edgePosition == 0 -> (fullDistance * (1.0 - originSnap.fraction)).roundToLong()
                else -> fullDistance
            }
            duration += ceil(segmentDistance * 3.6 / speed).toLong()
            val nameIndex = data.getInt(base + 10)
            val roadName = names.getOrNull(nameIndex).orEmpty()
            if (roadName.isNotBlank() && roadNames.lastOrNull() != roadName) roadNames.add(roadName)
        }
        val fullPathEdges = routeEdges.drop(if (originSnap != null) 1 else 0).let { if (endSnap != null) it.dropLast(1) else it }
        val routedDistance = fullPathEdges.sumOf { edgeIndex ->
            data.getInt(edgesOffset.toInt() + edgeIndex * 16 + 4).toLong() and 0xffffffffL
        } + initialDistance + (endSnap?.let { (it.edgeDistance * it.fraction).roundToLong() } ?: 0L)
        val segmentSpeedsKmh = routeEdges.map { edgeIndex ->
            val edgeBase = edgesOffset.toInt() + edgeIndex * 16
            normalizeSpeedKmh(data.getShort(edgeBase + 8).toInt() and 0xffff)
        }
        return Route(coordinates, routedDistance, duration, roadNames, routeEdges, segmentSpeedsKmh)
    }

    /** Build two distinct detours while discouraging low-speed residential/service links. */
    fun calculateAlternatives(startLat: Double, startLon: Double, endLat: Double, endLon: Double, endRoadName: String? = null, checkCancelled: () -> Unit = {}): List<Route> {
        checkCancelled()
        val primary = calculate(startLat, startLon, endLat, endLon, endRoadName = endRoadName, checkCancelled = checkCancelled)
        val edges = primary.edgeIndices
        if (edges.size < 4) return listOf(primary)
        val candidates = ArrayList<Route>()
        val centers = listOf(edges.size / 4, edges.size / 2, (edges.size * 3) / 4, edges.size / 3, (edges.size * 2) / 3)
        for (center in centers) {
            checkCancelled()
            for (halfWidth in listOf(2, 4, 7, 10, 14)) {
                checkCancelled()
                val from = (center - halfWidth).coerceAtLeast(1)
                val to = (center + halfWidth).coerceAtMost(edges.lastIndex - 1)
                val blocked = edges.subList(from, to + 1).toSet()
                if (blocked.isEmpty()) continue
                try {
                    val candidate = calculate(
                        startLat, startLon, endLat, endLon,
                        endRoadName = endRoadName,
                        excludedEdgeIndices = blocked,
                        preferMajorRoads = true,
                        checkCancelled = checkCancelled
                    )
                    val candidateSet = candidate.edgeIndices.toSet()
                    val overlapsExisting = candidates.any { existing ->
                        val shared = existing.edgeIndices.count { it in candidateSet }
                        shared.toDouble() / candidate.edgeIndices.size.coerceAtLeast(1) > 0.82
                    }
                    if (candidate.edgeIndices != primary.edgeIndices &&
                        candidates.none { it.edgeIndices == candidate.edgeIndices } &&
                        !overlapsExisting &&
                        candidate.distanceMeters <= (primary.distanceMeters * 2.5).toLong()
                    ) {
                        candidates.add(candidate)
                        break
                    }
                } catch (_: Exception) {
                    // Try a wider blocked section or another point on the primary route.
                }
            }
            if (candidates.size >= 2) break
        }
        return listOf(primary) + candidates.sortedBy { it.distanceMeters }.take(2)
    }

    private fun normalizeSpeedKmh(speedKmh: Int): Int =
        if (speedKmh == 50 || speedKmh == 80) 60 else speedKmh

    data class RoadSnap(val latitude: Double, val longitude: Double, val bearing: Double, val distanceMeters: Double, val fromNode: Int, val toNode: Int, val fraction: Double, val edgeIndex: Int, val edgeDistance: Long, val speedKmh: Int, val nameIndex: Int)

    /** Match a live GPS fix to the closest directed road segment in the local graph. */
    @Synchronized
    fun snapToRoad(
        latitude: Double,
        longitude: Double,
        maxDistanceMeters: Double = 60.0,
        bearing: Float? = null,
        currentSpeedKmh: Float = 0f,
        preferredRoadName: String? = null
    ): RoadSnap? {
        val data = mapped ?: return null
        if (!latitude.isFinite() || !longitude.isFinite() || latitude !in -90.0..90.0 || longitude !in -180.0..180.0) return null
        val y = floor((latitude + 90.0) * 100.0).toInt().coerceIn(0, 18_000)
        val x = floor((longitude + 180.0) * 100.0).toInt().coerceIn(0, 36_000)
        val cosLat = cos(Math.toRadians(latitude)).coerceAtLeast(0.01)
        var best: RoadSnap? = null
        var bestDistance = maxDistanceMeters
        // One cell in each direction is enough: each cell is approximately 1.1 km.
        for (dy in -1..1) for (dx in -1..1) {
            val cy = y + dy
            val cx = x + dx
            if (cy !in 0..18_000 || cx !in 0..36_000) continue
            val key = cy.toLong() * 36_001L + cx
            var lo = 0
            var hi = spatialCount
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                if (data.getLong(spatialOffset.toInt() + mid * 16) < key) lo = mid + 1 else hi = mid
            }
            var i = lo
            while (i < spatialCount) {
                val spatialBase = spatialOffset.toInt() + i * 16
                if (data.getLong(spatialBase) != key) break
                val node = data.getInt(spatialBase + 8)
                val nodeBase = nodesOffset.toInt() + node * 40
                val aLat = data.getDouble(nodeBase + 8)
                val aLon = data.getDouble(nodeBase + 16)
                val first = data.getLong(nodeBase + 24).toInt()
                val count = data.getInt(nodeBase + 32)
                for (j in 0 until count) {
                    val edgeBase = edgesOffset.toInt() + (first + j) * 16
                    val target = data.getInt(edgeBase)
                    val speed = normalizeSpeedKmh(data.getShort(edgeBase + 8).toInt() and 0xffff)
                    if (speed == 0 || target !in 0 until nodeCount) continue
                    val targetBase = nodesOffset.toInt() + target * 40
                    val bLat = data.getDouble(targetBase + 8)
                    val bLon = data.getDouble(targetBase + 16)
                    val ax = Math.toRadians(aLon - longitude) * 6_371_000.0 * cosLat
                    val ay = Math.toRadians(aLat - latitude) * 6_371_000.0
                    val bx = Math.toRadians(bLon - longitude) * 6_371_000.0 * cosLat
                    val by = Math.toRadians(bLat - latitude) * 6_371_000.0
                    val vx = bx - ax
                    val vy = by - ay
                    val length2 = vx * vx + vy * vy
                    val t = if (length2 <= 0.0001) 0.0 else (-(ax * vx + ay * vy) / length2).coerceIn(0.0, 1.0)
                    val px = ax + t * vx
                    val py = ay + t * vy
                    val distance = hypot(px, py)
                    val segmentBearing = (Math.toDegrees(atan2(vx, vy)) + 360.0) % 360.0
                    val useDirection = currentSpeedKmh >= 28f && bearing != null && bearing.isFinite()
                    val directionDifference = if (useDirection) {
                        val delta = kotlin.math.abs((bearing!!.toDouble() - segmentBearing + 540.0) % 360.0 - 180.0)
                        minOf(delta, kotlin.math.abs(180.0 - delta))
                    } else 0.0
                    // At road speed, reject perpendicular/side-road candidates; allow both
                    // directed edges that follow the vehicle's heading.
                    if (useDirection && directionDifference > 65.0) continue
                    val directionPenalty = if (useDirection) directionDifference * 0.35 else 0.0
                    val roadName = names.getOrNull(data.getInt(edgeBase + 10)).orEmpty()
                    val wantedName = preferredRoadName?.trim()?.takeIf { it.isNotEmpty() }
                    val namePenalty = if (wantedName == null || roadName.contains(wantedName, ignoreCase = true) || wantedName.contains(roadName, ignoreCase = true)) 0.0 else 25.0
                    val rankedDistance = distance + directionPenalty + namePenalty
                    if (rankedDistance < bestDistance) {
                        val snapLat = latitude + Math.toDegrees(py / 6_371_000.0)
                        val snapLon = longitude + Math.toDegrees(px / (6_371_000.0 * cosLat))
                        val bearing = (Math.toDegrees(atan2(vx, vy)) + 360.0) % 360.0
                        bestDistance = rankedDistance
                        best = RoadSnap(snapLat, snapLon, segmentBearing, distance, node, target, t, first + j, data.getInt(edgeBase + 4).toLong() and 0xffffffffL, speed, data.getInt(edgeBase + 10))
                    }
                }
                i++
            }
        }
        return best
    }

    @Synchronized
    fun roadNameForEdge(edgeIndex: Int): String {
        val data = mapped ?: return ""
        if (edgeIndex !in 0 until edgeCount) return ""
        val nameIndex = data.getInt(edgesOffset.toInt() + edgeIndex * 16 + 10)
        return names.getOrNull(nameIndex).orEmpty()
    }

    @Synchronized
    fun roadNameAt(latitude: Double, longitude: Double): String {
        val match = snapToRoad(latitude, longitude, maxDistanceMeters = 120.0) ?: return ""
        return names.getOrNull(match.nameIndex).orEmpty()
    }

    private fun nearest(data: ByteBuffer, latitude: Double, longitude: Double): Candidate {
        require(latitude.isFinite() && longitude.isFinite() && latitude in -90.0..90.0 && longitude in -180.0..180.0) { "Неверные координаты" }
        val y = floor((latitude + 90.0) * 100.0).toInt().coerceIn(0, 18_000)
        val x = floor((longitude + 180.0) * 100.0).toInt().coerceIn(0, 36_000)
        var best = Candidate(-1, Double.MAX_VALUE)
        // Search a 25 × 25 cell window (about 25 km north/south).
        for (dy in -12..12) for (dx in -12..12) {
            val cy = y + dy
            val cx = x + dx
            if (cy !in 0..18_000 || cx !in 0..36_000) continue
            val key = cy.toLong() * 36_001L + cx
            var lo = 0
            var hi = spatialCount
            while (lo < hi) {
                val mid = (lo + hi) ushr 1
                val value = data.getLong(spatialOffset.toInt() + mid * 16)
                if (value < key) lo = mid + 1 else hi = mid
            }
            var i = lo
            while (i < spatialCount) {
                val base = spatialOffset.toInt() + i * 16
                if (data.getLong(base) != key) break
                val index = data.getInt(base + 8)
                val nodeBase = nodesOffset.toInt() + index * 40
                val lat = data.getDouble(nodeBase + 8)
                val lon = data.getDouble(nodeBase + 16)
                val d = haversine(latitude, longitude, lat, lon)
                if (d < best.distance) best = Candidate(index, d)
                i++
            }
        }
        check(best.index >= 0 && best.distance <= 25_000.0) { "Рядом с точкой не найдена дорога в графе" }
        return best
    }

    private fun heuristic(data: ByteBuffer, a: Int, b: Int): Long {
        val aa = nodesOffset.toInt() + a * 40
        val bb = nodesOffset.toInt() + b * 40
        return haversine(data.getDouble(aa + 8), data.getDouble(aa + 16), data.getDouble(bb + 8), data.getDouble(bb + 16)).toLong()
    }

    private fun haversine(aLat: Double, aLon: Double, bLat: Double, bLon: Double): Double {
        val p1 = Math.toRadians(aLat)
        val p2 = Math.toRadians(bLat)
        val dp = p2 - p1
        val dl = Math.toRadians(bLon - aLon)
        val a = sin(dp / 2).pow(2) + cos(p1) * cos(p2) * sin(dl / 2).pow(2)
        return 6_371_000.0 * 2.0 * asin(sqrt(a.coerceIn(0.0, 1.0)))
    }

    @Synchronized
    override fun close() {
        mapped = null
        channel?.close()
        channel = null
        names = emptyList()
        nodeCount = 0
        edgeCount = 0
        nameCount = 0
        spatialCount = 0
    }
}
