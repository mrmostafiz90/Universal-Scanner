package com.example.scanner

import android.graphics.Bitmap
import com.example.data.model.CropQuad
import com.example.data.model.NormalizedPoint
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.atan2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class EdgeDetectionResult(
    val quad: CropQuad,
    val confidence: Float,
    val isDocumentDetected: Boolean
)

/**
 * Pure-Kotlin document boundary detector:
 * 1. 3x3 smoothing suppresses sensor noise and fine paper texture.
 * 2. Primary strategy: Adaptive Otsu segmentation using border 20th-percentile desk reference
 *    (works even when close-up documents touch 1-2 frame borders) + largest 4-connected bright
 *    component + trimmed least-squares line fitting on all 4 sides.
 * 3. Secondary strategy: Directional Sobel gradients (|Gy| for top/bottom, |Gx| for left/right)
 *    with strongest-edge peak selection along inward scan rays (avoids wood grain/table texture).
 * 4. Strict geometric validation (clockwise ordering, convexity, interior angles, overshoot guard,
 *    area bounds).
 */
object DocumentEdgeDetector {

    fun detectFromBitmap(bitmap: Bitmap, targetWidth: Int = 240): EdgeDetectionResult {
        val targetW = targetWidth.coerceIn(100, 360)
        val scale = targetW.toFloat() / bitmap.width.coerceAtLeast(1)
        val targetH = (bitmap.height * scale).toInt().coerceIn(60, 480)
        val small = Bitmap.createScaledBitmap(bitmap, targetW, targetH, true)
        val pixels = IntArray(targetW * targetH)
        small.getPixels(pixels, 0, targetW, 0, 0, targetW, targetH)
        if (small !== bitmap) small.recycle()

        val lum = IntArray(targetW * targetH)
        for (i in pixels.indices) {
            val c = pixels[i]
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            lum[i] = (r * 77 + g * 150 + b * 29) shr 8
        }
        return detectFromLuminance(lum, targetW, targetH)
    }

    fun detectFromLuminance(lum: IntArray, width: Int, height: Int): EdgeDetectionResult {
        if (width < 32 || height < 32 || lum.size < width * height) {
            return EdgeDetectionResult(CropQuad(), 0f, false)
        }

        val smoothed = boxBlur3x3(lum, width, height)

        val regionResult = detectByBrightRegion(smoothed, width, height)
        if (regionResult != null && regionResult.isDocumentDetected && regionResult.confidence >= 0.65f) {
            return regionResult
        }

        val edgeResult = detectByDirectionalSobel(smoothed, width, height)

        return when {
            regionResult != null && regionResult.isDocumentDetected &&
                edgeResult != null && edgeResult.isDocumentDetected -> {
                if (regionResult.confidence >= edgeResult.confidence) regionResult else edgeResult
            }
            regionResult != null && regionResult.isDocumentDetected -> regionResult
            edgeResult != null && edgeResult.isDocumentDetected -> edgeResult
            else -> EdgeDetectionResult(CropQuad(), 0f, false)
        }
    }

    private fun detectByBrightRegion(lum: IntArray, width: Int, height: Int): EdgeDetectionResult? {
        val total = width * height
        val hist = IntArray(256)
        for (v in lum) hist[v.coerceIn(0, 255)]++

        val otsu = computeOtsuThreshold(hist, total)

        // Use 20th-percentile of border pixels as desk reference so documents touching 1-2 borders
        // don't push the threshold up into paper tones.
        val borderSamples = ArrayList<Int>(width * 2 + height * 2)
        for (x in 0 until width step 2) {
            borderSamples.add(lum[x])
            borderSamples.add(lum[(height - 1) * width + x])
        }
        for (y in 0 until height step 2) {
            borderSamples.add(lum[y * width])
            borderSamples.add(lum[y * width + (width - 1)])
        }
        borderSamples.sort()
        val deskRef = borderSamples[(borderSamples.size * 0.20f).toInt().coerceIn(0, borderSamples.lastIndex)]
        val paperRef = borderSamples[(borderSamples.size * 0.90f).toInt().coerceIn(0, borderSamples.lastIndex)]

        // Compute global 85th percentile to confirm bright paper exists
        var acc = 0
        var p85 = 200
        val target85 = (total * 0.85f).toInt()
        for (i in 0..255) {
            acc += hist[i]
            if (acc >= target85) { p85 = i; break }
        }
        val separation = p85 - deskRef
        if (separation < 22) return null

        val thresh = max(otsu, deskRef + (separation * 0.38f).toInt()).coerceIn(55, 232)
        // If border itself is almost entirely paper (very tight full-frame shot), let Sobel check
        if (paperRef - deskRef < 12 && deskRef > 175) return null

        val mask = BooleanArray(total)
        var brightCount = 0
        for (i in 0 until total) {
            if (lum[i] >= thresh) {
                mask[i] = true
                brightCount++
            }
        }

        val brightRatio = brightCount.toFloat() / total
        if (brightRatio !in 0.14f..0.94f) return null

        // Largest 4-connected bright component rejects glare spots, cables, and tiny scraps
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var bestSize = 0
        var bestComp: IntArray? = null

        for (y in 1 until height - 1) {
            for (x in 1 until width - 1) {
                val start = y * width + x
                if (!mask[start] || visited[start]) continue
                var head = 0
                var tail = 0
                queue[tail++] = start
                visited[start] = true
                while (head < tail) {
                    val idx = queue[head++]
                    val cx = idx % width
                    val cy = idx / width
                    if (cx > 0) {
                        val n = idx - 1
                        if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
                    }
                    if (cx < width - 1) {
                        val n = idx + 1
                        if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
                    }
                    if (cy > 0) {
                        val n = idx - width
                        if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
                    }
                    if (cy < height - 1) {
                        val n = idx + width
                        if (mask[n] && !visited[n]) { visited[n] = true; queue[tail++] = n }
                    }
                }
                if (tail > bestSize) {
                    bestSize = tail
                    bestComp = queue.copyOf(tail)
                }
            }
        }

        val comp = bestComp ?: return null
        val compAreaRatio = bestSize.toFloat() / total
        if (compAreaRatio !in 0.14f..0.94f) return null

        val compMask = BooleanArray(total)
        var minY = height
        var maxY = 0
        var minX = width
        var maxX = 0
        for (idx in comp) {
            compMask[idx] = true
            val x = idx % width
            val y = idx / width
            if (x < minX) minX = x
            if (x > maxX) maxX = x
            if (y < minY) minY = y
            if (y > maxY) maxY = y
        }

        val topPts = ArrayList<Pair<Float, Float>>()
        val botPts = ArrayList<Pair<Float, Float>>()
        val leftPts = ArrayList<Pair<Float, Float>>()
        val rightPts = ArrayList<Pair<Float, Float>>()

        val spanX = (maxX - minX).coerceAtLeast(1)
        val spanY = (maxY - minY).coerceAtLeast(1)
        val xLo = minX + (spanX * 0.14f).toInt()
        val xHi = maxX - (spanX * 0.14f).toInt()
        for (x in xLo..xHi step 2) {
            var yTop = -1
            for (y in minY..maxY) {
                if (compMask[y * width + x]) { yTop = y; break }
            }
            var yBot = -1
            for (y in maxY downTo minY) {
                if (compMask[y * width + x]) { yBot = y; break }
            }
            if (yTop >= 0) topPts.add(x.toFloat() to yTop.toFloat())
            if (yBot >= 0) botPts.add(x.toFloat() to yBot.toFloat())
        }

        val yLo = minY + (spanY * 0.14f).toInt()
        val yHi = maxY - (spanY * 0.14f).toInt()
        for (y in yLo..yHi step 2) {
            var xLeft = -1
            for (x in minX..maxX) {
                if (compMask[y * width + x]) { xLeft = x; break }
            }
            var xRight = -1
            for (x in maxX downTo minX) {
                if (compMask[y * width + x]) { xRight = x; break }
            }
            if (xLeft >= 0) leftPts.add(xLeft.toFloat() to y.toFloat())
            if (xRight >= 0) rightPts.add(xRight.toFloat() to y.toFloat())
        }

        if (topPts.size < 6 || botPts.size < 6 || leftPts.size < 6 || rightPts.size < 6) {
            return null
        }

        val topLine = fitRobustHorizontalLine(topPts, height.toFloat()) ?: return null
        val botLine = fitRobustHorizontalLine(botPts, height.toFloat()) ?: return null
        val leftLine = fitRobustVerticalLine(leftPts, width.toFloat()) ?: return null
        val rightLine = fitRobustVerticalLine(rightPts, width.toFloat()) ?: return null

        val rawQuad = buildValidatedQuad(topLine, botLine, leftLine, rightLine, width.toFloat(), height.toFloat())
            ?: return null

        val area = computeQuadArea(rawQuad)
        val rectangularity = (compAreaRatio / area.coerceAtLeast(0.01f)).coerceIn(0f, 1.25f)
        if (rectangularity < 0.68f) return null

        val avgInlier = (topLine.inlierRatio + botLine.inlierRatio + leftLine.inlierRatio + rightLine.inlierRatio) / 4f
        val contrastScore = min(1f, separation / 85f)
        val confidence = (min(1f, rectangularity) * 0.50f + avgInlier * 0.25f + contrastScore * 0.25f)
            .coerceIn(0f, 1f)

        return EdgeDetectionResult(
            quad = rawQuad,
            confidence = confidence,
            isDocumentDetected = confidence >= 0.50f
        )
    }

    /**
     * Uses directional Sobel gradients (|Gy| for top/bottom sides, |Gx| for left/right sides)
     * and picks the strongest edge peak along each scan ray rather than stopping at the first
     * texture line. Handles colored IDs, passports, certificates, and light-on-light pages.
     */
    private fun detectByDirectionalSobel(lum: IntArray, width: Int, height: Int): EdgeDetectionResult? {
        val gradX = IntArray(width * height)
        val gradY = IntArray(width * height)
        var sumGx = 0L
        var sumGy = 0L
        var count = 0

        for (y in 2 until height - 2) {
            val rOff = y * width
            for (x in 2 until width - 2) {
                val gx = abs(
                    -lum[rOff - width + x - 1] + lum[rOff - width + x + 1] -
                        2 * lum[rOff + x - 1] + 2 * lum[rOff + x + 1] -
                        lum[rOff + width + x - 1] + lum[rOff + width + x + 1]
                ) shr 2
                val gy = abs(
                    -lum[rOff - width + x - 1] - 2 * lum[rOff - width + x] - lum[rOff - width + x + 1] +
                        lum[rOff + width + x - 1] + 2 * lum[rOff + width + x] + lum[rOff + width + x + 1]
                ) shr 2
                gradX[rOff + x] = gx
                gradY[rOff + x] = gy
                sumGx += gx
                sumGy += gy
                count++
            }
        }
        if (count == 0) return null
        val threshX = max(12, ((sumGx / count) * 2.5f).toInt())
        val threshY = max(12, ((sumGy / count) * 2.5f).toInt())

        val topPts = ArrayList<Pair<Float, Float>>()
        val botPts = ArrayList<Pair<Float, Float>>()
        val leftPts = ArrayList<Pair<Float, Float>>()
        val rightPts = ArrayList<Pair<Float, Float>>()

        val marginX = 2
        val marginY = 2
        val maxScanX = (width * 0.42f).toInt()
        val maxScanY = (height * 0.42f).toInt()

        for (x in (width * 0.16f).toInt()..(width * 0.84f).toInt() step 4) {
            // Top: strongest |Gy| peak in outer 42% (mild bias against deep interior text lines)
            var bestTopY = -1
            var bestTopScore = 0f
            for (y in marginY..maxScanY) {
                val g = gradY[y * width + x]
                if (g >= threshY) {
                    val outerWeight = 1f - 0.35f * (y.toFloat() / maxScanY.coerceAtLeast(1))
                    val score = g * outerWeight
                    if (score > bestTopScore) {
                        bestTopScore = score
                        bestTopY = y
                    }
                }
            }
            if (bestTopY >= 0) topPts.add(x.toFloat() to bestTopY.toFloat())

            // Bottom: strongest |Gy| peak in lower 42%
            var bestBotY = -1
            var bestBotScore = 0f
            for (y in height - 1 - marginY downTo height - maxScanY) {
                val g = gradY[y * width + x]
                if (g >= threshY) {
                    val dist = (height - 1 - y).toFloat()
                    val outerWeight = 1f - 0.35f * (dist / maxScanY.coerceAtLeast(1))
                    val score = g * outerWeight
                    if (score > bestBotScore) {
                        bestBotScore = score
                        bestBotY = y
                    }
                }
            }
            if (bestBotY >= 0) botPts.add(x.toFloat() to bestBotY.toFloat())
        }

        for (y in (height * 0.16f).toInt()..(height * 0.84f).toInt() step 4) {
            var bestLeftX = -1
            var bestLeftScore = 0f
            for (x in marginX..maxScanX) {
                val g = gradX[y * width + x]
                if (g >= threshX) {
                    val outerWeight = 1f - 0.35f * (x.toFloat() / maxScanX.coerceAtLeast(1))
                    val score = g * outerWeight
                    if (score > bestLeftScore) {
                        bestLeftScore = score
                        bestLeftX = x
                    }
                }
            }
            if (bestLeftX >= 0) leftPts.add(bestLeftX.toFloat() to y.toFloat())

            var bestRightX = -1
            var bestRightScore = 0f
            for (x in width - 1 - marginX downTo width - maxScanX) {
                val g = gradX[y * width + x]
                if (g >= threshX) {
                    val dist = (width - 1 - x).toFloat()
                    val outerWeight = 1f - 0.35f * (dist / maxScanX.coerceAtLeast(1))
                    val score = g * outerWeight
                    if (score > bestRightScore) {
                        bestRightScore = score
                        bestRightX = x
                    }
                }
            }
            if (bestRightX >= 0) rightPts.add(bestRightX.toFloat() to y.toFloat())
        }

        if (topPts.size < 6 || botPts.size < 6 || leftPts.size < 6 || rightPts.size < 6) {
            return null
        }

        val topLine = fitRobustHorizontalLine(topPts, height.toFloat()) ?: return null
        val botLine = fitRobustHorizontalLine(botPts, height.toFloat()) ?: return null
        val leftLine = fitRobustVerticalLine(leftPts, width.toFloat()) ?: return null
        val rightLine = fitRobustVerticalLine(rightPts, width.toFloat()) ?: return null

        val ordered = buildValidatedQuad(topLine, botLine, leftLine, rightLine, width.toFloat(), height.toFloat())
            ?: return null

        val area = computeQuadArea(ordered)
        val avgInlier = (topLine.inlierRatio + botLine.inlierRatio + leftLine.inlierRatio + rightLine.inlierRatio) / 4f
        val conf = min(0.86f, avgInlier * 0.90f)
        val valid = conf >= 0.52f && area in 0.16f..0.95f && avgInlier >= 0.55f
        return EdgeDetectionResult(ordered, conf, valid)
    }

    private fun buildValidatedQuad(
        topLine: FittedLine,
        botLine: FittedLine,
        leftLine: FittedLine,
        rightLine: FittedLine,
        width: Float,
        height: Float
    ): CropQuad? {
        val tlPx = intersectHV(topLine, leftLine) ?: return null
        val trPx = intersectHV(topLine, rightLine) ?: return null
        val brPx = intersectHV(botLine, rightLine) ?: return null
        val blPx = intersectHV(botLine, leftLine) ?: return null

        val corners = listOf(
            tlPx.first / width to tlPx.second / height,
            trPx.first / width to trPx.second / height,
            brPx.first / width to brPx.second / height,
            blPx.first / width to blPx.second / height
        )
        // Reject wild extrapolations where fitted lines don't actually meet near frame bounds
        if (corners.any { (x, y) -> x < -0.09f || x > 1.09f || y < -0.09f || y > 1.09f }) {
            return null
        }

        val rawQuad = CropQuad(
            topLeft = NormalizedPoint(corners[0].first.coerceIn(0.005f, 0.995f), corners[0].second.coerceIn(0.005f, 0.995f)),
            topRight = NormalizedPoint(corners[1].first.coerceIn(0.005f, 0.995f), corners[1].second.coerceIn(0.005f, 0.995f)),
            bottomRight = NormalizedPoint(corners[2].first.coerceIn(0.005f, 0.995f), corners[2].second.coerceIn(0.005f, 0.995f)),
            bottomLeft = NormalizedPoint(corners[3].first.coerceIn(0.005f, 0.995f), corners[3].second.coerceIn(0.005f, 0.995f))
        )

        val ordered = orderQuadClockwise(rawQuad)
        return if (isValidDocumentQuad(ordered)) ordered else null
    }

    private data class FittedLine(val slope: Float, val intercept: Float, val inlierRatio: Float)

    /** Fits y = slope * x + intercept with proportional coarse & refined outlier rejection. */
    private fun fitRobustHorizontalLine(pts: List<Pair<Float, Float>>, dimH: Float): FittedLine? {
        if (pts.size < 4) return null
        val coarseTol = max(14f, dimH * 0.16f)
        val refineTol = max(3.5f, dimH * 0.028f)
        val medianY = pts.map { it.second }.sorted()[pts.size / 2]
        val coarse = pts.filter { abs(it.second - medianY) <= coarseTol }
        if (coarse.size < 4) return null
        val init = ols(coarse.map { it.first }, coarse.map { it.second }) ?: return null
        val inliers = pts.filter { abs(it.second - (init.first * it.first + init.second)) <= refineTol }
        if (inliers.size < 4) return null
        val refined = ols(inliers.map { it.first }, inliers.map { it.second }) ?: init
        return FittedLine(
            slope = refined.first.coerceIn(-0.45f, 0.45f),
            intercept = refined.second,
            inlierRatio = inliers.size.toFloat() / pts.size
        )
    }

    /** Fits x = slope * y + intercept with proportional coarse & refined outlier rejection. */
    private fun fitRobustVerticalLine(pts: List<Pair<Float, Float>>, dimW: Float): FittedLine? {
        if (pts.size < 4) return null
        val coarseTol = max(14f, dimW * 0.16f)
        val refineTol = max(3.5f, dimW * 0.028f)
        val medianX = pts.map { it.first }.sorted()[pts.size / 2]
        val coarse = pts.filter { abs(it.first - medianX) <= coarseTol }
        if (coarse.size < 4) return null
        val init = ols(coarse.map { it.second }, coarse.map { it.first }) ?: return null
        val inliers = pts.filter { abs(it.first - (init.first * it.second + init.second)) <= refineTol }
        if (inliers.size < 4) return null
        val refined = ols(inliers.map { it.second }, inliers.map { it.first }) ?: init
        return FittedLine(
            slope = refined.first.coerceIn(-0.45f, 0.45f),
            intercept = refined.second,
            inlierRatio = inliers.size.toFloat() / pts.size
        )
    }

    private fun ols(xs: List<Float>, ys: List<Float>): Pair<Float, Float>? {
        val n = xs.size
        if (n < 2) return null
        var sumX = 0.0; var sumY = 0.0; var sumXX = 0.0; var sumXY = 0.0
        for (i in 0 until n) {
            val x = xs[i].toDouble(); val y = ys[i].toDouble()
            sumX += x; sumY += y; sumXX += x * x; sumXY += x * y
        }
        val denom = n * sumXX - sumX * sumX
        if (abs(denom) < 1e-6) return null
        val m = ((n * sumXY - sumX * sumY) / denom).toFloat()
        val b = ((sumY - m * sumX) / n).toFloat()
        return m to b
    }

    /** Intersects y = mH*x + bH and x = mV*y + bV. */
    private fun intersectHV(h: FittedLine, v: FittedLine): Pair<Float, Float>? {
        val denom = 1f - h.slope * v.slope
        if (abs(denom) < 0.1f) return null
        val y = (h.slope * v.intercept + h.intercept) / denom
        val x = v.slope * y + v.intercept
        return x to y
    }

    private fun boxBlur3x3(src: IntArray, w: Int, h: Int): IntArray {
        val dst = src.copyOf()
        for (y in 1 until h - 1) {
            val rOff = y * w
            for (x in 1 until w - 1) {
                val sum = src[rOff - w + x - 1] + src[rOff - w + x] + src[rOff - w + x + 1] +
                    src[rOff + x - 1] + src[rOff + x] * 2 + src[rOff + x + 1] +
                    src[rOff + w + x - 1] + src[rOff + w + x] + src[rOff + w + x + 1]
                dst[rOff + x] = sum / 10
            }
        }
        return dst
    }

    private fun computeOtsuThreshold(hist: IntArray, total: Int): Int {
        var sum = 0.0
        for (t in 0..255) sum += t * hist[t]
        var sumB = 0.0
        var wB = 0
        var varMax = -1.0
        var threshold = 140
        for (t in 0..255) {
            wB += hist[t]
            if (wB == 0) continue
            val wF = total - wB
            if (wF == 0) break
            sumB += (t * hist[t]).toDouble()
            val mB = sumB / wB
            val mF = (sum - sumB) / wF
            val diff = mB - mF
            val varBetween = wB.toDouble() * wF.toDouble() * diff * diff
            if (varBetween > varMax) {
                varMax = varBetween
                threshold = t
            }
        }
        return threshold
    }

    fun orderQuadClockwise(q: CropQuad): CropQuad {
        val pts = listOf(q.topLeft, q.topRight, q.bottomRight, q.bottomLeft)
        val cx = pts.map { it.x }.average().toFloat()
        val cy = pts.map { it.y }.average().toFloat()
        val sorted = pts.sortedBy { atan2((it.y - cy).toDouble(), (it.x - cx).toDouble()) }
        val tlIdx = sorted.indices.minByOrNull { sorted[it].x + sorted[it].y } ?: 0
        return CropQuad(
            topLeft = sorted[tlIdx],
            topRight = sorted[(tlIdx + 1) % 4],
            bottomRight = sorted[(tlIdx + 2) % 4],
            bottomLeft = sorted[(tlIdx + 3) % 4]
        )
    }

    /** Maps a normalized quad from original-image space into a view rotated clockwise by [degrees]. */
    fun rotateQuadCw(q: CropQuad, degrees: Int): CropQuad {
        val norm = ((degrees % 360) + 360) % 360
        if (norm == 0) return q
        fun mapPt(p: NormalizedPoint): NormalizedPoint = when (norm) {
            90 -> NormalizedPoint(1f - p.y, p.x)
            180 -> NormalizedPoint(1f - p.x, 1f - p.y)
            270 -> NormalizedPoint(p.y, 1f - p.x)
            else -> p
        }
        return when (norm) {
            90 -> CropQuad(
                topLeft = mapPt(q.bottomLeft),
                topRight = mapPt(q.topLeft),
                bottomRight = mapPt(q.topRight),
                bottomLeft = mapPt(q.bottomRight)
            )
            180 -> CropQuad(
                topLeft = mapPt(q.bottomRight),
                topRight = mapPt(q.bottomLeft),
                bottomRight = mapPt(q.topLeft),
                bottomLeft = mapPt(q.topRight)
            )
            270 -> CropQuad(
                topLeft = mapPt(q.topRight),
                topRight = mapPt(q.bottomRight),
                bottomRight = mapPt(q.bottomLeft),
                bottomLeft = mapPt(q.topLeft)
            )
            else -> q
        }
    }

    /** Inverse of [rotateQuadCw]: maps a quad edited in rotated view back into original-image space. */
    fun rotateQuadCcw(q: CropQuad, degrees: Int): CropQuad = rotateQuadCw(q, -degrees)

    fun isValidDocumentQuad(q: CropQuad): Boolean {
        val area = computeQuadArea(q)
        if (area !in 0.12f..0.98f) return false
        val pts = listOf(q.topLeft, q.topRight, q.bottomRight, q.bottomLeft)
        var prevSign = 0
        for (i in 0 until 4) {
            val a = pts[i]
            val b = pts[(i + 1) % 4]
            val c = pts[(i + 2) % 4]
            val abx = b.x - a.x; val aby = b.y - a.y
            val bcx = c.x - b.x; val bcy = c.y - b.y
            val cross = abx * bcy - aby * bcx
            if (abs(cross) < 1e-4f) return false
            val sign = if (cross > 0) 1 else -1
            if (prevSign != 0 && sign != prevSign) return false
            prevSign = sign

            val bax = a.x - b.x; val bay = a.y - b.y
            val mag1 = sqrt(bax * bax + bay * bay)
            val mag2 = sqrt(bcx * bcx + bcy * bcy)
            if (mag1 < 0.08f || mag2 < 0.08f) return false
            val cosAng = ((bax * bcx + bay * bcy) / (mag1 * mag2)).coerceIn(-1f, 1f)
            val deg = Math.toDegrees(acos(cosAng.toDouble()))
            if (deg !in 42.0..138.0) return false
        }
        return true
    }

    /** Smooths live-camera quad transitions to eliminate frame-to-frame corner jitter. */
    fun smoothQuad(previous: CropQuad?, next: CropQuad, alpha: Float = 0.35f): CropQuad {
        if (previous == null) return next
        fun lerp(a: NormalizedPoint, b: NormalizedPoint): NormalizedPoint =
            NormalizedPoint(a.x + (b.x - a.x) * alpha, a.y + (b.y - a.y) * alpha)
        return CropQuad(
            topLeft = lerp(previous.topLeft, next.topLeft),
            topRight = lerp(previous.topRight, next.topRight),
            bottomRight = lerp(previous.bottomRight, next.bottomRight),
            bottomLeft = lerp(previous.bottomLeft, next.bottomLeft)
        )
    }

    fun areQuadsClose(a: CropQuad, b: CropQuad, maxDelta: Float = 0.03f): Boolean {
        return dist(a.topLeft, b.topLeft) < maxDelta &&
            dist(a.topRight, b.topRight) < maxDelta &&
            dist(a.bottomRight, b.bottomRight) < maxDelta &&
            dist(a.bottomLeft, b.bottomLeft) < maxDelta
    }

    private fun dist(p1: NormalizedPoint, p2: NormalizedPoint): Float {
        val dx = p1.x - p2.x
        val dy = p1.y - p2.y
        return sqrt(dx * dx + dy * dy)
    }

    fun computeQuadArea(q: CropQuad): Float {
        val x1 = q.topLeft.x; val y1 = q.topLeft.y
        val x2 = q.topRight.x; val y2 = q.topRight.y
        val x3 = q.bottomRight.x; val y3 = q.bottomRight.y
        val x4 = q.bottomLeft.x; val y4 = q.bottomLeft.y
        val cross = (x1 * y2 - y1 * x2) + (x2 * y3 - y2 * x3) + (x3 * y4 - y3 * x4) + (x4 * y1 - y4 * x1)
        return abs(cross) * 0.5f
    }

    fun defaultInsetQuad(): CropQuad = CropQuad(
        topLeft = NormalizedPoint(0.08f, 0.08f),
        topRight = NormalizedPoint(0.92f, 0.08f),
        bottomRight = NormalizedPoint(0.92f, 0.92f),
        bottomLeft = NormalizedPoint(0.08f, 0.92f)
    )
}
