package com.example.ui.screens

import android.graphics.Bitmap
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.automirrored.filled.ArrowLeft
import androidx.compose.material.icons.automirrored.filled.ArrowRight
import androidx.compose.material.icons.filled.AddAPhoto
import androidx.compose.material.icons.filled.Compare
import androidx.compose.material.icons.filled.Crop
import androidx.compose.material.icons.filled.Delete
import androidx.compose.material.icons.filled.DoneAll
import androidx.compose.material.icons.filled.FilterBAndW
import androidx.compose.material.icons.filled.PictureAsPdf
import androidx.compose.material.icons.filled.RotateRight
import androidx.compose.material.icons.filled.TextSnippet
import androidx.compose.material.icons.filled.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Slider
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewmodel.compose.viewModel
import com.example.data.model.CropQuad
import com.example.data.model.FilterType
import com.example.data.model.NormalizedPoint
import com.example.localization.LocalStrings
import com.example.scanner.DocumentEdgeDetector
import com.example.ui.components.PdfExportConfigDialog
import com.example.ui.viewmodel.MainViewModel
import com.example.ui.viewmodel.PageEditorViewModel
import kotlin.math.hypot
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun PageEditorScreen(
    docId: String,
    initialPageIndex: Int,
    mainViewModel: MainViewModel,
    onBack: () -> Unit,
    onAddMorePages: (String) -> Unit,
    onOpenOcr: (String, Int) -> Unit,
    onPdfSaved: (String) -> Unit
) {
    val strings = LocalStrings.current
    val vm: PageEditorViewModel = viewModel(
        key = "editor_$docId",
        factory = PageEditorViewModel.Factory(docId, initialPageIndex, mainViewModel.container)
    )
    val doc by vm.document.collectAsStateWithLifecycle()
    val pages by vm.pages.collectAsStateWithLifecycle()
    val uiState by vm.uiState.collectAsStateWithLifecycle()
    val settings by mainViewModel.settings.collectAsStateWithLifecycle()

    val currentPage = pages.getOrNull(uiState.currentPageIndex)

    fun saveAndGoBack() {
        vm.saveIfDirtyAndRun(currentPage) { onBack() }
    }

    BackHandler(onBack = { saveAndGoBack() })

    LaunchedEffect(pages) {
        vm.onPagesUpdated(pages)
    }

    val snackbarHostState = remember { SnackbarHostState() }
    LaunchedEffect(uiState.message) {
        uiState.message?.let {
            snackbarHostState.showSnackbar(it)
            vm.consumeMessage()
        }
    }

    var activeSubPanel by remember { mutableStateOf("filters") } // "filters", "adjust", "crop"
    var showExportDialog by remember { mutableStateOf(false) }

    Scaffold(
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                title = {
                    Column {
                        Text(doc?.title ?: strings.editorTitle, maxLines = 1)
                        if (pages.isNotEmpty()) {
                            Text(
                                text = strings.editorPageOf(uiState.currentPageIndex + 1, pages.size),
                                style = MaterialTheme.typography.labelSmall,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                },
                navigationIcon = {
                    IconButton(onClick = { saveAndGoBack() }) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = strings.back)
                    }
                },
                actions = {
                    IconButton(
                        onClick = {
                            vm.saveIfDirtyAndRun(currentPage) {
                                onOpenOcr(docId, uiState.currentPageIndex)
                            }
                        },
                        modifier = Modifier.testTag("editor_ocr_btn")
                    ) {
                        Icon(Icons.Filled.TextSnippet, contentDescription = strings.editorRunOcr)
                    }
                    Button(
                        onClick = { showExportDialog = true },
                        modifier = Modifier.padding(end = 8.dp).testTag("editor_export_pdf_btn")
                    ) {
                        Icon(Icons.Filled.PictureAsPdf, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text(strings.editorExportPdf)
                    }
                }
            )
        }
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .navigationBarsPadding()
        ) {
            // Main Preview / Precision Corner Cropper Canvas
            Box(
                modifier = Modifier
                    .weight(1f)
                    .fillMaxWidth()
                    .background(MaterialTheme.colorScheme.surfaceVariant)
                    .padding(12.dp),
                contentAlignment = Alignment.Center
            ) {
                if (uiState.isCropMode && currentPage != null) {
                    val cropBmp = uiState.cropperSourceBitmap
                    if (cropBmp != null) {
                        val rot = uiState.workingAdjustments.rotationDegrees
                        val displayQuad = remember(uiState.workingAdjustments.cropQuad, rot) {
                            DocumentEdgeDetector.rotateQuadCw(uiState.workingAdjustments.cropQuad, rot)
                        }
                        InteractiveCornerCropper(
                            bitmap = cropBmp,
                            quad = displayQuad,
                            onQuadChanged = { nextDisplayQuad ->
                                val origSpace = DocumentEdgeDetector.rotateQuadCcw(nextDisplayQuad, rot)
                                vm.setCropQuad(currentPage, origSpace)
                            }
                        )
                    } else {
                        CircularProgressIndicator()
                    }
                } else {
                    val shownBmp = if (uiState.isShowingOriginal) {
                        uiState.originalPreviewBitmap ?: uiState.previewBitmap
                    } else {
                        uiState.previewBitmap
                    }

                    if (shownBmp != null) {
                        Image(
                            bitmap = shownBmp.asImageBitmap(),
                            contentDescription = strings.editorTitle,
                            contentScale = ContentScale.Fit,
                            modifier = Modifier
                                .fillMaxSize()
                                .pointerInput(Unit) {
                                    detectTapGestures(
                                        onPress = {
                                            vm.setShowingOriginal(true)
                                            tryAwaitRelease()
                                            vm.setShowingOriginal(false)
                                        }
                                    )
                                }
                                .testTag("editor_preview_image")
                        )
                    }

                    // Before/After hint chip
                    Surface(
                        shape = RoundedCornerShape(16.dp),
                        color = Color.Black.copy(alpha = 0.58f),
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(8.dp)
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically
                        ) {
                            Icon(Icons.Filled.Compare, contentDescription = null, tint = Color.White, modifier = Modifier.size(14.dp))
                            Spacer(modifier = Modifier.width(6.dp))
                            Text(
                                text = if (uiState.isShowingOriginal) strings.filterName(FilterType.ORIGINAL) else strings.editorBeforeAfterHint,
                                color = Color.White,
                                style = MaterialTheme.typography.labelSmall
                            )
                        }
                    }
                }

                if (uiState.isProcessing) {
                    CircularProgressIndicator(modifier = Modifier.align(Alignment.Center))
                }
            }

            // Page switcher & reorder strip (when multi-page)
            if (pages.size > 1) {
                LazyRow(
                    contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    itemsIndexed(pages, key = { _, p -> p.id }) { idx, _ ->
                        val active = idx == uiState.currentPageIndex
                        Surface(
                            shape = RoundedCornerShape(10.dp),
                            color = if (active) MaterialTheme.colorScheme.primaryContainer else MaterialTheme.colorScheme.surface,
                            modifier = Modifier
                                .border(
                                    width = if (active) 2.dp else 1.dp,
                                    color = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                    shape = RoundedCornerShape(10.dp)
                                )
                                .clickable { vm.selectPage(idx, pages) }
                        ) {
                            Row(
                                modifier = Modifier.padding(horizontal = 4.dp, vertical = 2.dp),
                                verticalAlignment = Alignment.CenterVertically
                            ) {
                                if (active && idx > 0) {
                                    IconButton(onClick = { vm.movePage(pages, idx, idx - 1) }) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowLeft,
                                            contentDescription = strings.editorReorderPages,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                                Text(
                                    text = "${idx + 1}",
                                    style = MaterialTheme.typography.labelMedium,
                                    modifier = Modifier.padding(horizontal = 10.dp, vertical = 8.dp)
                                )
                                if (active && idx < pages.lastIndex) {
                                    IconButton(onClick = { vm.movePage(pages, idx, idx + 1) }) {
                                        Icon(
                                            Icons.AutoMirrored.Filled.ArrowRight,
                                            contentDescription = strings.editorReorderPages,
                                            modifier = Modifier.size(20.dp)
                                        )
                                    }
                                }
                            }
                        }
                    }
                }
            }

            // Sub-panels: Filters / Fine Adjust / Crop Controls
            Surface(tonalElevation = 2.dp) {
                Column(modifier = Modifier.fillMaxWidth().padding(bottom = 6.dp)) {
                    when (activeSubPanel) {
                        "crop" -> {
                            Row(
                                modifier = Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.SpaceEvenly
                            ) {
                                TextButton(onClick = {
                                    currentPage?.let { vm.autoDetectCrop(it, strings.scanAlignDoc) }
                                }) {
                                    Text(strings.editorAutoCrop)
                                }
                                TextButton(onClick = { currentPage?.let { vm.setCropQuad(it, CropQuad()) } }) {
                                    Text(strings.editorResetCrop)
                                }
                                Button(onClick = {
                                    vm.toggleCropMode(false)
                                    activeSubPanel = "filters"
                                }) {
                                    Text(strings.done)
                                }
                            }
                        }
                        "filters" -> {
                            if (uiState.workingAdjustments.filterType != FilterType.ORIGINAL) {
                                Row(
                                    modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp),
                                    verticalAlignment = Alignment.CenterVertically
                                ) {
                                    Text(strings.editorIntensity, style = MaterialTheme.typography.labelSmall)
                                    Spacer(modifier = Modifier.width(8.dp))
                                    Slider(
                                        value = uiState.workingAdjustments.intensity,
                                        onValueChange = { v ->
                                            currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(intensity = v) } }
                                        },
                                        valueRange = 0.2f..1.4f,
                                        modifier = Modifier.weight(1f)
                                    )
                                }
                            }
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp),
                                horizontalArrangement = Arrangement.spacedBy(10.dp)
                            ) {
                                items(FilterType.entries) { filter ->
                                    val selected = uiState.workingAdjustments.filterType == filter
                                    val thumb = uiState.filterThumbnails[filter]
                                    Column(
                                        horizontalAlignment = Alignment.CenterHorizontally,
                                        modifier = Modifier
                                            .width(68.dp)
                                            .clip(RoundedCornerShape(10.dp))
                                            .clickable {
                                                currentPage?.let { p ->
                                                    vm.updateAdjustments(p, debounceMs = 0L) { it.copy(filterType = filter) }
                                                }
                                            }
                                            .testTag("filter_chip_${filter.name}")
                                    ) {
                                        Box(
                                            modifier = Modifier
                                                .size(56.dp)
                                                .clip(RoundedCornerShape(10.dp))
                                                .border(
                                                    width = if (selected) 2.dp else 1.dp,
                                                    color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.outlineVariant,
                                                    shape = RoundedCornerShape(10.dp)
                                                )
                                                .background(MaterialTheme.colorScheme.surfaceVariant),
                                            contentAlignment = Alignment.Center
                                        ) {
                                            if (thumb != null) {
                                                Image(
                                                    bitmap = thumb.asImageBitmap(),
                                                    contentDescription = strings.filterName(filter),
                                                    contentScale = ContentScale.Crop,
                                                    modifier = Modifier.fillMaxSize()
                                                )
                                            }
                                        }
                                        Spacer(modifier = Modifier.height(4.dp))
                                        Text(
                                            text = strings.filterName(filter),
                                            style = MaterialTheme.typography.labelSmall,
                                            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
                                            maxLines = 1
                                        )
                                    }
                                }
                            }
                        }
                        "adjust" -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(176.dp)
                                    .verticalScroll(rememberScrollState())
                                    .padding(horizontal = 16.dp, vertical = 6.dp)
                            ) {
                                val adj = uiState.workingAdjustments
                                AdjustmentSlider(strings.editorBrightness, adj.brightness, -80f..80f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(brightness = v) } }
                                }
                                AdjustmentSlider(strings.editorContrast, adj.contrast, 0.5f..2.0f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(contrast = v) } }
                                }
                                AdjustmentSlider(strings.editorSharpness, adj.sharpness, 0f..1f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(sharpness = v) } }
                                }
                                AdjustmentSlider(strings.editorSaturation, adj.saturation, 0f..2f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(saturation = v) } }
                                }
                                AdjustmentSlider(strings.editorExposure, adj.exposure, -1f..1f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(exposure = v) } }
                                }
                                AdjustmentSlider(strings.editorNoiseReduction, adj.noiseReduction, 0f..1f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(noiseReduction = v) } }
                                }
                                AdjustmentSlider(strings.editorShadowReduction, adj.shadowReduction, 0f..1f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(shadowReduction = v) } }
                                }
                                AdjustmentSlider(strings.editorBgWhitening, adj.backgroundWhitening, 0f..1f) { v ->
                                    currentPage?.let { p -> vm.updateAdjustments(p) { it.copy(backgroundWhitening = v) } }
                                }
                            }
                        }
                    }

                    // Bottom Action Bar
                    LazyRow(
                        contentPadding = PaddingValues(horizontal = 8.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        item {
                            EditorToolbarBtn(Icons.Filled.Crop, strings.editorCrop, active = activeSubPanel == "crop") {
                                val next = !uiState.isCropMode
                                vm.toggleCropMode(next)
                                activeSubPanel = if (next) "crop" else "filters"
                            }
                        }
                        item {
                            EditorToolbarBtn(Icons.Filled.RotateRight, strings.editorRotate) {
                                currentPage?.let { vm.rotate90(it) }
                            }
                        }
                        item {
                            EditorToolbarBtn(Icons.Filled.FilterBAndW, strings.editorFilters, active = activeSubPanel == "filters") {
                                vm.toggleCropMode(false)
                                activeSubPanel = "filters"
                            }
                        }
                        item {
                            EditorToolbarBtn(Icons.Filled.Tune, strings.editorAdjust, active = activeSubPanel == "adjust") {
                                vm.toggleCropMode(false)
                                activeSubPanel = "adjust"
                            }
                        }
                        item {
                            EditorToolbarBtn(Icons.Filled.DoneAll, strings.applyAll) {
                                vm.applyFilterToAllPages(pages, strings.editorSaveChanges)
                            }
                        }
                        item {
                            EditorToolbarBtn(Icons.Filled.AddAPhoto, strings.editorAddPage) {
                                vm.saveIfDirtyAndRun(currentPage) { onAddMorePages(docId) }
                            }
                        }
                        if (pages.size > 1) {
                            item {
                                EditorToolbarBtn(Icons.Filled.Delete, strings.editorDeletePage) {
                                    currentPage?.let { vm.deletePage(it) }
                                }
                            }
                        }
                    }
                }
            }
        }
    }

    if (showExportDialog) {
        PdfExportConfigDialog(
            initialTitle = doc?.title ?: "Scanned Document",
            defaultPageSize = settings.defaultPageSize,
            defaultQuality = settings.defaultQuality,
            onDismiss = { showExportDialog = false },
            onConfirm = { opts ->
                showExportDialog = false
                vm.exportPdf(currentPage, opts) { savedDocId ->
                    onPdfSaved(savedDocId)
                }
            }
        )
    }
}

@Composable
private fun AdjustmentSlider(
    label: String,
    value: Float,
    range: ClosedFloatingPointRange<Float>,
    onChange: (Float) -> Unit
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, style = MaterialTheme.typography.labelSmall, modifier = Modifier.width(120.dp))
        Slider(value = value, onValueChange = onChange, valueRange = range, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun EditorToolbarBtn(
    icon: ImageVector,
    label: String,
    active: Boolean = false,
    onClick: () -> Unit
) {
    val tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface
    Column(
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
        modifier = Modifier
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .defaultMinSize(minWidth = 64.dp, minHeight = 48.dp)
            .padding(horizontal = 12.dp, vertical = 8.dp)
    ) {
        Icon(icon, contentDescription = label, tint = tint, modifier = Modifier.size(20.dp))
        Spacer(modifier = Modifier.height(2.dp))
        Text(label, style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
    }
}

/**
 * CamScanner-grade interactive corner & edge cropper:
 * - 4 corner handles + 4 edge midpoint handles for fast perspective & straight-edge tuning
 * - Dark exterior scrim + rule-of-thirds interior guide grid
 * - Live 2.5x Magnifier Loupe with crosshair above finger while dragging
 * - Never suffers stale closure bugs (rememberUpdatedState)
 */
@Composable
private fun InteractiveCornerCropper(
    bitmap: Bitmap,
    quad: CropQuad,
    onQuadChanged: (CropQuad) -> Unit
) {
    val density = LocalDensity.current
    val hitRadiusPx = with(density) { 44.dp.toPx() }
    val borderWidthPx = with(density) { 2.5.dp.toPx() }
    val gridWidthPx = with(density) { 1.dp.toPx() }
    val edgePillHalfLenPx = with(density) { 12.dp.toPx() }
    val edgePillWidthPx = with(density) { 4.dp.toPx() }
    val handleOuterPx = with(density) { 12.dp.toPx() }
    val handleInnerPx = with(density) { 8.dp.toPx() }
    val handleActiveOuterPx = with(density) { 15.dp.toPx() }
    val handleActiveInnerPx = with(density) { 10.dp.toPx() }
    val loupeRadiusPx = with(density) { 44.dp.toPx() }
    val loupeOffsetPx = with(density) { 38.dp.toPx() }
    val crosshairHalfPx = with(density) { 10.dp.toPx() }

    val imageBitmap = remember(bitmap) { bitmap.asImageBitmap() }
    var activeHandle by remember { mutableIntStateOf(-1) } // 0..3 corners, 4..7 edge midpoints (T,R,B,L)
    var workingQuad by remember { mutableStateOf(quad) }
    LaunchedEffect(quad) {
        if (activeHandle < 0) workingQuad = quad
    }
    val latestQuad by rememberUpdatedState(workingQuad)
    val latestOnChanged by rememberUpdatedState(onQuadChanged)

    BoxWithConstraints(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        val ratio = bitmap.width.toFloat() / bitmap.height.coerceAtLeast(1)
        val boxRatio = maxWidth / maxHeight
        val imgW = if (ratio > boxRatio) maxWidth else maxHeight * ratio
        val imgH = if (ratio > boxRatio) maxWidth / ratio else maxHeight

        Box(modifier = Modifier.size(imgW, imgH)) {
            Image(
                bitmap = imageBitmap,
                contentDescription = null,
                contentScale = ContentScale.FillBounds,
                modifier = Modifier.fillMaxSize()
            )
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .pointerInput(bitmap) {
                        detectDragGestures(
                            onDragStart = { start ->
                                val w = size.width.toFloat()
                                val h = size.height.toFloat()
                                val q = latestQuad
                                val tl = Offset(q.topLeft.x * w, q.topLeft.y * h)
                                val tr = Offset(q.topRight.x * w, q.topRight.y * h)
                                val br = Offset(q.bottomRight.x * w, q.bottomRight.y * h)
                                val bl = Offset(q.bottomLeft.x * w, q.bottomLeft.y * h)
                                val handles = listOf(
                                    tl, tr, br, bl,
                                    Offset((tl.x + tr.x) / 2f, (tl.y + tr.y) / 2f),
                                    Offset((tr.x + br.x) / 2f, (tr.y + br.y) / 2f),
                                    Offset((br.x + bl.x) / 2f, (br.y + bl.y) / 2f),
                                    Offset((bl.x + tl.x) / 2f, (bl.y + tl.y) / 2f)
                                )
                                var bestIdx = -1
                                var bestDist = hitRadiusPx
                                handles.forEachIndexed { idx, p ->
                                    val d = hypot((p.x - start.x).toDouble(), (p.y - start.y).toDouble()).toFloat()
                                    if (d < bestDist) {
                                        bestDist = d
                                        bestIdx = idx
                                    }
                                }
                                activeHandle = bestIdx
                            },
                            onDrag = { change, dragAmount ->
                                change.consume()
                                val idx = activeHandle
                                if (idx < 0) return@detectDragGestures
                                val dx = dragAmount.x / size.width.toFloat()
                                val dy = dragAmount.y / size.height.toFloat()
                                val q = latestQuad
                                val minGap = 0.08f
                                fun clampPt(x: Float, y: Float) = NormalizedPoint(x.coerceIn(0f, 1f), y.coerceIn(0f, 1f))
                                val candidate = when (idx) {
                                    0 -> q.copy(
                                        topLeft = clampPt(
                                            (q.topLeft.x + dx).coerceAtMost(q.topRight.x - minGap),
                                            (q.topLeft.y + dy).coerceAtMost(q.bottomLeft.y - minGap)
                                        )
                                    )
                                    1 -> q.copy(
                                        topRight = clampPt(
                                            (q.topRight.x + dx).coerceAtLeast(q.topLeft.x + minGap),
                                            (q.topRight.y + dy).coerceAtMost(q.bottomRight.y - minGap)
                                        )
                                    )
                                    2 -> q.copy(
                                        bottomRight = clampPt(
                                            (q.bottomRight.x + dx).coerceAtLeast(q.bottomLeft.x + minGap),
                                            (q.bottomRight.y + dy).coerceAtLeast(q.topRight.y + minGap)
                                        )
                                    )
                                    3 -> q.copy(
                                        bottomLeft = clampPt(
                                            (q.bottomLeft.x + dx).coerceAtMost(q.bottomRight.x - minGap),
                                            (q.bottomLeft.y + dy).coerceAtLeast(q.topLeft.y + minGap)
                                        )
                                    )
                                    4 -> {
                                        val maxDy = minOf(q.bottomLeft.y - q.topLeft.y, q.bottomRight.y - q.topRight.y) - minGap
                                        val sdy = dy.coerceAtMost(maxDy.coerceAtLeast(0f))
                                        q.copy(
                                            topLeft = clampPt(q.topLeft.x, q.topLeft.y + sdy),
                                            topRight = clampPt(q.topRight.x, q.topRight.y + sdy)
                                        )
                                    }
                                    5 -> {
                                        val minDx = maxOf(q.topLeft.x - q.topRight.x, q.bottomLeft.x - q.bottomRight.x) + minGap
                                        val sdx = dx.coerceAtLeast(minDx.coerceAtMost(0f))
                                        q.copy(
                                            topRight = clampPt(q.topRight.x + sdx, q.topRight.y),
                                            bottomRight = clampPt(q.bottomRight.x + sdx, q.bottomRight.y)
                                        )
                                    }
                                    6 -> {
                                        val minDy = maxOf(q.topLeft.y - q.bottomLeft.y, q.topRight.y - q.bottomRight.y) + minGap
                                        val sdy = dy.coerceAtLeast(minDy.coerceAtMost(0f))
                                        q.copy(
                                            bottomLeft = clampPt(q.bottomLeft.x, q.bottomLeft.y + sdy),
                                            bottomRight = clampPt(q.bottomRight.x, q.bottomRight.y + sdy)
                                        )
                                    }
                                    else -> {
                                        val maxDx = minOf(q.topRight.x - q.topLeft.x, q.bottomRight.x - q.bottomLeft.x) - minGap
                                        val sdx = dx.coerceAtMost(maxDx.coerceAtLeast(0f))
                                        q.copy(
                                            topLeft = clampPt(q.topLeft.x + sdx, q.topLeft.y),
                                            bottomLeft = clampPt(q.bottomLeft.x + sdx, q.bottomLeft.y)
                                        )
                                    }
                                }
                                workingQuad = candidate
                            },
                            onDragEnd = {
                                if (activeHandle >= 0) {
                                    activeHandle = -1
                                    latestOnChanged(latestQuad)
                                }
                            },
                            onDragCancel = {
                                activeHandle = -1
                            }
                        )
                    }
            ) {
                val w = size.width
                val h = size.height
                val tl = Offset(workingQuad.topLeft.x * w, workingQuad.topLeft.y * h)
                val tr = Offset(workingQuad.topRight.x * w, workingQuad.topRight.y * h)
                val br = Offset(workingQuad.bottomRight.x * w, workingQuad.bottomRight.y * h)
                val bl = Offset(workingQuad.bottomLeft.x * w, workingQuad.bottomLeft.y * h)

                val scrimPath = Path().apply {
                    fillType = PathFillType.EvenOdd
                    addRect(Rect(0f, 0f, w, h))
                    moveTo(tl.x, tl.y); lineTo(tr.x, tr.y); lineTo(br.x, br.y); lineTo(bl.x, bl.y); close()
                }
                drawPath(scrimPath, color = Color.Black.copy(alpha = 0.48f))

                fun lerp(a: Offset, b: Offset, t: Float) = Offset(a.x + (b.x - a.x) * t, a.y + (b.y - a.y) * t)
                val gridCol = Color.White.copy(alpha = 0.35f)
                for (i in 1..2) {
                    val t = i / 3f
                    drawLine(gridCol, lerp(tl, tr, t), lerp(bl, br, t), strokeWidth = gridWidthPx)
                    drawLine(gridCol, lerp(tl, bl, t), lerp(tr, br, t), strokeWidth = gridWidthPx)
                }

                val borderPath = Path().apply {
                    moveTo(tl.x, tl.y); lineTo(tr.x, tr.y); lineTo(br.x, br.y); lineTo(bl.x, bl.y); close()
                }
                drawPath(borderPath, color = Color(0xFF2DD4BF), style = Stroke(width = borderWidthPx))

                val edgeMids = listOf(
                    Triple(lerp(tl, tr, 0.5f), tl, tr),
                    Triple(lerp(tr, br, 0.5f), tr, br),
                    Triple(lerp(br, bl, 0.5f), br, bl),
                    Triple(lerp(bl, tl, 0.5f), bl, tl)
                )
                edgeMids.forEachIndexed { i, (mid, p1, p2) ->
                    val segLen = hypot((p2.x - p1.x).toDouble(), (p2.y - p1.y).toDouble()).toFloat().coerceAtLeast(1f)
                    val ux = (p2.x - p1.x) / segLen * edgePillHalfLenPx
                    val uy = (p2.y - p1.y) / segLen * edgePillHalfLenPx
                    val c = if (activeHandle == i + 4) Color(0xFFFDE047) else Color.White
                    drawLine(c, Offset(mid.x - ux, mid.y - uy), Offset(mid.x + ux, mid.y + uy), strokeWidth = edgePillWidthPx, cap = StrokeCap.Round)
                }

                val corners = listOf(tl, tr, br, bl)
                corners.forEachIndexed { idx, pt ->
                    val isActive = idx == activeHandle
                    drawCircle(color = Color.White, radius = if (isActive) handleActiveOuterPx else handleOuterPx, center = pt)
                    drawCircle(
                        color = if (isActive) Color(0xFF0D9488) else Color(0xFF0F766E),
                        radius = if (isActive) handleActiveInnerPx else handleInnerPx,
                        center = pt
                    )
                }

                if (activeHandle in 0..3) {
                    val normPt = when (activeHandle) {
                        0 -> workingQuad.topLeft
                        1 -> workingQuad.topRight
                        2 -> workingQuad.bottomRight
                        else -> workingQuad.bottomLeft
                    }
                    val targetPx = corners[activeHandle]
                    val loupeCenter = Offset(
                        x = targetPx.x.coerceIn(loupeRadiusPx + 8f, (w - loupeRadiusPx - 8f).coerceAtLeast(loupeRadiusPx + 8f)),
                        y = if (targetPx.y > h * 0.35f) {
                            (targetPx.y - loupeRadiusPx - loupeOffsetPx).coerceAtLeast(loupeRadiusPx + 4f)
                        } else {
                            (targetPx.y + loupeRadiusPx + loupeOffsetPx).coerceAtMost((h - loupeRadiusPx - 4f).coerceAtLeast(loupeRadiusPx + 4f))
                        }
                    )

                    val cropRadiusSrcX = (bitmap.width * 0.08f).roundToInt().coerceIn(20, (bitmap.width / 2).coerceAtLeast(20))
                    val cropRadiusSrcY = (bitmap.height * 0.08f).roundToInt().coerceIn(20, (bitmap.height / 2).coerceAtLeast(20))
                    val srcCx = (normPt.x * bitmap.width).roundToInt()
                    val srcCy = (normPt.y * bitmap.height).roundToInt()
                    val sx = (srcCx - cropRadiusSrcX).coerceIn(0, (bitmap.width - 1).coerceAtLeast(0))
                    val sy = (srcCy - cropRadiusSrcY).coerceIn(0, (bitmap.height - 1).coerceAtLeast(0))
                    val sw = (cropRadiusSrcX * 2).coerceAtMost(bitmap.width - sx).coerceAtLeast(1)
                    val sh = (cropRadiusSrcY * 2).coerceAtMost(bitmap.height - sy).coerceAtLeast(1)

                    val circleClip = Path().apply {
                        addOval(Rect(loupeCenter.x - loupeRadiusPx, loupeCenter.y - loupeRadiusPx, loupeCenter.x + loupeRadiusPx, loupeCenter.y + loupeRadiusPx))
                    }
                    clipPath(circleClip) {
                        drawImage(
                            image = imageBitmap,
                            srcOffset = IntOffset(sx, sy),
                            srcSize = IntSize(sw, sh),
                            dstOffset = IntOffset((loupeCenter.x - loupeRadiusPx).roundToInt(), (loupeCenter.y - loupeRadiusPx).roundToInt()),
                            dstSize = IntSize((loupeRadiusPx * 2).roundToInt(), (loupeRadiusPx * 2).roundToInt())
                        )
                    }
                    drawCircle(color = Color.White, radius = loupeRadiusPx, center = loupeCenter, style = Stroke(width = borderWidthPx))
                    drawCircle(color = Color(0xFF0F766E), radius = loupeRadiusPx + 2f, center = loupeCenter, style = Stroke(width = gridWidthPx))
                    drawLine(
                        Color(0xFF2DD4BF),
                        Offset(loupeCenter.x - crosshairHalfPx, loupeCenter.y),
                        Offset(loupeCenter.x + crosshairHalfPx, loupeCenter.y),
                        strokeWidth = gridWidthPx * 1.8f
                    )
                    drawLine(
                        Color(0xFF2DD4BF),
                        Offset(loupeCenter.x, loupeCenter.y - crosshairHalfPx),
                        Offset(loupeCenter.x, loupeCenter.y + crosshairHalfPx),
                        strokeWidth = gridWidthPx * 1.8f
                    )
                }
            }
        }
    }
}
