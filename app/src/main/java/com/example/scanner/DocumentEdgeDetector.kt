package com.example.scanner

import android.graphics.Bitmap
import com.example.data.model.CropQuad
import com.example.data.model.NormalizedPoint
import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt

data class EdgeDetectionResult(
    val quad: CropQuad,
    val confidence: Float,
    val isDocumentDetected: Boolean
)

/**
 * Production-grade pure-Kotlin document boundary detector:
 * 1. 3x3 Gaussian smoothing removes sensor noise and fine paper texture.
 * 2. Primary strategy: Adaptive luminance segmentation + largest connected bright component
 *    boundary extraction (handles white/cream paper, receipts, invoices, notes on any desk).
 * 3. Secondary strategy: Directional Sobel border-edge scanning + robust line fitting
 *    & line intersection (handles colored IDs, passports, certificates, or low-contrast edges).
 * 4. Strict geometric validation: clockwise ordering, convexity, interior angles, area bounds.
 */
object DocumentEdgeDetector {

    fun detectFromBitmap(bitmap: Bitmap, targetWidth: Int = 220): EdgeDetectionResult {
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
            return EdgeDetectionResult(defaultInsetQuad(), 0f, false)
        }

        val smoothed = boxBlur3x3(lum, width, height)

        // Strategy 1: Bright paper region segmentation (largest connected component)
        val regionResult = detectByBrightRegion(smoothed, width, height)
        if (regionResult != null && regionResult.isDocumentDetected && regionResult.confidence >= 0.62f) {
            return regionResult
        }

        // Strategy 2: Directional Sobel edge line fitting + corner intersection
        val edgeResult = detectBySobelLineFitting(smoothed, width, height)
        if (edgeResult != null && edgeResult.isDocumentDetected) {
            return if (regionResult != null && regionResult.confidence > edgeResult.confidence) {
                regionResult
            } else {
                edgeResult
            }
        }

        return regionResult ?: EdgeDetectionResult(defaultInsetQuad(), 0.08f, false)
    }

    private fun detectByBrightRegion(lum: IntArray, width: Int, height: Int): EdgeDetectionResult? {
        val total = width * height
        val hist = IntArray(256)
        for (v in lum) hist[v.coerceIn(0, 255)]++

        val otsu = computeOtsuThreshold(hist, total)
        // Compute border median luminance to check whether paper is brighter than background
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
        val borderMedian = borderSamples[borderSamples.size / 2]

        // Require meaningful contrast separation between document and background
        val thresh = max(otsu, borderMedian + 18).coerceIn(60, 235)
        val mask = BooleanArray(total)
        var brightCount = 0
        for (i in 0 until total) {
            if (lum[i] >= thresh) {
                mask[i] = true
                brightCount++
            }
        }

        val brightRatio = brightCount.toFloat() / total
        if (brightRatio !in 0.14f..0.93f) return null

        // Find largest 4-connected bright component (eliminates lamp glare / tiny desk scraps)
        val visited = BooleanArray(total)
        val queue = IntArray(total)
        var bestSize = 0
        var bestLabelPixels: IntArray? = null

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
                    bestLabelPixels = queue.copyOf(tail)
                }
            }
        }

        val comp = bestLabelPixels ?: return null
        val compAreaRatio = bestSize.toFloat() / total
        if (compAreaRatio !in 0.14f..0.93f) return null

        // Build clean component mask to trace boundary points reliably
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

        // Collect 4-side extreme boundary points & fit straight lines to each side (rejects outliers!)
        val topPts = ArrayList<Pair<Float, Float>>()
        val botPts = ArrayList<Pair<Float, Float>>()
        val leftPts = ArrayList<Pair<Float, Float>>()
        val rightPts = ArrayList<Pair<Float, Float>>()

        val spanX = (maxX - minX).coerceAtLeast(1)
        val spanY = (maxY - minY).coerceAtLeast(1)
        // Sample inner 70% of each side to stay away from rounded corners / finger notches
        val xLo = minX + (spanX * 0.15f).toInt()
        val xHi = maxX - (spanX * 0.15f).toInt()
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

        val yLo = minY + (spanY * 0.15f).toInt()
        val yHi = maxY - (spanY * 0.15f).toInt()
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

        val topLine = fitRobustHorizontalLine(topPts) ?: return null
        val botLine = fitRobustHorizontalLine(botPts) ?: return null
        val leftLine = fitRobustVerticalLine(leftPts) ?: return null
        val rightLine = fitRobustVerticalLine(rightPts) ?: return null

        val tlPx = intersectHV(topLine, leftLine) ?: return null
        val trPx = intersectHV(topLine, rightLine) ?: return null
        val brPx = intersectHV(botLine, rightLine) ?: return null
        val blPx = intersectHV(botLine, leftLine) ?: return null

        val rawQuad = CropQuad(
            topLeft = NormalizedPoint((tlPx.first / width).coerceIn(0.005f, 0.995f), (tlPx.second / height).coerceIn(0.005f, 0.995f)),
            topRight = NormalizedPoint((trPx.first / width).coerceIn(0.005f, 0.995f), (trPx.second / height).coerceIn(0.005f, 0.995f)),
            bottomRight = NormalizedPoint((brPx.first / width).coerceIn(0.005f, 0.995f), (brPx.second / height).coerceIn(0.005f, 0.995f)),
            bottomLeft = NormalizedPoint((blPx.first / width).coerceIn(0.005f, 0.995f), (blPx.second / height).coerceIn(0.005f, 0.995f))
        )

        val ordered = orderQuadClockwise(rawQuad)
        if (!isValidDocumentQuad(ordered)) return null

        val area = computeQuadArea(ordered)
        // Rectangularity metric: how closely the bright component fills its fitted quadrilateral
        val rectangularity = (compAreaRatio / area.coerceAtLeast(0.01f)).coerceIn(0f, 1.2f)
        if (rectangularity < 0.65f) return null

        val confidence = ((min(1f, rectangularity) * 0.65f) + (min(1f, (otsu - borderMedian).coerceAtLeast(0) / 80f) * 0.35f))
            .coerceIn(0f, 1f)

        return EdgeDetectionResult(
            quad = ordered,
            confidence = confidence,
            isDocumentDetected = confidence >= 0.45f
        )
    }

    private fun detectBySobelLineFitting(lum: IntArray, width: Int, height: Int): EdgeDetectionResult? {
        val grad = IntArray(width * height)
        var sumGrad = 0L
        var count = 0
        for (y in 2 until height - 2) {
            val rOff = y * width
            for (x in 2 until width - 2) {
                val gx = abs(
                    -lum[rOff - width + x - 1] + lum[rOff - width + x + 1] -
                        2 * lum[rOff + x - 1] + 2 * lum[rOff + x + 1] -
                        lum[rOff + width + x - 1] + lum[rOff + width + x + 1]
                )
                val gy = abs(
                    -lum[rOff - width + x - 1] - 2 * lum[rOff - width + x] - lum[rOff - width + x + 1] +
                        lum[rOff + width + x - 1] + 2 * lum[rOff + width + x] + lum[rOff + width + x + 1]
                )
                val mag = (gx + gy) shr 2
                grad[rOff + x] = mag
                sumGrad += mag
                count++
            }
        }
        val mean = if (count > 0) (sumGrad / count).toInt() else 10
        val strongThresh = max(28, mean * 3)

        val topPts = ArrayList<Pair<Float, Float>>()
        val botPts = ArrayList<Pair<Float, Float>>()
        val leftPts = ArrayList<Pair<Float, Float>>()
        val rightPts = ArrayList<Pair<Float, Float>>()

        val scanMarginX = (width * 0.03f).toInt().coerceAtLeast(3)
        val scanMarginY = (height * 0.03f).toInt().coerceAtLeast(3)
        val maxScanX = (width * 0.44f).toInt()
        val maxScanY = (height * 0.44f).toInt()

        for (x in (width * 0.16f).toInt()..(width * 0.84f).toInt() step 4) {
            for (y in scanMarginY..maxScanY) {
                if (grad[y * width + x] >= strongThresh) {
                    topPts.add(x.toFloat() to y.toFloat())
                    break
                }
            }
            for (y in height - 1 - scanMarginY downTo height - maxScanY) {
                if (grad[y * width + x] >= strongThresh) {
                    botPts.add(x.toFloat() to y.toFloat())
                    break
                }
            }
        }
        for (y in (height * 0.16f).toInt()..(height * 0.84f).toInt() step 4) {
            for (x in scanMarginX..maxScanX) {
                if (grad[y * width + x] >= strongThresh) {
                    leftPts.add(x.toFloat() to y.toFloat())
                    break
                }
            }
            for (x in width - 1 - scanMarginX downTo width - maxScanX) {
                if (grad[y * width + x] >= strongThresh) {
                    rightPts.add(x.toFloat() to y.toFloat())
                    break
                }
            }
        }

        if (topPts.size < 5 || botPts.size < 5 || leftPts.size < 5 || rightPts.size < 5) {
            return null
        }

        val topLine = fitRobustHorizontalLine(topPts) ?: return null
        val botLine = fitRobustHorizontalLine(botPts) ?: return null
        val leftLine = fitRobustVerticalLine(leftPts) ?: return null
        val rightLine = fitRobustVerticalLine(rightPts) ?: return null

        val tlPx = intersectHV(topLine, leftLine) ?: return null
        val trPx = intersectHV(topLine, rightLine) ?: return null
        val brPx = intersectHV(botLine, rightLine) ?: return null
        val blPx = intersectHV(botLine, leftLine) ?: return null

        val rawQuad = CropQuad(
            topLeft = NormalizedPoint((tlPx.first / width).coerceIn(0.01f, 0.99f), (tlPx.second / height).coerceIn(0.01f, 0.99f)),
            topRight = NormalizedPoint((trPx.first / width).coerceIn(0.01f, 0.99f), (trPx.second / height).coerceIn(0.01f, 0.99f)),
            bottomRight = NormalizedPoint((brPx.first / width).coerceIn(0.01f, 0.99f), (brPx.second / height).coerceIn(0.01f, 0.99f)),
            bottomLeft = NormalizedPoint((blPx.first / width).coerceIn(0.01f, 0.99f), (blPx.second / height).coerceIn(0.01f, 0.99f))
        )

        val ordered = orderQuadClockwise(rawQuad)
        if (!isValidDocumentQuad(ordered)) return null

        val area = computeQuadArea(ordered)
        val conf = min(0.88f, (topLine.inlierRatio + botLine.inlierRatio + leftLine.inlierRatio + rightLine.inlierRatio) / 4f * 0.9f)
        val valid = conf >= 0.45f && area in 0.16f..0.94f
        return EdgeDetectionResult(ordered, conf, valid)
    }

    private data class FittedLine(val slope: Float, val intercept: Float, val inlierRatio: Float)

    /** Fits y = slope * x + intercept with 1 iteration of trimmed least-squares outlier rejection. */
    private fun fitRobustHorizontalLine(pts: List<Pair<Float, Float>>): FittedLine? {
        if (pts.size < 4) return null
        val medianY = pts.map { it.second }.sorted()[pts.size / 2]
        val coarse = pts.filter { abs(it.second - medianY) < 28f }
        if (coarse.size < 4) return null
        val init = ols(coarse.map { it.first }, coarse.map { it.second }) ?: return null
        val inliers = pts.filter { abs(it.second - (init.first * it.first + init.second)) <= 6.5f }
        if (inliers.size < 4) return FittedLine(init.first.coerceIn(-0.45f, 0.45f), init.second, 0.4f)
        val refined = ols(inliers.map { it.first }, inliers.map { it.second }) ?: init
        return FittedLine(
            slope = refined.first.coerceIn(-0.45f, 0.45f),
            intercept = refined.second,
            inlierRatio = inliers.size.toFloat() / pts.size
        )
    }

    /** Fits x = slope * y + intercept with 1 iteration of trimmed least-squares outlier rejection. */
    private fun fitRobustVerticalLine(pts: List<Pair<Float, Float>>): FittedLine? {
        if (pts.size < 4) return null
        val medianX = pts.map { it.first }.sorted()[pts.size / 2]
        val coarse = pts.filter { abs(it.first - medianX) < 28f }
        if (coarse.size < 4) return null
        val init = ols(coarse.map { it.second }, coarse.map { it.first }) ?: return null
        val inliers = pts.filter { abs(it.first - (init.first * it.second + init.second)) <= 6.5f }
        if (inliers.size < 4) return FittedLine(init.first.coerceIn(-0.45f, 0.45f), init.second, 0.4f)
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
        val sorted = pts.sortedBy { kotlin.math.atan2((it.y - cy).toDouble(), (it.x - cx).toDouble()) }
        // Find top-left (smallest x + y) and rotate list so it comes first
        val tlIdx = sorted.indices.minByOrNull { sorted[it].x + sorted[it].y } ?: 0
        return CropQuad(
            topLeft = sorted[tlIdx],
            topRight = sorted[(tlIdx + 1) % 4],
            bottomRight = sorted[(tlIdx + 2) % 4],
            bottomLeft = sorted[(tlIdx + 3) % 4]
        )
    }

    fun isValidDocumentQuad(q: CropQuad): Boolean {
        val area = computeQuadArea(q)
        if (area !in 0.12f..0.98f) return false
        val pts = listOf(q.topLeft, q.topRight, q.bottomRight, q.bottomLeft)
        // Check convexity + reasonable corner angles (45°..135°)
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
