package com.example.scanner

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.ColorMatrix
import android.graphics.ColorMatrixColorFilter
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.RectF
import android.media.ExifInterface
import com.example.data.model.CropQuad
import com.example.data.model.FilterType
import com.example.data.model.ImageAdjustments
import java.io.File
import java.io.FileOutputStream
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * Professional non-destructive document image processing engine:
 * - Automatic EXIF orientation normalization (camera & gallery photos)
 * - Exact projective perspective correction via Matrix.setPolyToPoly
 * - Background illumination division (shadow & uneven lighting removal)
 * - Sauvola adaptive local thresholding for razor-sharp B&W text & OCR
 * - Edge-preserving denoise & noise-gated unsharp mask for crisp Bengali/English strokes
 * - All 16 scanner filter presets + fine manual sliders + OCR-optimized preprocessing
 */
object ImageProcessor {

    /**
     * Reads EXIF orientation and returns a Matrix that transforms stored pixels
     * into upright visual orientation.
     */
    fun getExifOrientationMatrix(path: String): Matrix {
        val matrix = Matrix()
        val orientation = runCatching {
            ExifInterface(path).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        when (orientation) {
            ExifInterface.ORIENTATION_ROTATE_90 -> matrix.postRotate(90f)
            ExifInterface.ORIENTATION_ROTATE_180 -> matrix.postRotate(180f)
            ExifInterface.ORIENTATION_ROTATE_270 -> matrix.postRotate(270f)
            ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> matrix.postScale(-1f, 1f)
            ExifInterface.ORIENTATION_FLIP_VERTICAL -> matrix.postScale(1f, -1f)
            ExifInterface.ORIENTATION_TRANSPOSE -> {
                matrix.postRotate(90f)
                matrix.postScale(-1f, 1f)
            }
            ExifInterface.ORIENTATION_TRANSVERSE -> {
                matrix.postRotate(270f)
                matrix.postScale(-1f, 1f)
            }
        }
        return matrix
    }

    /**
     * Copies [srcFile] to [destFile] while baking any EXIF rotation/flip into the pixel data
     * so all downstream engines (edge detector, corner cropper, OCR, PDFBox) share one upright
     * coordinate space.
     */
    fun copyWithNormalizedOrientation(srcFile: File, destFile: File, maxLongEdge: Int = 2800): Boolean {
        destFile.parentFile?.mkdirs()
        val orientation = runCatching {
            ExifInterface(srcFile.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(srcFile.absolutePath, bounds)
        val longEdge = max(bounds.outWidth, bounds.outHeight)
        val isUpright = orientation == ExifInterface.ORIENTATION_NORMAL ||
            orientation == ExifInterface.ORIENTATION_UNDEFINED
        if (isUpright && longEdge in 1..maxLongEdge) {
            srcFile.copyTo(destFile, overwrite = true)
            return true
        }

        val bmp = decodeSampledBitmap(srcFile.absolutePath, maxLongEdge) ?: return false
        val tmp = File(destFile.parentFile, "${destFile.name}.tmp")
        return try {
            FileOutputStream(tmp).use { out ->
                bmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
                out.flush()
            }
            if (destFile.exists()) destFile.delete()
            if (!tmp.renameTo(destFile)) {
                tmp.copyTo(destFile, overwrite = true)
                tmp.delete()
            }
            true
        } catch (_: Exception) {
            tmp.delete()
            false
        } finally {
            bmp.recycle()
        }
    }

    /**
     * Safely decodes an image downsampled to at most [maxLongEdge] pixels and applies
     * EXIF orientation normalization so the returned Bitmap is always upright.
     */
    fun decodeSampledBitmap(path: String, maxLongEdge: Int = 2400): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(path, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null

        val longEdge = max(opts.outWidth, opts.outHeight)
        var sample = 1
        while (longEdge / sample > maxLongEdge * 1.4f) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        }
        val raw = BitmapFactory.decodeFile(path, decodeOpts) ?: return null

        val exifMatrix = getExifOrientationMatrix(path)
        val oriented = if (!exifMatrix.isIdentity) {
            transformBitmap(raw, exifMatrix, recycleInput = true)
        } else {
            raw
        }

        val finalLong = max(oriented.width, oriented.height)
        return if (finalLong > maxLongEdge) {
            val s = maxLongEdge.toFloat() / finalLong
            val w = (oriented.width * s).roundToInt().coerceAtLeast(1)
            val h = (oriented.height * s).roundToInt().coerceAtLeast(1)
            val scaled = Bitmap.createScaledBitmap(oriented, w, h, true)
            if (scaled !== oriented) oriented.recycle()
            scaled
        } else {
            oriented
        }
    }

    fun applyAdjustments(
        source: Bitmap,
        adj: ImageAdjustments,
        maxOutputLongEdge: Int = 2400
    ): Bitmap {
        // 1. Perspective warp + crop
        val warped = if (adj.cropQuad.isFullFrame()) {
            scaleIfNeeded(source, maxOutputLongEdge)
        } else {
            perspectiveWarp(source, adj.cropQuad, maxOutputLongEdge)
        }

        // 2. Rotation (0/90/180/270)
        val rotated = rotateBitmap(warped, adj.rotationDegrees, recycleInput = warped !== source)

        // 3. Pixel + ColorMatrix filters
        val result = applyFilterPipeline(rotated, adj)
        if (rotated !== source && rotated !== result) {
            rotated.recycle()
        }
        return result
    }

    fun rotateBitmap(source: Bitmap, degrees: Int, recycleInput: Boolean = false): Bitmap {
        val norm = ((degrees % 360) + 360) % 360
        if (norm == 0) return source
        val m = Matrix().apply { postRotate(norm.toFloat()) }
        return transformBitmap(source, m, recycleInput)
    }

    /** Rotates [source] by an arbitrary angle onto a fresh software ARGB_8888 bitmap without corner clipping. */
    fun rotateBitmapFloat(source: Bitmap, degrees: Float, recycleInput: Boolean = false): Bitmap {
        if (abs(degrees % 360f) < 0.05f) return source
        val rad = Math.toRadians(degrees.toDouble())
        val c = abs(kotlin.math.cos(rad))
        val s = abs(kotlin.math.sin(rad))
        val outW = (source.width * c + source.height * s).roundToInt().coerceAtLeast(1)
        val outH = (source.width * s + source.height * c).roundToInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val drawMatrix = Matrix().apply {
            postTranslate(-source.width / 2f, -source.height / 2f)
            postRotate(degrees)
            postTranslate(outW / 2f, outH / 2f)
        }
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(source, drawMatrix, paint)
        if (recycleInput && out !== source) source.recycle()
        return out
    }

    /**
     * Transforms [source] via [matrix] onto a freshly allocated software ARGB_8888 bitmap
     * so pixel-buffer operations (`getPixels`/`setPixels`) always succeed across Android
     * versions and unit-test runtimes.
     */
    private fun transformBitmap(source: Bitmap, matrix: Matrix, recycleInput: Boolean): Bitmap {
        val srcRect = RectF(0f, 0f, source.width.toFloat(), source.height.toFloat())
        val dstRect = RectF()
        val drawMatrix = Matrix(matrix)
        drawMatrix.mapRect(dstRect, srcRect)
        drawMatrix.postTranslate(-dstRect.left, -dstRect.top)

        val outW = dstRect.width().roundToInt().coerceAtLeast(1)
        val outH = dstRect.height().roundToInt().coerceAtLeast(1)
        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(source, drawMatrix, paint)
        if (recycleInput && out !== source) source.recycle()
        return out
    }

    /**
     * Produces a clean, high-contrast upright bitmap specifically tuned for Tesseract OCR
     * (especially Bengali conjuncts/matras + small English fonts).
     * Avoids double-filtering already-processed images and adds quiet white border padding.
     */
    fun prepareForOcr(source: Bitmap, maxLongEdge: Int = 2400): Bitmap {
        val longEdge = max(source.width, source.height)
        // Upscale slightly if input is small so Tesseract gets ~300 DPI equivalent strokes
        val scaled = when {
            longEdge < 1200 -> {
                val factor = (1600f / longEdge.coerceAtLeast(1)).coerceAtMost(2.5f)
                val nw = (source.width * factor).roundToInt().coerceAtLeast(64)
                val nh = (source.height * factor).roundToInt().coerceAtLeast(64)
                Bitmap.createScaledBitmap(source, nw, nh, true)
            }
            longEdge > maxLongEdge -> {
                val factor = maxLongEdge.toFloat() / longEdge
                val nw = (source.width * factor).roundToInt().coerceAtLeast(64)
                val nh = (source.height * factor).roundToInt().coerceAtLeast(64)
                Bitmap.createScaledBitmap(source, nw, nh, true)
            }
            else -> source.copy(Bitmap.Config.ARGB_8888, true)
        }

        // Convert to grayscale + illumination normalization (removes shadows without clipping matras)
        val w = scaled.width
        val h = scaled.height
        val pixels = IntArray(w * h)
        scaled.getPixels(pixels, 0, w, 0, 0, w, h)
        val lum = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            lum[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }

        val bg = estimateBackgroundIllumination(lum, w, h)
        // Soft contrast normalization preserving anti-aliased glyph strokes (better for LSTM than hard binary)
        val normLum = IntArray(w * h)
        val hist = IntArray(256)
        for (i in pixels.indices) {
            val b = bg[i].coerceAtLeast(48)
            val n = ((lum[i] * 245) / b).coerceIn(0, 255)
            normLum[i] = n
            hist[n]++
        }
        val (lo, hi) = percentileRange(hist, w * h, 0.015f, 0.90f)
        val span = (hi - lo).coerceAtLeast(40)
        for (i in pixels.indices) {
            val v = (((normLum[i] - lo) * 255) / span).coerceIn(0, 255)
            pixels[i] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
        }
        scaled.setPixels(pixels, 0, w, 0, 0, w, h)

        // Add quiet white margin (helps Tesseract page segmentation significantly)
        val pad = max(16, min(w, h) / 48)
        val padded = Bitmap.createBitmap(w + pad * 2, h + pad * 2, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(padded)
        canvas.drawColor(android.graphics.Color.WHITE)
        canvas.drawBitmap(scaled, pad.toFloat(), pad.toFloat(), null)
        if (scaled !== source) scaled.recycle()
        return padded
    }

    /**
     * Exact perspective transform using corner ordering validation and true aspect-ratio estimation.
     */
    fun perspectiveWarp(source: Bitmap, rawQuad: CropQuad, maxLongEdge: Int = 2400): Bitmap {
        val quad = DocumentEdgeDetector.orderQuadClockwise(rawQuad)
        val w = source.width.toFloat()
        val h = source.height.toFloat()

        val tlX = quad.topLeft.x * w
        val tlY = quad.topLeft.y * h
        val trX = quad.topRight.x * w
        val trY = quad.topRight.y * h
        val brX = quad.bottomRight.x * w
        val brY = quad.bottomRight.y * h
        val blX = quad.bottomLeft.x * w
        val blY = quad.bottomLeft.y * h

        val topW = hypot((trX - tlX).toDouble(), (trY - tlY).toDouble()).toFloat()
        val botW = hypot((brX - blX).toDouble(), (brY - blY).toDouble()).toFloat()
        val leftH = hypot((blX - tlX).toDouble(), (blY - tlY).toDouble()).toFloat()
        val rightH = hypot((brX - trX).toDouble(), (brY - trY).toDouble()).toFloat()

        // Weighted blend of max edge and foreshortened edge gives truer proportions
        val estW = (max(topW, botW) * 0.8f + (topW + botW) * 0.1f)
        val estH = (max(leftH, rightH) * 0.8f + (leftH + rightH) * 0.1f)

        var outW = estW.roundToInt().coerceAtLeast(64)
        var outH = estH.roundToInt().coerceAtLeast(64)

        val longest = max(outW, outH)
        if (longest > maxLongEdge) {
            val s = maxLongEdge.toFloat() / longest
            outW = (outW * s).roundToInt().coerceAtLeast(64)
            outH = (outH * s).roundToInt().coerceAtLeast(64)
        }

        val srcPts = floatArrayOf(tlX, tlY, trX, trY, brX, brY, blX, blY)
        val dstPts = floatArrayOf(0f, 0f, outW.toFloat(), 0f, outW.toFloat(), outH.toFloat(), 0f, outH.toFloat())

        val matrix = Matrix()
        val ok = matrix.setPolyToPoly(srcPts, 0, dstPts, 0, 4)
        if (!ok) return scaleIfNeeded(source, maxLongEdge)

        val out = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(out)
        canvas.drawColor(android.graphics.Color.WHITE)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
        canvas.drawBitmap(source, matrix, paint)
        return out
    }

    private fun scaleIfNeeded(source: Bitmap, maxLongEdge: Int): Bitmap {
        val longest = max(source.width, source.height)
        if (longest <= maxLongEdge) return source.copy(Bitmap.Config.ARGB_8888, true)
        val s = maxLongEdge.toFloat() / longest
        val w = (source.width * s).roundToInt().coerceAtLeast(1)
        val h = (source.height * s).roundToInt().coerceAtLeast(1)
        return Bitmap.createScaledBitmap(source, w, h, true)
    }

    private fun applyFilterPipeline(input: Bitmap, adj: ImageAdjustments): Bitmap {
        val intensity = adj.intensity.coerceIn(0f, 1.5f)
        var working = input.copy(Bitmap.Config.ARGB_8888, true)

        // 1. Illumination normalization & smart tone passes BEFORE ColorMatrix for clean white paper
        val needsIllumNorm = adj.filterType == FilterType.DOCUMENT_CLEAR ||
            adj.filterType == FilterType.MAGIC_COLOR ||
            adj.filterType == FilterType.BACKGROUND_WHITENING ||
            adj.filterType == FilterType.SHADOW_REDUCTION ||
            adj.filterType == FilterType.AUTO_ENHANCE ||
            adj.filterType == FilterType.BLACK_WHITE

        if (needsIllumNorm) {
            val strength = when (adj.filterType) {
                FilterType.DOCUMENT_CLEAR -> (0.82f * intensity).coerceIn(0f, 1f)
                FilterType.MAGIC_COLOR -> (0.80f * intensity).coerceIn(0f, 1f)
                FilterType.BACKGROUND_WHITENING -> (0.94f * intensity).coerceIn(0f, 1f)
                FilterType.SHADOW_REDUCTION -> (0.90f * intensity).coerceIn(0f, 1f)
                FilterType.AUTO_ENHANCE -> (0.55f * intensity).coerceIn(0f, 1f)
                FilterType.BLACK_WHITE -> 0.55f
                FilterType.ORIGINAL,
                FilterType.GRAYSCALE,
                FilterType.PHOTO_MODE,
                FilterType.HIGH_CONTRAST,
                FilterType.BRIGHTNESS,
                FilterType.CONTRAST,
                FilterType.SHARPNESS,
                FilterType.SATURATION,
                FilterType.EXPOSURE,
                FilterType.NOISE_REDUCTION -> 0f
            }
            applyIlluminationNormalization(
                bitmap = working,
                strength = strength,
                preserveColor = adj.filterType != FilterType.BLACK_WHITE,
                stretchWhitePoint = adj.filterType == FilterType.DOCUMENT_CLEAR ||
                    adj.filterType == FilterType.MAGIC_COLOR ||
                    adj.filterType == FilterType.BACKGROUND_WHITENING,
                vibranceBoost = when (adj.filterType) {
                    FilterType.MAGIC_COLOR -> 0.30f * intensity
                    FilterType.AUTO_ENHANCE -> 0.14f * intensity
                    else -> 0f
                }
            )
        }

        // 2. ColorMatrix adjustments for presets + user fine sliders
        val cm = ColorMatrix()
        when (adj.filterType) {
            FilterType.ORIGINAL -> Unit
            FilterType.AUTO_ENHANCE -> {
                cm.postConcat(contrastBrightnessMatrix(1.10f, 4f, intensity))
                cm.postConcat(ColorMatrix().apply { setSaturation(1.0f + 0.10f * intensity) })
            }
            FilterType.MAGIC_COLOR -> {
                cm.postConcat(contrastBrightnessMatrix(1.18f, 4f, intensity))
                cm.postConcat(ColorMatrix().apply { setSaturation(1.0f + 0.25f * intensity) })
            }
            FilterType.BLACK_WHITE -> {
                cm.postConcat(ColorMatrix().apply { setSaturation(0f) })
            }
            FilterType.GRAYSCALE -> {
                cm.postConcat(ColorMatrix().apply { setSaturation(1f - intensity.coerceIn(0f, 1f)) })
                cm.postConcat(contrastBrightnessMatrix(1.16f, 4f, intensity))
            }
            FilterType.DOCUMENT_CLEAR -> {
                cm.postConcat(contrastBrightnessMatrix(1.14f, 6f, intensity))
                cm.postConcat(ColorMatrix().apply { setSaturation(0.88f) })
            }
            FilterType.PHOTO_MODE -> {
                cm.postConcat(ColorMatrix().apply { setSaturation(1.0f + 0.14f * intensity) })
                cm.postConcat(contrastBrightnessMatrix(1.08f, 4f, intensity))
            }
            FilterType.HIGH_CONTRAST -> {
                cm.postConcat(contrastBrightnessMatrix(1.75f, -12f, intensity))
            }
            FilterType.BRIGHTNESS -> {
                cm.postConcat(contrastBrightnessMatrix(1.0f, 36f, intensity))
            }
            FilterType.CONTRAST -> {
                cm.postConcat(contrastBrightnessMatrix(1.45f, 0f, intensity))
            }
            FilterType.SHARPNESS -> {
                cm.postConcat(contrastBrightnessMatrix(1.10f, 4f, intensity))
            }
            FilterType.SATURATION -> {
                cm.postConcat(ColorMatrix().apply { setSaturation(1.0f + 0.65f * intensity) })
            }
            FilterType.EXPOSURE -> {
                val gain = 1f + 0.35f * intensity
                cm.postConcat(
                    ColorMatrix(
                        floatArrayOf(
                            gain, 0f, 0f, 0f, 6f,
                            0f, gain, 0f, 0f, 6f,
                            0f, 0f, gain, 0f, 6f,
                            0f, 0f, 0f, 1f, 0f
                        )
                    )
                )
            }
            FilterType.NOISE_REDUCTION -> {
                cm.postConcat(contrastBrightnessMatrix(1.06f, 4f, intensity))
            }
            FilterType.SHADOW_REDUCTION -> {
                cm.postConcat(contrastBrightnessMatrix(1.12f, 8f, intensity))
            }
            FilterType.BACKGROUND_WHITENING -> {
                cm.postConcat(contrastBrightnessMatrix(1.22f, 12f, intensity))
            }
        }

        // Apply custom user adjustments
        val expGain = (1f + adj.exposure * 0.45f).coerceIn(0.5f, 1.8f)
        val totalContrast = (adj.contrast * expGain).coerceIn(0.4f, 2.5f)
        val totalBrightness = adj.brightness + (adj.exposure * 18f)
        if (abs(totalContrast - 1f) > 0.001f || abs(totalBrightness) > 0.01f) {
            cm.postConcat(contrastBrightnessMatrix(totalContrast, totalBrightness, 1f))
        }
        if (abs(adj.saturation - 1f) > 0.001f && adj.filterType != FilterType.BLACK_WHITE && adj.filterType != FilterType.GRAYSCALE) {
            cm.postConcat(ColorMatrix().apply { setSaturation(adj.saturation.coerceIn(0f, 2f)) })
        }

        val matrixOut = Bitmap.createBitmap(working.width, working.height, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(matrixOut)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { colorFilter = ColorMatrixColorFilter(cm) }
        canvas.drawBitmap(working, 0f, 0f, paint)
        working.recycle()
        working = matrixOut

        // 3. Extra user slider shadow lift / background whitening (when not already dominated by preset)
        val userShadow = if (!needsIllumNorm) adj.shadowReduction else (adj.shadowReduction - 0.2f).coerceAtLeast(0f)
        val userWhiten = if (!needsIllumNorm) adj.backgroundWhitening else (adj.backgroundWhitening - 0.2f).coerceAtLeast(0f)
        if (adj.filterType != FilterType.BLACK_WHITE && userShadow > 0.08f) {
            applyIlluminationNormalization(
                bitmap = working,
                strength = (userShadow * 0.72f).coerceIn(0f, 0.85f),
                preserveColor = true,
                stretchWhitePoint = false,
                vibranceBoost = 0f
            )
        }
        if (adj.filterType != FilterType.BLACK_WHITE && userWhiten > 0.08f) {
            applyToneLiftAndWhiteClip(working, 0f, userWhiten.coerceIn(0f, 1f))
        }

        // 4. Sauvola adaptive local thresholding for razor-sharp Black & White mode
        if (adj.filterType == FilterType.BLACK_WHITE) {
            applySauvolaThreshold(working, intensity.coerceIn(0.25f, 1.2f))
        }

        // 5. Edge-preserving denoise (smooths sensor grain without blurring text edges)
        val doDenoise = adj.noiseReduction > 0.1f || adj.filterType == FilterType.NOISE_REDUCTION
        if (doDenoise && adj.filterType != FilterType.BLACK_WHITE) {
            val strength = if (adj.filterType == FilterType.NOISE_REDUCTION) max(0.7f, adj.noiseReduction) else adj.noiseReduction
            applyEdgePreservingDenoise(working, strength.coerceIn(0f, 1f))
        }

        // 6. Noise-gated Gaussian unsharp mask (crisp text without background halos)
        val doSharpen = adj.sharpness > 0.08f ||
            adj.filterType == FilterType.SHARPNESS ||
            adj.filterType == FilterType.DOCUMENT_CLEAR ||
            adj.filterType == FilterType.MAGIC_COLOR
        if (doSharpen && adj.filterType != FilterType.BLACK_WHITE) {
            val amount = when (adj.filterType) {
                FilterType.SHARPNESS -> max(0.8f, adj.sharpness)
                FilterType.DOCUMENT_CLEAR -> max(0.45f, adj.sharpness)
                FilterType.MAGIC_COLOR -> max(0.35f, adj.sharpness)
                else -> adj.sharpness
            }
            applyNoiseGatedUnsharpMask(working, amount.coerceIn(0f, 1.2f))
        }

        return working
    }

    private fun contrastBrightnessMatrix(contrast: Float, brightness: Float, intensity: Float): ColorMatrix {
        val c = 1f + (contrast - 1f) * intensity
        val b = brightness * intensity
        val t = (1f - c) * 128f + b
        return ColorMatrix(
            floatArrayOf(
                c, 0f, 0f, 0f, t,
                0f, c, 0f, 0f, t,
                0f, 0f, c, 0f, t,
                0f, 0f, 0f, 1f, 0f
            )
        )
    }

    /**
     * Estimates smooth paper background illumination via downsampled max-closing filter + box blur.
     * Completely neutralizes shadows, desk lighting gradients, and yellow/warm color cast.
     */
    private fun estimateBackgroundIllumination(lum: IntArray, w: Int, h: Int): IntArray {
        val scaleW = 18
        val scaleH = (h * scaleW / w.coerceAtLeast(1)).coerceIn(12, 28)
        val grid = IntArray(scaleW * scaleH)

        // Global paper reference prevents dark banners/ID photos/logos from being blown out to grey
        val hist = IntArray(256)
        val stepSample = max(1, lum.size / 8000)
        var sCount = 0
        var idxS = 0
        while (idxS < lum.size) {
            hist[lum[idxS].coerceIn(0, 255)]++
            sCount++
            idxS += stepSample
        }
        val (_, globalPaperLum) = percentileRange(hist, sCount.coerceAtLeast(1), 0.02f, 0.88f)
        val bgFloor = (globalPaperLum * 0.52f).toInt().coerceIn(56, 175)

        val cellW = max(1f, w.toFloat() / scaleW)
        val cellH = max(1f, h.toFloat() / scaleH)

        // Take 85th-percentile-like high luminance in each coarse cell (captures paper, ignores dark text)
        val cellSamples = IntArray(16)
        for (gy in 0 until scaleH) {
            val yStart = (gy * cellH).toInt().coerceIn(0, h - 1)
            val yEnd = min(h, ((gy + 1) * cellH).toInt().coerceAtLeast(yStart + 1))
            val dy = max(1, (yEnd - yStart) / 4)
            for (gx in 0 until scaleW) {
                val xStart = (gx * cellW).toInt().coerceIn(0, w - 1)
                val xEnd = min(w, ((gx + 1) * cellW).toInt().coerceAtLeast(xStart + 1))
                val dx = max(1, (xEnd - xStart) / 4)

                var count = 0
                var y = yStart
                while (y < yEnd && count < 16) {
                    val rowOff = y * w
                    var x = xStart
                    while (x < xEnd && count < 16) {
                        cellSamples[count++] = lum[rowOff + x]
                        x += dx
                    }
                    y += dy
                }
                if (count > 0) {
                    // Partial sort for top ~2nd highest sample to reject glare spikes while ignoring ink
                    var max1 = 0
                    var max2 = 0
                    for (k in 0 until count) {
                        val v = cellSamples[k]
                        if (v >= max1) {
                            max2 = max1
                            max1 = v
                        } else if (v > max2) {
                            max2 = v
                        }
                    }
                    grid[gy * scaleW + gx] = max(bgFloor, if (count >= 4) max2 else max1)
                } else {
                    grid[gy * scaleW + gx] = globalPaperLum.coerceAtLeast(bgFloor)
                }
            }
        }

        // Smooth coarse grid with 2 passes of 3x3 average (fills over dark blocks / photos / stamps)
        var cur = grid
        repeat(2) {
            val next = IntArray(scaleW * scaleH)
            for (y in 0 until scaleH) {
                for (x in 0 until scaleW) {
                    var sum = 0
                    var cnt = 0
                    for (oy in -1..1) {
                        val yy = y + oy
                        if (yy !in 0 until scaleH) continue
                        for (ox in -1..1) {
                            val xx = x + ox
                            if (xx !in 0 until scaleW) continue
                            sum += cur[yy * scaleW + xx]
                            cnt++
                        }
                    }
                    next[y * scaleW + x] = (sum / cnt.coerceAtLeast(1)).coerceAtLeast(bgFloor)
                }
            }
            cur = next
        }

        // Bilinearly upsample smooth illumination map back to full resolution
        val out = IntArray(w * h)
        for (y in 0 until h) {
            val fy = (y.toFloat() / (h - 1).coerceAtLeast(1)) * (scaleH - 1)
            val y0 = fy.toInt().coerceIn(0, scaleH - 1)
            val y1 = min(scaleH - 1, y0 + 1)
            val ty = fy - y0
            val rowOff = y * w
            for (x in 0 until w) {
                val fx = (x.toFloat() / (w - 1).coerceAtLeast(1)) * (scaleW - 1)
                val x0 = fx.toInt().coerceIn(0, scaleW - 1)
                val x1 = min(scaleW - 1, x0 + 1)
                val tx = fx - x0

                val v00 = cur[y0 * scaleW + x0]
                val v10 = cur[y0 * scaleW + x1]
                val v01 = cur[y1 * scaleW + x0]
                val v11 = cur[y1 * scaleW + x1]

                val top = v00 + (v10 - v00) * tx
                val bot = v01 + (v11 - v01) * tx
                out[rowOff + x] = (top + (bot - top) * ty).toInt().coerceIn(bgFloor, 255)
            }
        }
        return out
    }

    private fun applyIlluminationNormalization(
        bitmap: Bitmap,
        strength: Float,
        preserveColor: Boolean,
        stretchWhitePoint: Boolean,
        vibranceBoost: Float
    ) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 8 || h < 8 || strength <= 0.01f) return

        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val lum = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            lum[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }

        val bg = estimateBackgroundIllumination(lum, w, h)
        val whiteThresh = if (stretchWhitePoint) (232 - strength * 22f).toInt().coerceIn(202, 244) else 255

        // Estimate gentle paper-anchored white balance (neutralizes warm/yellow indoor bulbs
        // while keeping stamps, photos, and ink colors natural)
        var wbR = 1f
        var wbG = 1f
        var wbB = 1f
        if (preserveColor && stretchWhitePoint) {
            var sumR = 0L
            var sumG = 0L
            var sumB = 0L
            var paperCnt = 0
            val sampleStep = max(1, pixels.size / 6000)
            var idx = 0
            while (idx < pixels.size) {
                val p = pixels[idx]
                val pr = (p shr 16) and 0xFF
                val pg = (p shr 8) and 0xFF
                val pb = p and 0xFF
                val pl = lum[idx]
                val pChroma = max(pr, max(pg, pb)) - min(pr, min(pg, pb))
                if (pl >= bg[idx] - 10 && pl >= 110 && pChroma < 85) {
                    sumR += pr
                    sumG += pg
                    sumB += pb
                    paperCnt++
                }
                idx += sampleStep
            }
            if (paperCnt >= 25) {
                val avgR = sumR.toFloat() / paperCnt
                val avgG = sumG.toFloat() / paperCnt
                val avgB = sumB.toFloat() / paperCnt
                val avgL = (avgR + avgG + avgB) / 3f
                val castSpan = max(avgR, max(avgG, avgB)) - min(avgR, min(avgG, avgB))
                if (avgL > 80f && castSpan > 10f && castSpan < 85f) {
                    val wbBlend = (strength * 0.85f).coerceIn(0f, 0.85f)
                    wbR = 1f + ((avgL / avgR.coerceAtLeast(1f)).coerceIn(0.84f, 1.22f) - 1f) * wbBlend
                    wbG = 1f + ((avgL / avgG.coerceAtLeast(1f)).coerceIn(0.84f, 1.22f) - 1f) * wbBlend
                    wbB = 1f + ((avgL / avgB.coerceAtLeast(1f)).coerceIn(0.84f, 1.22f) - 1f) * wbBlend
                }
            }
        }

        for (i in pixels.indices) {
            val p = pixels[i]
            val r = (p shr 16) and 0xFF
            val g = (p shr 8) and 0xFF
            val b = p and 0xFF

            val bgVal = bg[i].coerceAtLeast(56)
            val gain = (248f / bgVal).coerceIn(0.88f, 2.2f)
            val blendGain = 1f + (gain - 1f) * strength

            var nr = (r * blendGain * wbR).toInt().coerceIn(0, 255)
            var ng = (g * blendGain * wbG).toInt().coerceIn(0, 255)
            var nb = (b * blendGain * wbB).toInt().coerceIn(0, 255)

            val nl = (nr * 77 + ng * 150 + nb * 29) shr 8
            val maxC = max(nr, max(ng, nb))
            val minC = min(nr, min(ng, nb))
            val chroma = maxC - minC

            // Whiten neutral bright paper & neutralize warm indoor tint (protects colored ink/stamps!)
            if (stretchWhitePoint && nl >= whiteThresh && chroma < 48) {
                val t = ((nl - whiteThresh).toFloat() / (255 - whiteThresh).coerceAtLeast(1)) * strength
                val chromaProtect = 1f - (chroma / 48f)
                val wb = (t * chromaProtect).coerceIn(0f, 1f)
                nr = (nr + (255 - nr) * wb).toInt().coerceIn(0, 255)
                ng = (ng + (255 - ng) * wb).toInt().coerceIn(0, 255)
                nb = (nb + (255 - nb) * wb).toInt().coerceIn(0, 255)
            }

            // Optional ink vibrance boost for Magic Color
            if (preserveColor && vibranceBoost > 0.01f && chroma > 18) {
                val avg = (nr + ng + nb) / 3f
                nr = (avg + (nr - avg) * (1f + vibranceBoost)).toInt().coerceIn(0, 255)
                ng = (avg + (ng - avg) * (1f + vibranceBoost)).toInt().coerceIn(0, 255)
                nb = (avg + (nb - avg) * (1f + vibranceBoost)).toInt().coerceIn(0, 255)
            }

            pixels[i] = (0xFF shl 24) or (nr shl 16) or (ng shl 8) or nb
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /**
     * Sauvola adaptive local thresholding using integral images (O(1) per pixel).
     * Gold standard for clean black & white document scans and OCR readability.
     */
    private fun applySauvolaThreshold(bitmap: Bitmap, intensity: Float) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)

        val lum = IntArray(w * h)
        for (i in pixels.indices) {
            val p = pixels[i]
            lum[i] = (((p shr 16) and 0xFF) * 77 + ((p shr 8) and 0xFF) * 150 + (p and 0xFF) * 29) shr 8
        }

        val integral = LongArray(w * h)
        val integralSq = DoubleArray(w * h)
        for (y in 0 until h) {
            var rowSum = 0L
            var rowSq = 0.0
            val rowOff = y * w
            for (x in 0 until w) {
                val v = lum[rowOff + x]
                rowSum += v
                rowSq += (v * v).toDouble()
                val aboveSum = if (y > 0) integral[rowOff - w + x] else 0L
                val aboveSq = if (y > 0) integralSq[rowOff - w + x] else 0.0
                integral[rowOff + x] = rowSum + aboveSum
                integralSq[rowOff + x] = rowSq + aboveSq
            }
        }

        val radius = max(12, min(w, h) / 24)
        // Sauvola parameter k tuned to preserve faint receipts & thin Bengali matras
        val k = (0.08 + 0.10 * intensity.coerceIn(0.2f, 1.3f))
        val rDynamic = 128.0

        for (y in 0 until h) {
            val y1 = max(0, y - radius)
            val y2 = min(h - 1, y + radius)
            val rowOff = y * w
            for (x in 0 until w) {
                val x1 = max(0, x - radius)
                val x2 = min(w - 1, x + radius)
                val area = ((x2 - x1 + 1) * (y2 - y1 + 1)).toDouble()

                var sum = integral[y2 * w + x2].toDouble()
                var sq = integralSq[y2 * w + x2]
                if (x1 > 0) {
                    sum -= integral[y2 * w + (x1 - 1)]
                    sq -= integralSq[y2 * w + (x1 - 1)]
                }
                if (y1 > 0) {
                    sum -= integral[(y1 - 1) * w + x2]
                    sq -= integralSq[(y1 - 1) * w + x2]
                }
                if (x1 > 0 && y1 > 0) {
                    sum += integral[(y1 - 1) * w + (x1 - 1)]
                    sq += integralSq[(y1 - 1) * w + (x1 - 1)]
                }

                val mean = sum / area
                val variance = (sq / area - mean * mean).coerceAtLeast(0.0)
                val stdDev = sqrt(variance)
                val threshold = mean * (1.0 + k * (stdDev / rDynamic - 1.0))

                // Soft 2-level anti-aliased edge transition to keep thin Bengali matras smooth
                val px = lum[rowOff + x].toDouble()
                val v = when {
                    px < threshold - 12.0 -> 8
                    px > threshold + 6.0 -> 255
                    else -> (((px - (threshold - 12.0)) / 18.0) * 247.0 + 8.0).toInt().coerceIn(8, 255)
                }
                pixels[rowOff + x] = (0xFF shl 24) or (v shl 16) or (v shl 8) or v
            }
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    private fun applyToneLiftAndWhiteClip(bitmap: Bitmap, shadowLift: Float, whitenBg: Float) {
        val w = bitmap.width
        val h = bitmap.height
        val pixels = IntArray(w * h)
        bitmap.getPixels(pixels, 0, w, 0, 0, w, h)
        val whiteThresh = (232 - whitenBg * 44f).toInt().coerceIn(165, 246)
        val liftFactor = shadowLift.coerceIn(0f, 1f) * 0.42f

        for (i in pixels.indices) {
            val p = pixels[i]
            var r = (p shr 16) and 0xFF
            var g = (p shr 8) and 0xFF
            var b = p and 0xFF
            val l = (r * 77 + g * 150 + b * 29) shr 8

            if (liftFactor > 0f && l < 135) {
                val boost = ((135 - l) * liftFactor).toInt()
                r = min(255, r + boost)
                g = min(255, g + boost)
                b = min(255, b + boost)
            }
            if (whitenBg > 0.05f && l >= whiteThresh) {
                val blend = ((l - whiteThresh).toFloat() / (255 - whiteThresh).coerceAtLeast(1)) * whitenBg
                r = (r + (255 - r) * blend).toInt().coerceIn(0, 255)
                g = (g + (255 - g) * blend).toInt().coerceIn(0, 255)
                b = (b + (255 - b) * blend).toInt().coerceIn(0, 255)
            }
            pixels[i] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
        }
        bitmap.setPixels(pixels, 0, w, 0, 0, w, h)
    }

    /**
     * Noise-gated unsharp mask: sharpens crisp text strokes while ignoring subtle paper grain.
     */
    private fun applyNoiseGatedUnsharpMask(bitmap: Bitmap, amount: Float) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 4 || h < 4) return
        val src = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)
        val dst = src.copyOf()
        val k = amount * 0.7f
        val coringThresh = 6 // Do not amplify tiny noise differences

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = src[idx]
                val up = src[idx - w]
                val dn = src[idx + w]
                val lf = src[idx - 1]
                val rt = src[idx + 1]

                val rC = (c shr 16) and 0xFF
                val gC = (c shr 8) and 0xFF
                val bC = c and 0xFF

                val rBlur = (((up shr 16) and 0xFF) + ((dn shr 16) and 0xFF) + ((lf shr 16) and 0xFF) + ((rt shr 16) and 0xFF)) shr 2
                val gBlur = (((up shr 8) and 0xFF) + ((dn shr 8) and 0xFF) + ((lf shr 8) and 0xFF) + ((rt shr 8) and 0xFF)) shr 2
                val bBlur = ((up and 0xFF) + (dn and 0xFF) + (lf and 0xFF) + (rt and 0xFF)) shr 2

                val dr = rC - rBlur
                val dg = gC - gBlur
                val db = bC - bBlur

                if (abs(dr) <= coringThresh && abs(dg) <= coringThresh && abs(db) <= coringThresh) continue

                val r = (rC + dr * k).toInt().coerceIn(0, 255)
                val g = (gC + dg * k).toInt().coerceIn(0, 255)
                val b = (bC + db * k).toInt().coerceIn(0, 255)
                dst[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        bitmap.setPixels(dst, 0, w, 0, 0, w, h)
    }

    /**
     * Edge-preserving bilateral-style denoise: smooths flat paper grain while strictly preserving
     * crisp ink boundaries (critical for Bengali conjuncts and fine print).
     */
    private fun applyEdgePreservingDenoise(bitmap: Bitmap, strength: Float) {
        val w = bitmap.width
        val h = bitmap.height
        if (w < 4 || h < 4) return
        val src = IntArray(w * h)
        bitmap.getPixels(src, 0, w, 0, 0, w, h)
        val dst = src.copyOf()
        val edgeCutoff = (18f + strength * 26f).toInt()
        val mix = strength * 0.72f

        for (y in 1 until h - 1) {
            val row = y * w
            for (x in 1 until w - 1) {
                val idx = row + x
                val c = src[idx]
                val rC = (c shr 16) and 0xFF
                val gC = (c shr 8) and 0xFF
                val bC = c and 0xFF

                var sumR = rC
                var sumG = gC
                var sumB = bC
                var count = 1

                val n0 = src[idx - w]
                val r0 = (n0 shr 16) and 0xFF; val g0 = (n0 shr 8) and 0xFF; val b0 = n0 and 0xFF
                if (max(abs(r0 - rC), max(abs(g0 - gC), abs(b0 - bC))) <= edgeCutoff) {
                    sumR += r0; sumG += g0; sumB += b0; count++
                }
                val n1 = src[idx + w]
                val r1 = (n1 shr 16) and 0xFF; val g1 = (n1 shr 8) and 0xFF; val b1 = n1 and 0xFF
                if (max(abs(r1 - rC), max(abs(g1 - gC), abs(b1 - bC))) <= edgeCutoff) {
                    sumR += r1; sumG += g1; sumB += b1; count++
                }
                val n2 = src[idx - 1]
                val r2 = (n2 shr 16) and 0xFF; val g2 = (n2 shr 8) and 0xFF; val b2 = n2 and 0xFF
                if (max(abs(r2 - rC), max(abs(g2 - gC), abs(b2 - bC))) <= edgeCutoff) {
                    sumR += r2; sumG += g2; sumB += b2; count++
                }
                val n3 = src[idx + 1]
                val r3 = (n3 shr 16) and 0xFF; val g3 = (n3 shr 8) and 0xFF; val b3 = n3 and 0xFF
                if (max(abs(r3 - rC), max(abs(g3 - gC), abs(b3 - bC))) <= edgeCutoff) {
                    sumR += r3; sumG += g3; sumB += b3; count++
                }
                if (count > 1) {
                    val r = (rC + ((sumR / count) - rC) * mix).toInt().coerceIn(0, 255)
                    val g = (gC + ((sumG / count) - gC) * mix).toInt().coerceIn(0, 255)
                    val b = (bC + ((sumB / count) - bC) * mix).toInt().coerceIn(0, 255)
                    dst[idx] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
                }
            }
        }
        bitmap.setPixels(dst, 0, w, 0, 0, w, h)
    }

    private fun percentileRange(hist: IntArray, total: Int, lowFrac: Float, highFrac: Float): Pair<Int, Int> {
        val loTarget = (total * lowFrac).toInt()
        val hiTarget = (total * highFrac).toInt()
        var acc = 0
        var lo = 0
        var hi = 255
        var foundLo = false
        for (i in 0..255) {
            acc += hist[i]
            if (!foundLo && acc >= loTarget) {
                lo = i
                foundLo = true
            }
            if (acc >= hiTarget) {
                hi = i
                break
            }
        }
        return lo to hi
    }
}
