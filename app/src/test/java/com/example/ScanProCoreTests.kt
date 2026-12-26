package com.example

import android.graphics.Bitmap
import android.graphics.Color
import com.example.core.FileStorageManager
import com.example.data.model.CropQuad
import com.example.data.model.FilterType
import com.example.data.model.ImageAdjustments
import com.example.data.model.NormalizedPoint
import com.example.localization.BengaliStrings
import com.example.localization.EnglishStrings
import com.example.scanner.DocumentEdgeDetector
import com.example.scanner.ImageProcessor
import com.example.security.SecurityManager
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class ScanProCoreTests {

    @Test
    fun testLocalizationBilingualCompleteness() {
        assertEquals("ScanPro PDF", EnglishStrings.appName)
        assertEquals("ScanPro PDF", BengaliStrings.appName)
        assertTrue(BengaliStrings.navHome.any { it.code in 0x0980..0x09FF })
        assertTrue(BengaliStrings.homeScanNow.any { it.code in 0x0980..0x09FF })
        FilterType.entries.forEach { ft ->
            assertTrue(EnglishStrings.filterName(ft).isNotBlank())
            assertTrue(BengaliStrings.filterName(ft).isNotBlank())
        }
    }

    @Test
    fun testSecurityPinHashingAndVerification() {
        val sec = SecurityManager()
        val (hash, salt) = sec.hashPin("4829")
        assertTrue(sec.verifyPin("4829", hash, salt))
        assertFalse(sec.verifyPin("0000", hash, salt))
    }

    @Test
    fun testDocumentEdgeDetectionAndPerspectiveWarp() {
        val bmp = Bitmap.createBitmap(200, 280, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.DKGRAY)
        for (y in 30 until 250) {
            for (x in 25 until 175) {
                bmp.setPixel(x, y, Color.WHITE)
            }
        }
        val edgeRes = DocumentEdgeDetector.detectFromBitmap(bmp)
        assertTrue(edgeRes.isDocumentDetected)

        val warped = ImageProcessor.perspectiveWarp(
            bmp,
            CropQuad(
                NormalizedPoint(0.12f, 0.10f),
                NormalizedPoint(0.88f, 0.10f),
                NormalizedPoint(0.88f, 0.90f),
                NormalizedPoint(0.12f, 0.90f)
            )
        )
        assertTrue(warped.width > 100)
        assertTrue(warped.height > 100)
    }

    @Test
    fun testAll16ImageFiltersExecuteCleanly() {
        val src = Bitmap.createBitmap(120, 160, Bitmap.Config.ARGB_8888)
        src.eraseColor(Color.LTGRAY)
        FilterType.entries.forEach { filter ->
            val out = ImageProcessor.applyAdjustments(
                src,
                ImageAdjustments(filterType = filter, intensity = 1f, rotationDegrees = 90)
            )
            assertNotNull(out)
            assertEquals(160, out.width)
            assertEquals(120, out.height)
            out.recycle()
        }
        src.recycle()
    }

    @Test
    fun testEdgeDetectorRejectsNoiseAndDetectsTiltedPaper() {
        val w = 240
        val h = 320
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Dark desk background with small bright noise dot
        bmp.eraseColor(Color.rgb(50, 55, 62))
        for (y in 8..16) {
            for (x in 8..16) bmp.setPixel(x, y, Color.WHITE)
        }
        // Bright document sheet with slightly uneven shadow gradient
        for (y in 44 until 276) {
            val inset = ((y - 44) * 0.04f).toInt()
            for (x in (34 + inset) until (208 - inset)) {
                val shade = (242 - ((y - 44) * 40 / 232)).coerceIn(180, 245)
                bmp.setPixel(x, y, Color.rgb(shade, shade, shade))
            }
        }
        // Draw dark text bars inside document so interior gradients don't hijack corners
        for (row in listOf(80, 110, 140, 170, 210)) {
            for (y in row until row + 6) {
                for (x in 55 until 185) bmp.setPixel(x, y, Color.rgb(25, 25, 25))
            }
        }

        val res = DocumentEdgeDetector.detectFromBitmap(bmp, targetWidth = 220)
        assertTrue(res.isDocumentDetected)
        assertTrue(res.confidence >= 0.45f)
        assertTrue(DocumentEdgeDetector.isValidDocumentQuad(res.quad))
        // Corners should sit close to document boundaries (ignoring the 8..16 noise spot)
        assertTrue(res.quad.topLeft.x in 0.08f..0.24f)
        assertTrue(res.quad.topLeft.y in 0.08f..0.24f)
        assertTrue(res.quad.bottomRight.x in 0.76f..0.94f)
        assertTrue(res.quad.bottomRight.y in 0.76f..0.94f)
        bmp.recycle()
    }

    @Test
    fun testShadowRemovalAndSauvolaBwKeepTextCrisp() {
        val w = 200
        val h = 240
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Left half brightly lit paper (235), right half shadowed paper (125)
        for (y in 0 until h) {
            for (x in 0 until w) {
                val bg = if (x < w / 2) 235 else 125
                bmp.setPixel(x, y, Color.rgb(bg, bg, bg))
            }
        }
        // Dark ink stripe in both bright & shadowed regions
        for (y in 100 until 118) {
            for (x in 20 until 180) bmp.setPixel(x, y, Color.rgb(20, 20, 20))
        }

        val clear = ImageProcessor.applyAdjustments(bmp, ImageAdjustments(filterType = FilterType.DOCUMENT_CLEAR))
        val brightPaperLum = Color.red(clear.getPixel(40, 40))
        val shadowedPaperLum = Color.red(clear.getPixel(160, 40))
        val shadowedInkLum = Color.red(clear.getPixel(150, 108))
        assertTrue("Shadowed paper should be brightened: $shadowedPaperLum", shadowedPaperLum > 200)
        assertTrue("Paper should remain uniform: bright=$brightPaperLum shadow=$shadowedPaperLum", kotlin.math.abs(brightPaperLum - shadowedPaperLum) < 40)
        assertTrue("Ink in shadow must stay dark: $shadowedInkLum", shadowedInkLum < 95)

        val bw = ImageProcessor.applyAdjustments(bmp, ImageAdjustments(filterType = FilterType.BLACK_WHITE))
        assertTrue("Sauvola shadowed paper must be white", Color.red(bw.getPixel(160, 40)) > 230)
        assertTrue("Sauvola shadowed ink must be black", Color.red(bw.getPixel(150, 108)) < 40)

        val ocrReady = ImageProcessor.prepareForOcr(bmp)
        assertTrue("OCR prep must add quiet white border padding", ocrReady.width > bmp.width && ocrReady.height > bmp.height)

        clear.recycle()
        bw.recycle()
        ocrReady.recycle()
        bmp.recycle()
    }

    @Test
    fun testQuadOrderingAndSmoothing() {
        val scrambled = CropQuad(
            topLeft = NormalizedPoint(0.9f, 0.9f),
            topRight = NormalizedPoint(0.1f, 0.8f),
            bottomRight = NormalizedPoint(0.15f, 0.12f),
            bottomLeft = NormalizedPoint(0.88f, 0.1f)
        )
        val ordered = DocumentEdgeDetector.orderQuadClockwise(scrambled)
        assertEquals(0.15f, ordered.topLeft.x, 0.01f)
        assertEquals(0.88f, ordered.topRight.x, 0.01f)
        assertEquals(0.9f, ordered.bottomRight.x, 0.01f)
        assertEquals(0.1f, ordered.bottomLeft.x, 0.01f)

        val smoothed = DocumentEdgeDetector.smoothQuad(DocumentEdgeDetector.defaultInsetQuad(), ordered, alpha = 0.5f)
        assertTrue(smoothed.topLeft.x > 0.08f && smoothed.topLeft.x < 0.15f)
    }

    @Test
    fun testQuadRotationRoundTrip() {
        val q = CropQuad(
            topLeft = NormalizedPoint(0.12f, 0.18f),
            topRight = NormalizedPoint(0.84f, 0.14f),
            bottomRight = NormalizedPoint(0.90f, 0.86f),
            bottomLeft = NormalizedPoint(0.16f, 0.82f)
        )
        listOf(0, 90, 180, 270).forEach { deg ->
            val rot = DocumentEdgeDetector.rotateQuadCw(q, deg)
            val back = DocumentEdgeDetector.rotateQuadCcw(rot, deg)
            assertEquals("deg=$deg tl.x", q.topLeft.x, back.topLeft.x, 0.001f)
            assertEquals("deg=$deg tl.y", q.topLeft.y, back.topLeft.y, 0.001f)
            assertEquals("deg=$deg tr.x", q.topRight.x, back.topRight.x, 0.001f)
            assertEquals("deg=$deg br.y", q.bottomRight.y, back.bottomRight.y, 0.001f)
            assertEquals("deg=$deg bl.x", q.bottomLeft.x, back.bottomLeft.x, 0.001f)
        }
    }

    @Test
    fun testEdgeDetectorReturnsFullFrameWhenNoDocument() {
        val bmp = Bitmap.createBitmap(200, 260, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(125, 128, 130))
        val res = DocumentEdgeDetector.detectFromBitmap(bmp)
        assertFalse("Uniform grey frame should not trigger detection", res.isDocumentDetected)
        assertTrue("Fallback quad must preserve full frame instead of slicing 8%", res.quad.isFullFrame())
        bmp.recycle()
    }

    @Test
    fun testDarkBannerNotBlownOutByDocumentClear() {
        val bmp = Bitmap.createBitmap(220, 280, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.rgb(240, 240, 240))
        // Large dark header banner / ID photo region
        for (y in 20 until 95) {
            for (x in 20 until 200) {
                bmp.setPixel(x, y, Color.rgb(42, 48, 56))
            }
        }
        val clear = ImageProcessor.applyAdjustments(bmp, ImageAdjustments(filterType = FilterType.DOCUMENT_CLEAR))
        val bannerLum = Color.red(clear.getPixel(110, 55))
        val paperLum = Color.red(clear.getPixel(110, 180))
        assertTrue("Large dark banner must stay dark (not blown out): $bannerLum", bannerLum < 120)
        assertTrue("White paper must stay bright: $paperLum", paperLum > 225)
        clear.recycle()
        bmp.recycle()
    }

    @Test
    fun testSanitizeFileNameHandlesUnsafePathsAndPreservesBengali() {
        assertEquals("document", FileStorageManager.sanitizeFileName("   ///..::  "))
        assertEquals("report_2025", FileStorageManager.sanitizeFileName("report/2025*?\"<>|"))
        val bengali = FileStorageManager.sanitizeFileName("আমার ডকুমেন্ট/০১")
        assertTrue("Bengali letters should remain intact: $bengali", bengali.any { it.code in 0x0980..0x09FF })
        assertFalse("Slashes must be removed: $bengali", bengali.contains('/'))
        val longName = FileStorageManager.sanitizeFileName("a".repeat(150))
        assertTrue("Sanitized filename must be capped <= 80 chars: ${longName.length}", longName.length <= 80)
    }

    @Test
    fun testWarmLightingWhiteBalanceAndFloatRotation() {
        val w = 200
        val h = 240
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Warm indoor yellow paper cast (R=228, G=206, B=160 -> R-B = 68)
        bmp.eraseColor(Color.rgb(228, 206, 160))
        for (y in 105 until 120) {
            for (x in 25 until 175) bmp.setPixel(x, y, Color.rgb(30, 26, 20))
        }

        val clear = ImageProcessor.applyAdjustments(bmp, ImageAdjustments(filterType = FilterType.DOCUMENT_CLEAR))
        val p = clear.getPixel(40, 40)
        val castAfter = kotlin.math.abs(Color.red(p) - Color.blue(p))
        assertTrue("Warm yellow cast (68) must be reduced on paper: after=$castAfter r=${Color.red(p)} b=${Color.blue(p)}", castAfter < 35)
        assertTrue("Paper should become bright white: lum=${Color.red(p)}", Color.red(p) > 215)
        val ink = clear.getPixel(100, 112)
        assertTrue("Dark ink must remain dark: ${Color.red(ink)}", Color.red(ink) < 95)

        val rotated = ImageProcessor.rotateBitmapFloat(bmp, 18f)
        assertTrue("Arbitrary rotation should expand bounding box", rotated.width > bmp.width && rotated.height > bmp.height)

        clear.recycle()
        rotated.recycle()
        bmp.recycle()
    }

    @Test
    fun testLowContrastPaperDetected() {
        val w = 220
        val h = 300
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        // Soft light desk (168) with bright cream paper (218) — delta ~50
        bmp.eraseColor(Color.rgb(165, 162, 158))
        for (y in 36 until 264) {
            for (x in 28 until 192) bmp.setPixel(x, y, Color.rgb(218, 218, 215))
        }
        val res = DocumentEdgeDetector.detectFromBitmap(bmp, targetWidth = 220)
        assertTrue("Low-contrast paper on light desk should be detected", res.isDocumentDetected)
        bmp.recycle()
    }
}
