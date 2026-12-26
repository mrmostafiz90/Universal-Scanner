package com.example.ui.viewmodel

import android.graphics.Bitmap
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewModelScope
import com.example.core.AppContainer
import com.example.data.local.DocumentEntity
import com.example.data.local.PageEntity
import com.example.data.model.CropQuad
import com.example.data.model.FilterType
import com.example.data.model.ImageAdjustments
import com.example.data.model.PdfExportOptions
import com.example.scanner.DocumentEdgeDetector
import com.example.scanner.ImageProcessor
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json

data class PageEditorUiState(
    val currentPageIndex: Int = 0,
    val workingAdjustments: ImageAdjustments = ImageAdjustments(),
    val previewBitmap: Bitmap? = null,
    val originalPreviewBitmap: Bitmap? = null,
    val cropperSourceBitmap: Bitmap? = null,
    val filterThumbnails: Map<FilterType, Bitmap> = emptyMap(),
    val isProcessing: Boolean = false,
    val isCropMode: Boolean = false,
    val isShowingOriginal: Boolean = false,
    val isDirty: Boolean = false,
    val message: String? = null
)

class PageEditorViewModel(
    private val docId: String,
    initialPageIndex: Int,
    private val container: AppContainer
) : ViewModel() {

    private val repo = container.documentRepository
    private val json = Json { ignoreUnknownKeys = true }

    val document: StateFlow<DocumentEntity?> = repo.observeDocument(docId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), null)

    val pages: StateFlow<List<PageEntity>> = repo.observePages(docId)
        .stateIn(viewModelScope, SharingStarted.WhileSubscribed(5000), emptyList())

    private val _uiState = MutableStateFlow(PageEditorUiState(currentPageIndex = initialPageIndex))
    val uiState: StateFlow<PageEditorUiState> = _uiState.asStateFlow()

    private var previewJob: Job? = null
    private var thumbJob: Job? = null
    private var loadedPageId: String? = null
    private var rawCropperBitmap: Bitmap? = null
    private var rawPreviewBitmap: Bitmap? = null

    fun onPagesUpdated(pageList: List<PageEntity>) {
        if (pageList.isEmpty()) return
        val safeIdx = _uiState.value.currentPageIndex.coerceIn(0, pageList.lastIndex)
        val page = pageList[safeIdx]
        if (page.id != loadedPageId) {
            loadPage(safeIdx, page)
        }
    }

    fun selectPage(index: Int, pageList: List<PageEntity>) {
        if (index !in pageList.indices) return
        val prevPage = pageList.getOrNull(_uiState.value.currentPageIndex)
        if (prevPage != null && _uiState.value.isDirty) {
            val adjToSave = _uiState.value.workingAdjustments
            viewModelScope.launch { repo.updatePageAdjustments(prevPage, adjToSave) }
        }
        loadPage(index, pageList[index])
    }

    private fun loadPage(index: Int, page: PageEntity) {
        loadedPageId = page.id
        rawPreviewBitmap = null
        val adj = runCatching { json.decodeFromString<ImageAdjustments>(page.adjustmentsJson) }
            .getOrDefault(ImageAdjustments())
        _uiState.update {
            it.copy(
                currentPageIndex = index,
                workingAdjustments = adj,
                isCropMode = false,
                isDirty = false,
                cropperSourceBitmap = null
            )
        }
        loadCropperSource(page, adj.rotationDegrees)
        renderPreview(page, adj, debounceMs = 0L)
        generateFilterStrip(page, adj)
    }

    private fun loadCropperSource(page: PageEntity, rotationDegrees: Int) {
        rawCropperBitmap = null
        viewModelScope.launch(Dispatchers.IO) {
            val bmp = ImageProcessor.decodeSampledBitmap(page.originalImagePath, 1400)
            if (loadedPageId == page.id) {
                rawCropperBitmap = bmp
                val oriented = bmp?.let {
                    withContext(Dispatchers.Default) {
                        ImageProcessor.rotateBitmap(it, rotationDegrees, recycleInput = false)
                    }
                }
                _uiState.update { it.copy(cropperSourceBitmap = oriented) }
            } else {
                bmp?.recycle()
            }
        }
    }

    private fun updateCropperRotation(rotationDegrees: Int) {
        val raw = rawCropperBitmap ?: return
        val expectedPageId = loadedPageId
        viewModelScope.launch(Dispatchers.Default) {
            val oriented = ImageProcessor.rotateBitmap(raw, rotationDegrees, recycleInput = false)
            if (loadedPageId == expectedPageId) {
                _uiState.update { it.copy(cropperSourceBitmap = oriented) }
            } else {
                if (oriented !== raw) oriented.recycle()
            }
        }
    }

    private fun renderPreview(page: PageEntity, adj: ImageAdjustments, debounceMs: Long = 55L) {
        previewJob?.cancel()
        previewJob = viewModelScope.launch {
            if (debounceMs > 0L) delay(debounceMs)
            _uiState.update { it.copy(isProcessing = true) }
            val (procBmp, origBmp) = withContext(Dispatchers.Default) {
                val cached = if (loadedPageId == page.id) rawPreviewBitmap else null
                val raw = cached ?: ImageProcessor.decodeSampledBitmap(page.originalImagePath, 1400)?.also { decoded ->
                    if (loadedPageId == page.id) rawPreviewBitmap = decoded
                } ?: return@withContext null to null
                val processed = ImageProcessor.applyAdjustments(raw, adj, 1400)
                // Match warp AND rotation so before/after hold compares pixel-for-pixel
                val warpedOrig = if (adj.cropQuad.isFullFrame()) {
                    raw
                } else {
                    ImageProcessor.perspectiveWarp(raw, adj.cropQuad, 1400)
                }
                val rotatedOrig = ImageProcessor.rotateBitmap(
                    warpedOrig,
                    adj.rotationDegrees,
                    recycleInput = warpedOrig !== raw
                )
                processed to rotatedOrig
            }
            if (loadedPageId == page.id) {
                _uiState.update {
                    it.copy(
                        previewBitmap = procBmp,
                        originalPreviewBitmap = origBmp,
                        isProcessing = false
                    )
                }
            }
        }
    }

    private fun generateFilterStrip(page: PageEntity, baseAdj: ImageAdjustments) {
        thumbJob?.cancel()
        thumbJob = viewModelScope.launch(Dispatchers.Default) {
            val tiny = ImageProcessor.decodeSampledBitmap(page.originalImagePath, 180) ?: return@launch
            val map = linkedMapOf<FilterType, Bitmap>()
            FilterType.entries.forEach { ft ->
                val thumbAdj = baseAdj.copy(filterType = ft, intensity = 1f)
                map[ft] = ImageProcessor.applyAdjustments(tiny, thumbAdj, 180)
            }
            tiny.recycle()
            if (loadedPageId == page.id) {
                _uiState.update { it.copy(filterThumbnails = map) }
            } else {
                map.values.forEach { it.recycle() }
            }
        }
    }

    fun updateAdjustments(
        page: PageEntity,
        debounceMs: Long = 55L,
        transform: (ImageAdjustments) -> ImageAdjustments
    ) {
        val next = transform(_uiState.value.workingAdjustments)
        val rotationChanged = next.rotationDegrees != _uiState.value.workingAdjustments.rotationDegrees
        val cropChanged = next.cropQuad != _uiState.value.workingAdjustments.cropQuad
        _uiState.update { it.copy(workingAdjustments = next, isDirty = true) }
        renderPreview(page, next, debounceMs = debounceMs)
        if (rotationChanged) {
            updateCropperRotation(next.rotationDegrees)
        }
        if (rotationChanged || cropChanged) {
            generateFilterStrip(page, next)
        }
    }

    fun rotate90(page: PageEntity) {
        updateAdjustments(page, debounceMs = 0L) { it.copy(rotationDegrees = (it.rotationDegrees + 90) % 360) }
    }

    fun toggleCropMode(enabled: Boolean) {
        _uiState.update { it.copy(isCropMode = enabled) }
    }

    fun setCropQuad(page: PageEntity, quad: CropQuad) {
        val ordered = DocumentEdgeDetector.orderQuadClockwise(quad)
        updateAdjustments(page, debounceMs = 0L) { it.copy(cropQuad = ordered) }
    }

    fun autoDetectCrop(page: PageEntity, notFoundMessage: String? = null) {
        viewModelScope.launch(Dispatchers.Default) {
            val raw = ImageProcessor.decodeSampledBitmap(page.originalImagePath, 900) ?: return@launch
            val res = DocumentEdgeDetector.detectFromBitmap(raw, targetWidth = 280)
            raw.recycle()
            if (res.isDocumentDetected) {
                updateAdjustments(page, debounceMs = 0L) { it.copy(cropQuad = res.quad) }
            } else {
                updateAdjustments(page, debounceMs = 0L) { it.copy(cropQuad = CropQuad()) }
                if (!notFoundMessage.isNullOrBlank()) {
                    _uiState.update { it.copy(message = notFoundMessage) }
                }
            }
        }
    }

    fun setShowingOriginal(show: Boolean) {
        _uiState.update { it.copy(isShowingOriginal = show) }
    }

    fun saveIfDirtyAndRun(page: PageEntity?, action: () -> Unit) {
        if (page == null || !_uiState.value.isDirty) {
            action()
            return
        }
        val adj = _uiState.value.workingAdjustments
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true) }
            repo.updatePageAdjustments(page, adj)
            _uiState.update { it.copy(isProcessing = false, isDirty = false) }
            action()
        }
    }

    fun saveCurrentPageEdits(page: PageEntity, onSaved: () -> Unit = {}) {
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true) }
            val res = repo.updatePageAdjustments(page, _uiState.value.workingAdjustments)
            _uiState.update { it.copy(isProcessing = false, isDirty = false) }
            res.onSuccess { onSaved() }
                .onFailure { err -> _uiState.update { it.copy(message = err.message) } }
        }
    }

    fun applyFilterToAllPages(pages: List<PageEntity>, doneMessage: String) {
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true) }
            val currentAdj = _uiState.value.workingAdjustments
            pages.forEach { p ->
                val pAdj = runCatching { json.decodeFromString<ImageAdjustments>(p.adjustmentsJson) }
                    .getOrDefault(ImageAdjustments())
                val merged = currentAdj.copy(
                    cropQuad = if (p.id == loadedPageId) currentAdj.cropQuad else pAdj.cropQuad,
                    rotationDegrees = if (p.id == loadedPageId) currentAdj.rotationDegrees else pAdj.rotationDegrees
                )
                repo.updatePageAdjustments(p, merged)
            }
            _uiState.update { it.copy(isProcessing = false, isDirty = false, message = doneMessage) }
        }
    }

    fun deletePage(page: PageEntity) {
        viewModelScope.launch {
            repo.deletePageFromDocument(page)
            loadedPageId = null
            _uiState.update { it.copy(currentPageIndex = (it.currentPageIndex - 1).coerceAtLeast(0), isDirty = false) }
        }
    }

    fun movePage(pages: List<PageEntity>, fromIdx: Int, toIdx: Int) {
        if (fromIdx !in pages.indices || toIdx !in pages.indices) return
        val mutable = pages.toMutableList()
        val item = mutable.removeAt(fromIdx)
        mutable.add(toIdx, item)
        viewModelScope.launch {
            repo.reorderPages(docId, mutable)
            _uiState.update { it.copy(currentPageIndex = toIdx) }
        }
    }

    fun exportPdf(
        currentPage: PageEntity?,
        options: PdfExportOptions,
        onExported: (String) -> Unit
    ) {
        viewModelScope.launch {
            _uiState.update { it.copy(isProcessing = true) }
            if (currentPage != null) {
                repo.updatePageAdjustments(currentPage, _uiState.value.workingAdjustments)
            }
            val res = repo.rebuildPdfForDocument(docId, options)
            _uiState.update { it.copy(isProcessing = false, isDirty = false) }
            res.onSuccess { onExported(it.id) }
                .onFailure { err -> _uiState.update { it.copy(message = err.message) } }
        }
    }

    fun consumeMessage() = _uiState.update { it.copy(message = null) }

    class Factory(
        private val docId: String,
        private val initialPageIndex: Int,
        private val container: AppContainer
    ) : ViewModelProvider.Factory {
        @Suppress("UNCHECKED_CAST")
        override fun <T : ViewModel> create(modelClass: Class<T>): T {
            return PageEditorViewModel(docId, initialPageIndex, container) as T
        }
    }
}
