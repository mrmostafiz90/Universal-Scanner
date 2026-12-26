package com.example.ui.screens

import android.Manifest
import android.content.pm.PackageManager
import android.hardware.display.DisplayManager
import android.net.Uri
import android.util.Size
import android.view.Display
import android.view.MotionEvent
import android.view.Surface
import android.view.ViewGroup
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.FocusMeteringAction
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageCapture
import androidx.camera.core.ImageCaptureException
import androidx.camera.core.Preview
import androidx.camera.core.resolutionselector.AspectRatioStrategy
import androidx.camera.core.resolutionselector.ResolutionSelector
import androidx.camera.core.resolutionselector.ResolutionStrategy
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.AddPhotoAlternate
import androidx.compose.material.icons.filled.AutoAwesome
import androidx.compose.material.icons.filled.CameraAlt
import androidx.compose.material.icons.filled.Check
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.FlashOff
import androidx.compose.material.icons.filled.FlashOn
import androidx.compose.material.icons.filled.FlipCameraAndroid
import androidx.compose.material.icons.filled.GridOff
import androidx.compose.material.icons.filled.GridOn
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Slider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.minimumInteractiveComponentSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathFillType
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import coil.compose.AsyncImage
import com.example.data.model.CameraResolution
import com.example.data.model.CropQuad
import com.example.localization.LocalStrings
import com.example.scanner.DocumentEdgeDetector
import com.example.ui.viewmodel.MainViewModel
import kotlinx.coroutines.delay
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.hypot
import kotlin.math.max

private const val REQUIRED_STABLE_FRAMES = 6

@Composable
fun ScanScreen(
    viewModel: MainViewModel,
    appendToDocId: String?,
    onBack: () -> Unit,
    onProceedToEditor: (String) -> Unit
) {
    val strings = LocalStrings.current
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val settings by viewModel.settings.collectAsStateWithLifecycle()
    val mainUiState by viewModel.uiState.collectAsStateWithLifecycle()
    val mainExecutor = remember(context) { ContextCompat.getMainExecutor(context) }

    BackHandler(onBack = onBack)

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) ==
                PackageManager.PERMISSION_GRANTED
        )
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission()
    ) { granted -> hasCameraPermission = granted }

    LaunchedEffect(Unit) {
        if (!hasCameraPermission) {
            permissionLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    val capturedFiles = remember { mutableStateListOf<File>() }
    var useFrontCamera by remember { mutableStateOf(false) }
    var torchOn by remember { mutableStateOf(false) }
    var hasFlashUnit by remember { mutableStateOf(true) }
    var showGrid by remember { mutableStateOf(true) }
    var autoCaptureEnabled by remember(settings.autoCapture) { mutableStateOf(settings.autoCapture) }
    val autoCaptureFlag = remember { AtomicBoolean(autoCaptureEnabled) }
    LaunchedEffect(autoCaptureEnabled) { autoCaptureFlag.set(autoCaptureEnabled) }

    var selectedResolution by remember(settings.cameraResolution) { mutableStateOf(settings.cameraResolution) }
    var resMenuOpen by remember { mutableStateOf(false) }
    var cameraUnavailable by remember { mutableStateOf(false) }
    var isCapturing by remember { mutableStateOf(false) }
    var isFinishing by remember { mutableStateOf(false) }
    LaunchedEffect(mainUiState.isBusy) {
        if (!mainUiState.isBusy) isFinishing = false
    }
    var showShutterFlash by remember { mutableStateOf(false) }
    var focusTapPoint by remember { mutableStateOf<Offset?>(null) }

    // Upright frame aspect ratio (w/h) of the analyzer output for exact FILL_CENTER overlay mapping
    var frameAspectRatio by remember { mutableFloatStateOf(0.75f) }
    var liveQuad by remember { mutableStateOf(DocumentEdgeDetector.defaultInsetQuad()) }
    var docDetected by remember { mutableStateOf(false) }
    var stableProgress by remember { mutableFloatStateOf(0f) }

    // Thread-safe tracker state shared between analysisExecutor and main thread
    val trackerLock = remember { Any() }
    var stableFrameCount = remember { 0 }
    var lastStableQuad: CropQuad? = remember { null }
    var smoothedQuad: CropQuad? = remember { null }
    var lastAutoCaptureMs = remember { 0L }
    val captureInFlight = remember { AtomicBoolean(false) }

    fun resetTracker() {
        synchronized(trackerLock) {
            smoothedQuad = null
            lastStableQuad = null
            stableFrameCount = 0
        }
        stableProgress = 0f
    }

    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var imageCapture by remember { mutableStateOf<ImageCapture?>(null) }
    var cameraProviderRef by remember { mutableStateOf<ProcessCameraProvider?>(null) }
    var exposureIndex by remember { mutableIntStateOf(0) }
    var bindAttempt by remember { mutableIntStateOf(0) }

    val isDisposed = remember { AtomicBoolean(false) }
    val bindToken = remember { AtomicInteger(0) }
    val analysisExecutor = remember { Executors.newSingleThreadExecutor() }
    DisposableEffect(Unit) {
        onDispose {
            isDisposed.set(true)
            bindToken.incrementAndGet()
            runCatching { cameraProviderRef?.unbindAll() }
            analysisExecutor.shutdown()
        }
    }

    LaunchedEffect(showShutterFlash) {
        if (showShutterFlash) {
            delay(130)
            showShutterFlash = false
        }
    }

    LaunchedEffect(focusTapPoint) {
        if (focusTapPoint != null) {
            delay(850)
            focusTapPoint = null
        }
    }

    val flashAlpha by animateFloatAsState(
        targetValue = if (showShutterFlash) 0.72f else 0f,
        animationSpec = tween(durationMillis = if (showShutterFlash) 40 else 180),
        label = "shutterFlash"
    )

    fun triggerCapture() {
        val ic = imageCapture ?: return
        if (!captureInFlight.compareAndSet(false, true)) return
        isCapturing = true
        showShutterFlash = true

        val outFile = viewModel.container.storage.newTempCameraFile()
        val displayRotation = context.getSystemService(DisplayManager::class.java)
            ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0
        ic.targetRotation = displayRotation

        val outputOpts = ImageCapture.OutputFileOptions.Builder(outFile).build()
        ic.takePicture(
            outputOpts,
            mainExecutor,
            object : ImageCapture.OnImageSavedCallback {
                override fun onImageSaved(outputFileResults: ImageCapture.OutputFileResults) {
                    capturedFiles.add(outFile)
                    isCapturing = false
                    captureInFlight.set(false)
                    synchronized(trackerLock) {
                        stableFrameCount = 0
                        lastStableQuad = null
                        lastAutoCaptureMs = System.currentTimeMillis()
                    }
                    stableProgress = 0f
                }

                override fun onError(exception: ImageCaptureException) {
                    isCapturing = false
                    captureInFlight.set(false)
                    outFile.delete()
                    viewModel.postMessage(exception.message ?: strings.errCameraUnavailable)
                }
            }
        )
    }

    val galleryLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.PickMultipleVisualMedia(20)
    ) { uris: List<Uri> ->
        if (uris.isNotEmpty()) {
            viewModel.importGalleryImages(uris) { docId -> onProceedToEditor(docId) }
        }
    }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(Color.Black)
    ) {
        if (!hasCameraPermission) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Icon(
                    imageVector = Icons.Filled.CameraAlt,
                    contentDescription = null,
                    tint = Color.White,
                    modifier = Modifier.size(64.dp)
                )
                Spacer(modifier = Modifier.height(16.dp))
                Text(strings.scanPermissionTitle, style = MaterialTheme.typography.titleLarge, color = Color.White)
                Spacer(modifier = Modifier.height(8.dp))
                Text(strings.scanPermissionMsg, style = MaterialTheme.typography.bodyMedium, color = Color.LightGray)
                Spacer(modifier = Modifier.height(20.dp))
                Button(
                    onClick = { permissionLauncher.launch(Manifest.permission.CAMERA) },
                    modifier = Modifier.testTag("grant_camera_permission_btn")
                ) {
                    Text(strings.scanGrantPermission)
                }
                Spacer(modifier = Modifier.height(12.dp))
                FilledTonalButton(
                    onClick = {
                        galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    }
                ) {
                    Text(strings.scanGalleryImport)
                }
            }
        } else if (cameraUnavailable) {
            Column(
                modifier = Modifier
                    .fillMaxSize()
                    .padding(24.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.Center
            ) {
                Text(strings.scanCameraUnavailable, color = Color.White, style = MaterialTheme.typography.bodyLarge)
                Spacer(modifier = Modifier.height(16.dp))
                FilledTonalButton(
                    onClick = {
                        cameraUnavailable = false
                        bindAttempt += 1
                    },
                    modifier = Modifier.testTag("retry_camera_btn")
                ) {
                    Text(strings.retry)
                }
                Spacer(modifier = Modifier.height(12.dp))
                Button(
                    onClick = {
                        galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                    },
                    modifier = Modifier.testTag("fallback_gallery_import_btn")
                ) {
                    Icon(Icons.Filled.AddPhotoAlternate, contentDescription = null)
                    Spacer(modifier = Modifier.width(8.dp))
                    Text(strings.scanGalleryImport)
                }
            }
        } else {
            val previewView = remember {
                PreviewView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT
                    )
                    scaleType = PreviewView.ScaleType.FILL_CENTER
                    implementationMode = PreviewView.ImplementationMode.COMPATIBLE
                }
            }

            LaunchedEffect(useFrontCamera, selectedResolution, bindAttempt) {
                val thisBindId = bindToken.incrementAndGet()
                resetTracker()
                docDetected = false
                cameraUnavailable = false
                if (useFrontCamera) torchOn = false
                exposureIndex = 0

                val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
                cameraProviderFuture.addListener({
                    if (isDisposed.get() || bindToken.get() != thisBindId) return@addListener
                    try {
                        val provider = cameraProviderFuture.get()
                        if (isDisposed.get() || bindToken.get() != thisBindId) return@addListener
                        cameraProviderRef = provider
                        val selector = if (useFrontCamera) {
                            CameraSelector.DEFAULT_FRONT_CAMERA
                        } else {
                            CameraSelector.DEFAULT_BACK_CAMERA
                        }
                        if (!provider.hasCamera(selector)) {
                            cameraUnavailable = true
                            return@addListener
                        }

                        val displayRotation = context.getSystemService(DisplayManager::class.java)
                            ?.getDisplay(Display.DEFAULT_DISPLAY)?.rotation ?: Surface.ROTATION_0

                        // Use 4:3 sensor aspect ratio so preview, analysis, and full-res capture match identically
                        val captureTarget = when (selectedResolution) {
                            CameraResolution.HIGH -> Size(3264, 2448)
                            CameraResolution.STANDARD -> Size(2048, 1536)
                            CameraResolution.COMPACT -> Size(1280, 960)
                        }
                        val aspectStrategy = AspectRatioStrategy.RATIO_4_3_FALLBACK_AUTO_STRATEGY

                        val previewRes = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspectStrategy)
                            .build()

                        val captureRes = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspectStrategy)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    captureTarget,
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()

                        val analysisRes = ResolutionSelector.Builder()
                            .setAspectRatioStrategy(aspectStrategy)
                            .setResolutionStrategy(
                                ResolutionStrategy(
                                    Size(640, 480),
                                    ResolutionStrategy.FALLBACK_RULE_CLOSEST_HIGHER_THEN_LOWER
                                )
                            )
                            .build()

                        val preview = Preview.Builder()
                            .setResolutionSelector(previewRes)
                            .setTargetRotation(displayRotation)
                            .build()
                            .also { it.surfaceProvider = previewView.surfaceProvider }

                        val capture = ImageCapture.Builder()
                            .setCaptureMode(ImageCapture.CAPTURE_MODE_MAXIMIZE_QUALITY)
                            .setJpegQuality(95)
                            .setResolutionSelector(captureRes)
                            .setTargetRotation(displayRotation)
                            .build()
                        imageCapture = capture

                        val analysis = ImageAnalysis.Builder()
                            .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                            .setResolutionSelector(analysisRes)
                            .setTargetRotation(displayRotation)
                            .build()

                        analysis.setAnalyzer(analysisExecutor) { proxy ->
                            try {
                                val plane = proxy.planes.firstOrNull() ?: return@setAnalyzer
                                val srcW = proxy.width
                                val srcH = proxy.height
                                val rotation = ((proxy.imageInfo.rotationDegrees % 360) + 360) % 360
                                val step = (max(srcW, srcH) / 180).coerceAtLeast(2)
                                val buf = plane.buffer
                                val rowStride = plane.rowStride
                                val pixelStride = plane.pixelStride

                                // Sample luminance directly into upright orientation so coordinates match PreviewView 1:1
                                val sampleW = (srcW / step).coerceAtLeast(1)
                                val sampleH = (srcH / step).coerceAtLeast(1)
                                val outW = if (rotation == 90 || rotation == 270) sampleH else sampleW
                                val outH = if (rotation == 90 || rotation == 270) sampleW else sampleH
                                val lum = IntArray(outW * outH)
                                val bufLimit = buf.limit()

                                for (sy in 0 until sampleH) {
                                    val yRow = sy * step * rowStride
                                    for (sx in 0 until sampleW) {
                                        val srcIdx = yRow + sx * step * pixelStride
                                        val v = if (srcIdx in 0 until bufLimit) buf.get(srcIdx).toInt() and 0xFF else 0
                                        var dx: Int
                                        var dy: Int
                                        when (rotation) {
                                            90 -> {
                                                dx = sampleH - 1 - sy
                                                dy = sx
                                            }
                                            180 -> {
                                                dx = sampleW - 1 - sx
                                                dy = sampleH - 1 - sy
                                            }
                                            270 -> {
                                                dx = sy
                                                dy = sampleW - 1 - sx
                                            }
                                            else -> {
                                                dx = sx
                                                dy = sy
                                            }
                                        }
                                        if (useFrontCamera) {
                                            dx = outW - 1 - dx
                                        }
                                        lum[dy * outW + dx] = v
                                    }
                                }

                                val res = DocumentEdgeDetector.detectFromLuminance(lum, outW, outH)
                                val uprightAspect = outW.toFloat() / outH.coerceAtLeast(1)

                                val nextSmoothed: CropQuad
                                var nextProgress = 0f
                                var shouldCapture = false
                                synchronized(trackerLock) {
                                    nextSmoothed = if (res.isDocumentDetected) {
                                        DocumentEdgeDetector.smoothQuad(smoothedQuad, res.quad, alpha = 0.34f)
                                    } else {
                                        DocumentEdgeDetector.defaultInsetQuad()
                                    }
                                    smoothedQuad = if (res.isDocumentDetected) nextSmoothed else null

                                    if (autoCaptureFlag.get() && res.isDocumentDetected && !captureInFlight.get()) {
                                        val prev = lastStableQuad
                                        if (prev != null && DocumentEdgeDetector.areQuadsClose(prev, res.quad, maxDelta = 0.035f)) {
                                            stableFrameCount += 1
                                        } else {
                                            stableFrameCount = 0
                                        }
                                        lastStableQuad = res.quad
                                        nextProgress = (stableFrameCount.toFloat() / REQUIRED_STABLE_FRAMES).coerceIn(0f, 1f)

                                        val now = System.currentTimeMillis()
                                        if (stableFrameCount >= REQUIRED_STABLE_FRAMES && now - lastAutoCaptureMs > 2800L) {
                                            lastAutoCaptureMs = now
                                            stableFrameCount = 0
                                            nextProgress = 0f
                                            shouldCapture = true
                                        }
                                    } else {
                                        stableFrameCount = 0
                                        lastStableQuad = null
                                    }
                                }

                                // Publish all Compose state updates safely on the main thread
                                mainExecutor.execute {
                                    frameAspectRatio = uprightAspect
                                    liveQuad = nextSmoothed
                                    docDetected = res.isDocumentDetected
                                    stableProgress = nextProgress
                                    if (shouldCapture) triggerCapture()
                                }
                            } finally {
                                proxy.close()
                            }
                        }

                        provider.unbindAll()
                        val cam = try {
                            provider.bindToLifecycle(lifecycleOwner, selector, preview, capture, analysis)
                        } catch (_: Exception) {
                            // Fallback for devices whose Camera2 stream table rejects 4:3 max-quality combos
                            val fbPreview = Preview.Builder()
                                .setTargetRotation(displayRotation)
                                .build()
                                .also { it.surfaceProvider = previewView.surfaceProvider }
                            val fbCapture = ImageCapture.Builder()
                                .setCaptureMode(ImageCapture.CAPTURE_MODE_MINIMIZE_LATENCY)
                                .setJpegQuality(92)
                                .setTargetRotation(displayRotation)
                                .build()
                            imageCapture = fbCapture
                            provider.unbindAll()
                            provider.bindToLifecycle(lifecycleOwner, selector, fbPreview, fbCapture, analysis)
                        }
                        boundCamera = cam
                        hasFlashUnit = cam.cameraInfo.hasFlashUnit()
                        if (hasFlashUnit && !useFrontCamera) {
                            cam.cameraControl.enableTorch(torchOn)
                        }
                    } catch (err: Exception) {
                        android.util.Log.e("ScanScreen", "Camera binding failed", err)
                        cameraUnavailable = true
                    }
                }, mainExecutor)
            }

            AndroidView(
                factory = {
                    previewView.setOnTouchListener { v, event ->
                        if (event.action == MotionEvent.ACTION_UP) {
                            val point = previewView.meteringPointFactory.createPoint(event.x, event.y)
                            boundCamera?.cameraControl?.startFocusAndMetering(
                                FocusMeteringAction.Builder(point, FocusMeteringAction.FLAG_AF or FocusMeteringAction.FLAG_AE)
                                    .setAutoCancelDuration(3, java.util.concurrent.TimeUnit.SECONDS)
                                    .build()
                            )
                            focusTapPoint = Offset(event.x, event.y)
                            v.performClick()
                        }
                        true
                    }
                    previewView
                },
                modifier = Modifier.fillMaxSize()
            )

            // Live Document Boundary Overlay accurately mapped to PreviewView FILL_CENTER coordinates
            Canvas(modifier = Modifier.fillMaxSize()) {
                val viewW = size.width
                val viewH = size.height
                val viewRatio = viewW / viewH.coerceAtLeast(1f)
                val imgRatio = frameAspectRatio.coerceAtLeast(0.1f)

                // Exact FILL_CENTER crop math so normalized (0..1) image points align 1:1 with screen pixels
                val drawW: Float
                val drawH: Float
                val offsetX: Float
                val offsetY: Float
                if (imgRatio > viewRatio) {
                    drawH = viewH
                    drawW = viewH * imgRatio
                    offsetX = (viewW - drawW) / 2f
                    offsetY = 0f
                } else {
                    drawW = viewW
                    drawH = viewW / imgRatio
                    offsetX = 0f
                    offsetY = (viewH - drawH) / 2f
                }

                fun mapPt(x: Float, y: Float): Offset = Offset(offsetX + x * drawW, offsetY + y * drawH)

                val tl = mapPt(liveQuad.topLeft.x, liveQuad.topLeft.y)
                val tr = mapPt(liveQuad.topRight.x, liveQuad.topRight.y)
                val br = mapPt(liveQuad.bottomRight.x, liveQuad.bottomRight.y)
                val bl = mapPt(liveQuad.bottomLeft.x, liveQuad.bottomLeft.y)

                val quadPath = Path().apply {
                    moveTo(tl.x, tl.y)
                    lineTo(tr.x, tr.y)
                    lineTo(br.x, br.y)
                    lineTo(bl.x, bl.y)
                    close()
                }

                // Subtle exterior scrim when document is locked
                if (docDetected) {
                    val outerPath = Path().apply {
                        fillType = PathFillType.EvenOdd
                        addRect(androidx.compose.ui.geometry.Rect(0f, 0f, viewW, viewH))
                        moveTo(tl.x, tl.y)
                        lineTo(tr.x, tr.y)
                        lineTo(br.x, br.y)
                        lineTo(bl.x, bl.y)
                        close()
                    }
                    drawPath(outerPath, color = Color.Black.copy(alpha = 0.28f))
                    drawPath(quadPath, color = Color(0xFF14B8A6).copy(alpha = 0.14f))
                }

                // Optional rule-of-thirds alignment grid
                if (showGrid) {
                    val gridColor = Color.White.copy(alpha = 0.20f)
                    val gridStroke = 1.dp.toPx()
                    for (i in 1..2) {
                        val t = i / 3f
                        drawLine(gridColor, Offset(viewW * t, 0f), Offset(viewW * t, viewH), strokeWidth = gridStroke)
                        drawLine(gridColor, Offset(0f, viewH * t), Offset(viewW, viewH * t), strokeWidth = gridStroke)
                    }
                }

                // Draw solid teal polygon only when a real document is locked; subtle brackets when idle
                val strokeColor = if (docDetected) Color(0xFF2DD4BF) else Color.White.copy(alpha = 0.55f)
                if (docDetected) {
                    drawPath(quadPath, color = strokeColor, style = Stroke(width = 2.5.dp.toPx()))
                }

                // Crisp density-scaled L-bracket corner indicators
                val cornerLen = if (docDetected) 28.dp.toPx() else 22.dp.toPx()
                val cornerStroke = if (docDetected) 4.dp.toPx() else 2.5.dp.toPx()
                fun drawCornerBracket(c: Offset, n1: Offset, n2: Offset) {
                    fun toward(target: Offset): Offset {
                        val dx = target.x - c.x
                        val dy = target.y - c.y
                        val len = hypot(dx, dy).coerceAtLeast(1f)
                        return Offset(c.x + dx / len * cornerLen, c.y + dy / len * cornerLen)
                    }
                    drawLine(strokeColor, c, toward(n1), strokeWidth = cornerStroke, cap = StrokeCap.Round)
                    drawLine(strokeColor, c, toward(n2), strokeWidth = cornerStroke, cap = StrokeCap.Round)
                }
                drawCornerBracket(tl, tr, bl)
                drawCornerBracket(tr, tl, br)
                drawCornerBracket(br, tr, bl)
                drawCornerBracket(bl, tl, br)

                // Density-scaled tap-to-focus reticle
                focusTapPoint?.let { fp ->
                    drawCircle(color = Color(0xFFFDE047), radius = 24.dp.toPx(), center = fp, style = Stroke(width = 2.dp.toPx()))
                    drawCircle(color = Color(0xFFFDE047).copy(alpha = 0.8f), radius = 3.dp.toPx(), center = fp)
                }
            }

            // Shutter Flash feedback overlay
            if (flashAlpha > 0.01f) {
                Box(
                    modifier = Modifier
                        .fillMaxSize()
                        .background(Color.White.copy(alpha = flashAlpha))
                )
            }
        }

        // Top Control Bar
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .statusBarsPadding()
                .padding(horizontal = 12.dp, vertical = 8.dp)
                .align(Alignment.TopCenter),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically
        ) {
            IconButton(
                onClick = onBack,
                modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
            ) {
                Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = strings.back, tint = Color.White)
            }

            Surface(
                shape = RoundedCornerShape(20.dp),
                color = if (docDetected) Color(0xDD0F766E) else Color.Black.copy(alpha = 0.55f)
            ) {
                Text(
                    text = if (docDetected) strings.scanDocDetected else strings.scanAlignDoc,
                    color = Color.White,
                    style = MaterialTheme.typography.labelMedium,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 6.dp)
                )
            }

            Row(horizontalArrangement = Arrangement.spacedBy(4.dp), verticalAlignment = Alignment.CenterVertically) {
                IconButton(
                    onClick = { showGrid = !showGrid },
                    modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), CircleShape)
                ) {
                    Icon(
                        imageVector = if (showGrid) Icons.Filled.GridOn else Icons.Filled.GridOff,
                        contentDescription = "Grid",
                        tint = if (showGrid) Color(0xFF2DD4BF) else Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
                if (hasFlashUnit && !useFrontCamera) {
                    IconButton(
                        onClick = {
                            torchOn = !torchOn
                            boundCamera?.cameraControl?.enableTorch(torchOn)
                        },
                        modifier = Modifier
                            .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                            .testTag("scan_flash_btn")
                    ) {
                        Icon(
                            imageVector = if (torchOn) Icons.Filled.FlashOn else Icons.Filled.FlashOff,
                            contentDescription = if (torchOn) strings.scanFlashOn else strings.scanFlashOff,
                            tint = if (torchOn) Color(0xFFFDE047) else Color.White,
                            modifier = Modifier.size(20.dp)
                        )
                    }
                }
                IconButton(
                    onClick = { useFrontCamera = !useFrontCamera },
                    modifier = Modifier
                        .background(Color.Black.copy(alpha = 0.45f), CircleShape)
                        .testTag("scan_switch_camera_btn")
                ) {
                    Icon(
                        Icons.Filled.FlipCameraAndroid,
                        contentDescription = strings.scanSwitchCamera,
                        tint = Color.White,
                        modifier = Modifier.size(20.dp)
                    )
                }
                Box {
                    TextButton(
                        onClick = { resMenuOpen = true },
                        modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(16.dp))
                    ) {
                        val resBadge = when (selectedResolution) {
                            CameraResolution.HIGH -> "HD"
                            CameraResolution.STANDARD -> "STD"
                            CameraResolution.COMPACT -> "ECO"
                        }
                        Text(resBadge, color = Color.White, style = MaterialTheme.typography.labelSmall)
                    }
                    DropdownMenu(expanded = resMenuOpen, onDismissRequest = { resMenuOpen = false }) {
                        CameraResolution.entries.forEach { res ->
                            DropdownMenuItem(
                                text = { Text(res.label) },
                                onClick = {
                                    resMenuOpen = false
                                    selectedResolution = res
                                    viewModel.setCameraResolution(res)
                                }
                            )
                        }
                    }
                }
            }
        }

        // Bottom Controls + Filmstrip
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.BottomCenter)
                .background(Color.Black.copy(alpha = 0.70f))
                .navigationBarsPadding()
                .padding(horizontal = 16.dp, vertical = 12.dp)
        ) {
            // Exposure Slider
            boundCamera?.cameraInfo?.exposureState?.let { exp ->
                if (exp.isExposureCompensationSupported) {
                    val range = exp.exposureCompensationRange
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(strings.scanExposure, color = Color.White, style = MaterialTheme.typography.labelSmall)
                        Spacer(modifier = Modifier.width(8.dp))
                        Slider(
                            value = exposureIndex.toFloat(),
                            onValueChange = {
                                exposureIndex = it.toInt()
                                boundCamera?.cameraControl?.setExposureCompensationIndex(exposureIndex)
                            },
                            valueRange = range.lower.toFloat()..range.upper.toFloat(),
                            modifier = Modifier.weight(1f)
                        )
                    }
                }
            }

            // Captured Pages Filmstrip
            if (capturedFiles.isNotEmpty()) {
                LazyRow(
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                    modifier = Modifier.padding(bottom = 10.dp)
                ) {
                    itemsIndexed(capturedFiles) { idx, file ->
                        Box(modifier = Modifier.size(62.dp, 80.dp)) {
                            AsyncImage(
                                model = file,
                                contentDescription = "Page ${idx + 1}",
                                contentScale = ContentScale.Crop,
                                modifier = Modifier
                                    .fillMaxSize()
                                    .clip(RoundedCornerShape(8.dp))
                                    .border(1.5.dp, Color(0xFF2DD4BF), RoundedCornerShape(8.dp))
                            )
                            Surface(
                                color = Color.Black.copy(alpha = 0.72f),
                                shape = RoundedCornerShape(bottomEnd = 6.dp),
                                modifier = Modifier.align(Alignment.TopStart)
                            ) {
                                Text(
                                    text = "${idx + 1}",
                                    color = Color.White,
                                    style = MaterialTheme.typography.labelSmall,
                                    modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                                )
                            }
                            Box(
                                contentAlignment = Alignment.TopEnd,
                                modifier = Modifier
                                    .align(Alignment.TopEnd)
                                    .minimumInteractiveComponentSize()
                                    .clickable {
                                        if (idx in capturedFiles.indices) {
                                            val removed = capturedFiles.removeAt(idx)
                                            viewModel.container.storage.secureDeleteFile(removed)
                                        }
                                    }
                            ) {
                                Box(
                                    contentAlignment = Alignment.Center,
                                    modifier = Modifier
                                        .size(22.dp)
                                        .background(Color.Black.copy(alpha = 0.78f), CircleShape)
                                ) {
                                    Icon(
                                        Icons.Filled.Close,
                                        contentDescription = strings.delete,
                                        tint = Color.White,
                                        modifier = Modifier.size(14.dp)
                                    )
                                }
                            }
                        }
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically
            ) {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(
                        onClick = {
                            galleryLauncher.launch(PickVisualMediaRequest(ActivityResultContracts.PickVisualMedia.ImageOnly))
                        },
                        modifier = Modifier.testTag("scan_gallery_btn")
                    ) {
                        Icon(Icons.Filled.AddPhotoAlternate, contentDescription = strings.scanGalleryImport, tint = Color.White)
                    }
                    Text(strings.scanGalleryImport, color = Color.White, style = MaterialTheme.typography.labelSmall)
                }

                // Auto Capture Toggle
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    IconButton(
                        onClick = {
                            autoCaptureEnabled = !autoCaptureEnabled
                            viewModel.setAutoCapture(autoCaptureEnabled)
                        },
                        modifier = Modifier.testTag("scan_auto_toggle_btn")
                    ) {
                        Icon(
                            Icons.Filled.AutoAwesome,
                            contentDescription = strings.scanAutoCapture,
                            tint = if (autoCaptureEnabled) Color(0xFF2DD4BF) else Color.White
                        )
                    }
                    Text(
                        strings.scanAutoCapture,
                        color = if (autoCaptureEnabled) Color(0xFF2DD4BF) else Color.White,
                        style = MaterialTheme.typography.labelSmall
                    )
                }

                // Big Shutter Button with live Auto-Capture Progress Ring
                Box(contentAlignment = Alignment.Center, modifier = Modifier.size(80.dp)) {
                    if (autoCaptureEnabled && stableProgress > 0.01f) {
                        CircularProgressIndicator(
                            progress = { stableProgress },
                            color = Color(0xFF2DD4BF),
                            trackColor = Color.White.copy(alpha = 0.25f),
                            strokeWidth = 4.dp,
                            modifier = Modifier.size(80.dp)
                        )
                    }
                    Surface(
                        shape = CircleShape,
                        color = if (isCapturing) Color(0xFFE2E8F0) else Color.White,
                        modifier = Modifier
                            .size(68.dp)
                            .border(4.dp, if (docDetected) Color(0xFF2DD4BF) else Color.White.copy(alpha = 0.7f), CircleShape)
                            .clickable(enabled = !isCapturing) { triggerCapture() }
                            .testTag("scan_shutter_btn")
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            if (isCapturing) {
                                CircularProgressIndicator(modifier = Modifier.size(26.dp), strokeWidth = 2.5.dp)
                            } else {
                                Icon(Icons.Filled.CameraAlt, contentDescription = strings.scanManualCapture, tint = Color(0xFF0F172A))
                            }
                        }
                    }
                }

                // Finish / Proceed to Editor
                if (capturedFiles.isNotEmpty()) {
                    Button(
                        enabled = !isFinishing && !mainUiState.isBusy && !isCapturing,
                        onClick = {
                            if (isFinishing || mainUiState.isBusy) return@Button
                            isFinishing = true
                            val list = capturedFiles.toList()
                            if (appendToDocId != null) {
                                viewModel.appendCapturedFilesToDocument(appendToDocId, list) {
                                    isFinishing = false
                                    onProceedToEditor(appendToDocId)
                                }
                            } else {
                                viewModel.createDocumentFromCapturedFiles(list) { newDocId ->
                                    isFinishing = false
                                    onProceedToEditor(newDocId)
                                }
                            }
                        },
                        modifier = Modifier.testTag("scan_finish_btn")
                    ) {
                        Icon(Icons.Filled.Check, contentDescription = null)
                        Spacer(modifier = Modifier.width(4.dp))
                        Text(strings.scanFinishPages(capturedFiles.size))
                    }
                } else {
                    Spacer(modifier = Modifier.width(88.dp))
                }
            }
        }
    }
}
