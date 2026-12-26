package com.example

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import com.example.core.FileStorageManager
import com.example.data.local.ScanProDatabase
import com.example.data.model.FilterType
import com.example.data.model.ImageAdjustments
import com.example.data.model.PdfExportOptions
import com.example.data.preferences.SettingsRepository
import com.example.data.repository.DocumentRepository
import com.example.localization.AppLanguage
import com.example.pdf.PdfEngine
import com.example.security.SecurityManager
import com.tom_roush.pdfbox.android.PDFBoxResourceLoader
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class DocumentRepositoryRobolectricTest {

    private lateinit var context: Context
    private lateinit var db: ScanProDatabase
    private lateinit var storage: FileStorageManager
    private lateinit var repo: DocumentRepository

    @Before
    fun setup() {
        context = ApplicationProvider.getApplicationContext()
        PDFBoxResourceLoader.init(context)
        db = Room.inMemoryDatabaseBuilder(context, ScanProDatabase::class.java)
            .allowMainThreadQueries()
            .build()
        storage = FileStorageManager(context)
        val pdfEngine = PdfEngine(context, storage)
        val security = SecurityManager()
        repo = DocumentRepository(
            context = context,
            documentDao = db.documentDao(),
            folderDao = db.folderDao(),
            pageDao = db.pageDao(),
            signatureDao = db.signatureDao(),
            backupHistoryDao = db.backupHistoryDao(),
            activityLogDao = db.activityLogDao(),
            storage = storage,
            pdfEngine = pdfEngine,
            security = security
        )
    }

    @After
    fun teardown() {
        db.close()
    }

    @Test
    fun testFolderDocumentLifecycleAndOcrSearch() = runTest {
        // Create & rename folder
        val folder = repo.createFolder("Invoices")
        repo.renameFolder(folder.id, "Tax Invoices")
        val folders = repo.allFolders.first()
        assertEquals(1, folders.size)
        assertEquals("Tax Invoices", folders.first().name)

        // Create scanned image file
        val srcFile = File(context.cacheDir, "repo_scan_1.jpg")
        val bmp = Bitmap.createBitmap(220, 300, Bitmap.Config.ARGB_8888)
        bmp.eraseColor(Color.WHITE)
        storage.saveBitmapAtomic(bmp, srcFile, Bitmap.CompressFormat.JPEG, 90)
        bmp.recycle()

        // Create document
        val doc = repo.createDocumentFromCapturedImages(
            title = "Utility Bill",
            sourceFiles = listOf(srcFile),
            defaultAdjustments = ImageAdjustments(filterType = FilterType.DOCUMENT_CLEAR),
            autoCrop = false,
            exportOptions = PdfExportOptions(title = "Utility Bill"),
            folderId = folder.id,
            encryptLocal = false
        ).getOrThrow()

        assertEquals(1, doc.pageCount)
        assertNotNull(doc.pdfPath)
        assertTrue(File(doc.pdfPath!!).exists())

        // Save OCR text and verify summary update
        val pages = repo.getPagesOnce(doc.id)
        assertEquals(1, pages.size)
        repo.saveOcrForPage(pages.first(), "বিদ্যুৎ বিল Invoice 2025")
        val reloaded = repo.getDocumentById(doc.id)!!
        assertTrue(reloaded.ocrSummaryText.contains("বিদ্যুৎ বিল"))

        // Favorite, Star, Soft Delete & Restore
        repo.toggleFavorite(reloaded)
        repo.toggleStarred(reloaded)
        repo.softDelete(listOf(doc.id))
        assertEquals(0, repo.activeDocuments.first().size)
        assertEquals(1, repo.deletedDocuments.first().size)

        repo.restore(listOf(doc.id))
        assertEquals(1, repo.activeDocuments.first().size)
        assertEquals(0, repo.deletedDocuments.first().size)
    }

    @Test
    fun testSettingsExportAndImportRoundTrip() = runTest {
        val settingsRepo = SettingsRepository(context)
        settingsRepo.setLanguage(AppLanguage.BENGALI)
        settingsRepo.setDefaultQuality(90)
        settingsRepo.setAutoCrop(false)

        val snapshotJson = settingsRepo.exportSettingsJson()
        settingsRepo.setLanguage(AppLanguage.ENGLISH)
        settingsRepo.setDefaultQuality(60)

        assertTrue(settingsRepo.importSettingsJson(snapshotJson))
        val restored = settingsRepo.settingsFlow.first()
        assertEquals(AppLanguage.BENGALI, restored.language)
        assertEquals(90, restored.defaultQuality)
        assertEquals(false, restored.autoCrop)
    }

    @Test
    fun testProtectedPdfFallbackPageCountAndPageLifecycle() = runTest {
        // 1. Registering a protected PDF preserves fallbackPageCount (does not show 0 pages)
        val srcImg = File(context.cacheDir, "life_p1.jpg")
        val srcImg2 = File(context.cacheDir, "life_p2.jpg")
        listOf(srcImg to Color.WHITE, srcImg2 to Color.LTGRAY).forEach { (f, c) ->
            val b = Bitmap.createBitmap(180, 240, Bitmap.Config.ARGB_8888)
            b.eraseColor(c)
            storage.saveBitmapAtomic(b, f, Bitmap.CompressFormat.JPEG, 88)
            b.recycle()
        }

        val fakeProtected = File(context.cacheDir, "locked_3p.pdf")
        fakeProtected.writeBytes(byteArrayOf(1, 2, 3, 4, 5))
        val lockedDoc = repo.registerGeneratedPdfDocument(
            title = "Locked 3p",
            pdfFile = fakeProtected,
            folderId = null,
            isPasswordProtected = true,
            fallbackPageCount = 3
        )
        assertEquals(3, lockedDoc.pageCount)
        assertTrue(lockedDoc.isPdfPasswordProtected)

        // 2. Two-page doc: reorder updates thumbnailPath & ocrSummaryText
        val doc = repo.createDocumentFromCapturedImages(
            title = "Multi Page",
            sourceFiles = listOf(srcImg, srcImg2),
            defaultAdjustments = ImageAdjustments(),
            autoCrop = false,
            exportOptions = PdfExportOptions(title = "Multi Page"),
            folderId = null,
            encryptLocal = false
        ).getOrThrow()
        val initialPages = repo.getPagesOnce(doc.id)
        assertEquals(2, initialPages.size)
        repo.saveOcrForPage(initialPages[0], "FIRST_PAGE_TEXT")
        repo.saveOcrForPage(initialPages[1], "SECOND_PAGE_TEXT")

        val beforeReorder = repo.getDocumentById(doc.id)!!
        val originalThumb = beforeReorder.thumbnailPath

        val reloadedPages = repo.getPagesOnce(doc.id)
        repo.reorderPages(doc.id, listOf(reloadedPages[1], reloadedPages[0]))
        val afterReorder = repo.getDocumentById(doc.id)!!
        assertTrue(
            "OCR summary order must put SECOND_PAGE_TEXT first: ${afterReorder.ocrSummaryText}",
            afterReorder.ocrSummaryText.indexOf("SECOND_PAGE_TEXT") < afterReorder.ocrSummaryText.indexOf("FIRST_PAGE_TEXT")
        )
        assertTrue(
            "Thumbnail path must update after moving page 2 to index 0",
            afterReorder.thumbnailPath != originalThumb
        )

        // 3. Deleting pages down to 0 clears thumbnail, PDF, size, and pageCount
        val toDelete = repo.getPagesOnce(doc.id)
        repo.deletePageFromDocument(toDelete[0])
        assertEquals(1, repo.getDocumentById(doc.id)!!.pageCount)

        val lastPage = repo.getPagesOnce(doc.id).single()
        val stalePdfPath = repo.getDocumentById(doc.id)!!.pdfPath
        repo.deletePageFromDocument(lastPage)
        val emptyDoc = repo.getDocumentById(doc.id)!!
        assertEquals(0, emptyDoc.pageCount)
        assertEquals(0L, emptyDoc.totalSizeBytes)
        assertEquals(null, emptyDoc.thumbnailPath)
        assertEquals("", emptyDoc.ocrSummaryText)
        assertTrue(
            "Stale PDF must be deleted when last page is removed",
            stalePdfPath == null || !File(stalePdfPath).exists()
        )
    }
}
