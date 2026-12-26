package com.example.ocr

import android.content.Context
import android.graphics.Bitmap
import com.example.core.FileStorageManager
import com.example.data.model.ImageAdjustments
import com.example.data.model.OcrLanguage
import com.example.data.model.OcrModelStatus
import com.example.scanner.ImageProcessor
import com.googlecode.tesseract.android.TessBaseAPI
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.File
import java.io.FileOutputStream
import java.util.concurrent.TimeUnit

class TesseractOcrEngine(
    private val context: Context,
    private val storage: FileStorageManager
) {
    private val json = Json { ignoreUnknownKeys = true }
    private val httpClient = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(45, TimeUnit.SECONDS)
        .build()

    private val downloadableLanguages = listOf(
        Triple("eng", "English (eng)", true),
        Triple("ben", "Bengali / বাংলা (ben)", true),
        Triple("hin", "Hindi / हिन्दी (hin)", false),
        Triple("ara", "Arabic / العربية (ara)", false)
    )

    suspend fun ensureBundledModelsExtracted() = withContext(Dispatchers.IO) {
        val dir = storage.tessdataDir
        if (!dir.exists()) dir.mkdirs()

        listOf("eng.traineddata", "ben.traineddata").forEach { fileName ->
            val target = File(dir, fileName)
            if (!target.exists() || target.length() < 10_000L) {
                runCatching {
                    context.assets.open("tessdata/$fileName").use { input ->
                        FileOutputStream(target).use { output ->
                            input.copyTo(output)
                        }
                    }
                }
            }
        }
    }

    suspend fun getModelStatuses(): List<OcrModelStatus> = withContext(Dispatchers.IO) {
        ensureBundledModelsExtracted()
        downloadableLanguages.map { (code, name, bundled) ->
            val file = File(storage.tessdataDir, "$code.traineddata")
            OcrModelStatus(
                code = code,
                displayName = name,
                isInstalled = file.exists() && file.length() > 10_000L,
                sizeBytes = if (file.exists()) file.length() else 0L,
                isBundled = bundled
            )
        }
    }

    suspend fun downloadLanguageModel(
        code: String,
        onProgress: (Float) -> Unit
    ): Result<Unit> = withContext(Dispatchers.IO) {
        runCatching {
            val url = "https://github.com/tesseract-ocr/tessdata_fast/raw/main/$code.traineddata"
            val req = Request.Builder().url(url).build()
            val target = File(storage.tessdataDir, "$code.traineddata")
            val tmp = File(storage.tessdataDir, "$code.traineddata.tmp")
            httpClient.newCall(req).execute().use { resp ->
                if (!resp.isSuccessful) error("HTTP ${resp.code}")
                val body = resp.body ?: error("Empty response")
                val total = body.contentLength().coerceAtLeast(1L)
                body.byteStream().use { input ->
                    FileOutputStream(tmp).use { output ->
                        val buf = ByteArray(8192)
                        var copied = 0L
                        while (true) {
                            if (!isActive) error("Cancelled")
                            val read = input.read(buf)
                            if (read <= 0) break
                            output.write(buf, 0, read)
                            copied += read
                            onProgress((copied.toFloat() / total).coerceIn(0f, 1f))
                        }
                    }
                }
            }
            if (target.exists()) target.delete()
            tmp.renameTo(target)
            Unit
        }
    }

    suspend fun deleteLanguageModel(code: String) = withContext(Dispatchers.IO) {
        if (code == "eng" || code == "ben") return@withContext // Keep core offline models safe
        File(storage.tessdataDir, "$code.traineddata").delete()
    }

    /**
     * Recognizes text from the cleanest possible source: applies only crop + rotation
     * from [adjustmentsJson] to [originalImagePath] (avoiding double-filtering artifacts
     * that break thin Bengali matras/conjuncts), then runs dedicated OCR preprocessing.
     */
    suspend fun recognizeTextFromPage(
        originalImagePath: String,
        processedImagePath: String,
        adjustmentsJson: String,
        language: OcrLanguage
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            ensureBundledModelsExtracted()
            verifyLanguagePacks(language)

            val origExists = File(originalImagePath).exists()
            val raw = if (origExists) {
                val base = ImageProcessor.decodeSampledBitmap(originalImagePath, maxLongEdge = 2400)
                    ?: error("Could not decode original page image")
                val adj = runCatching { json.decodeFromString<ImageAdjustments>(adjustmentsJson) }
                    .getOrDefault(ImageAdjustments())
                val warped = if (adj.cropQuad.isFullFrame()) {
                    base
                } else {
                    ImageProcessor.perspectiveWarp(base, adj.cropQuad, 2400).also {
                        if (it !== base) base.recycle()
                    }
                }
                ImageProcessor.rotateBitmap(warped, adj.rotationDegrees, recycleInput = true)
            } else {
                ImageProcessor.decodeSampledBitmap(processedImagePath, maxLongEdge = 2400)
                    ?: error("Could not decode image for OCR")
            }

            val prepped = ImageProcessor.prepareForOcr(raw, maxLongEdge = 2400)
            if (prepped !== raw) raw.recycle()

            val recognized = try {
                runTessApi(prepped, language.tessCode)
            } finally {
                prepped.recycle()
            }
            recognized.trim()
        }
    }

    suspend fun recognizeTextFromFile(
        imagePath: String,
        language: OcrLanguage
    ): Result<String> = withContext(Dispatchers.Default) {
        runCatching {
            ensureBundledModelsExtracted()
            verifyLanguagePacks(language)

            val raw = ImageProcessor.decodeSampledBitmap(imagePath, maxLongEdge = 2400)
                ?: error("Could not decode image for OCR")

            val prepped = ImageProcessor.prepareForOcr(raw, maxLongEdge = 2400)
            if (prepped !== raw) raw.recycle()

            val recognized = try {
                runTessApi(prepped, language.tessCode)
            } finally {
                prepped.recycle()
            }
            recognized.trim()
        }
    }

    private fun verifyLanguagePacks(language: OcrLanguage) {
        val requiredCodes = language.tessCode.split("+")
        for (code in requiredCodes) {
            val modelFile = File(storage.tessdataDir, "$code.traineddata")
            if (!modelFile.exists() || modelFile.length() < 10_000L) {
                error("OCR language pack '$code' is not downloaded.")
            }
        }
    }

    private fun runTessApi(bitmap: Bitmap, tessCode: String): String {
        val tess = TessBaseAPI()
        return try {
            val initialized = tess.init(
                context.filesDir.absolutePath,
                tessCode,
                TessBaseAPI.OEM_LSTM_ONLY
            )
            if (!initialized) {
                // Fallback to default engine mode if LSTM init fails
                if (!tess.init(context.filesDir.absolutePath, tessCode)) {
                    error("Failed to initialize Tesseract for $tessCode")
                }
            }
            tess.setVariable("user_defined_dpi", "300")
            tess.setVariable("preserve_interword_spaces", "1")
            tess.pageSegMode = TessBaseAPI.PageSegMode.PSM_AUTO
            tess.setImage(bitmap)
            tess.utF8Text ?: ""
        } finally {
            tess.recycle()
        }
    }
}
