package com.todoassistant.ui.sync

import android.Manifest
import android.content.ClipboardManager
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.provider.Settings
import android.util.Log
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.CameraAlt
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.ContentPaste
import androidx.compose.material.icons.rounded.FlashlightOff
import androidx.compose.material.icons.rounded.FlashlightOn
import androidx.compose.material.icons.rounded.Settings
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.FilledTonalIconButton
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Scaffold
import androidx.compose.material3.SnackbarHost
import androidx.compose.material3.SnackbarHostState
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.material3.TopAppBarDefaults
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.core.content.ContextCompat
import androidx.hilt.lifecycle.viewmodel.compose.hiltViewModel
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.ViewModel
import androidx.lifecycle.compose.LifecycleEventEffect
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.viewModelScope
import com.google.zxing.BarcodeFormat
import com.google.zxing.BinaryBitmap
import com.google.zxing.DecodeHintType
import com.google.zxing.MultiFormatReader
import com.google.zxing.NotFoundException
import com.google.zxing.PlanarYUVLuminanceSource
import com.google.zxing.common.HybridBinarizer
import com.todoassistant.domain.PairingUri
import com.todoassistant.domain.SyncPeer
import com.todoassistant.sync.SyncEngine
import com.todoassistant.ui.components.IosGroupedCard
import com.todoassistant.ui.components.IosSegmentedControl
import com.todoassistant.ui.components.TodoMotion
import com.todoassistant.ui.theme.TodoTheme
import dagger.hilt.android.lifecycle.HiltViewModel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import javax.inject.Inject

private enum class PairingTab(val labelZh: String) {
    SCAN("扫码配对"),
    PASTE("粘贴配对码"),
}

data class PairingUiState(
    val isPairing: Boolean = false,
    val pairedPeer: SyncPeer? = null,
    val errorMessage: String? = null,
)

@HiltViewModel
class PairingViewModel @Inject constructor(
    private val syncEngine: SyncEngine,
) : ViewModel() {

    private val _uiState = MutableStateFlow(PairingUiState())
    val uiState: StateFlow<PairingUiState> = _uiState.asStateFlow()

    private var lastFailedQrUri: String? = null
    private var lastFailedAtMs: Long = 0L

    fun pairFromScannedQr(rawUri: String) {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty()) return
        val now = System.currentTimeMillis()
        // Prevent infinite retry storm when camera remains pointed at an invalid/expired QR code.
        if (trimmed == lastFailedQrUri && (now - lastFailedAtMs) < FAILED_QR_COOLDOWN_MS) {
            return
        }
        pairFromUri(trimmed, isQrScan = true)
    }

    fun pairFromUri(rawUri: String, isQrScan: Boolean = false) {
        val trimmed = rawUri.trim()
        if (trimmed.isEmpty() || _uiState.value.isPairing || _uiState.value.pairedPeer != null) {
            return
        }
        viewModelScope.launch {
            _uiState.update { it.copy(isPairing = true, errorMessage = null) }
            val result = syncEngine.pairFromUri(trimmed)
            result.onSuccess { peer ->
                lastFailedQrUri = null
                lastFailedAtMs = 0L
                _uiState.update {
                    it.copy(
                        isPairing = false,
                        pairedPeer = peer,
                        errorMessage = null,
                    )
                }
            }.onFailure { err ->
                if (isQrScan) {
                    lastFailedQrUri = trimmed
                    lastFailedAtMs = System.currentTimeMillis()
                }
                _uiState.update {
                    it.copy(
                        isPairing = false,
                        errorMessage = err.message ?: "配对失败，请确认二维码未过期并重试",
                    )
                }
            }
        }
    }

    fun clearError() {
        lastFailedQrUri = null
        lastFailedAtMs = 0L
        _uiState.update { it.copy(errorMessage = null) }
    }

    companion object {
        private const val FAILED_QR_COOLDOWN_MS = 5_000L
    }
}

@Composable
fun PairingScreen(
    onBack: () -> Unit,
    viewModel: PairingViewModel = hiltViewModel(),
) {
    val uiState by viewModel.uiState.collectAsStateWithLifecycle()
    val colors = TodoTheme.colors
    val context = LocalContext.current
    val snackbarHostState = remember { SnackbarHostState() }
    val scope = rememberCoroutineScope()

    var selectedTab by rememberSaveable { mutableStateOf(PairingTab.SCAN) }
    var manualUri by rememberSaveable { mutableStateOf("") }
    var hasRequestedPermissionOnce by rememberSaveable { mutableStateOf(false) }
    var hasExited by remember { mutableStateOf(false) }

    var hasCameraPermission by remember {
        mutableStateOf(
            ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED,
        )
    }

    fun finishOnce() {
        if (!hasExited) {
            hasExited = true
            onBack()
        }
    }

    LifecycleEventEffect(Lifecycle.Event.ON_RESUME) {
        hasCameraPermission = ContextCompat.checkSelfPermission(
            context,
            Manifest.permission.CAMERA,
        ) == PackageManager.PERMISSION_GRANTED
    }

    val permissionLauncher = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.RequestPermission(),
    ) { granted ->
        hasRequestedPermissionOnce = true
        hasCameraPermission = granted
    }

    LaunchedEffect(uiState.pairedPeer) {
        if (uiState.pairedPeer != null) {
            delay(1_500L)
            finishOnce()
        }
    }

    Scaffold(
        containerColor = colors.canvas,
        snackbarHost = { SnackbarHost(snackbarHostState) },
        topBar = {
            TopAppBar(
                colors = TopAppBarDefaults.topAppBarColors(
                    containerColor = colors.canvas,
                    titleContentColor = colors.textPrimary,
                ),
                title = {
                    Text(
                        text = "配对 Windows 电脑",
                        style = MaterialTheme.typography.titleLarge,
                        fontWeight = FontWeight.SemiBold,
                    )
                },
                navigationIcon = {
                    IconButton(onClick = ::finishOnce) {
                        Icon(
                            imageVector = Icons.AutoMirrored.Rounded.ArrowBack,
                            contentDescription = "返回",
                        )
                    }
                },
            )
        },
    ) { innerPadding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(innerPadding)
                .imePadding(),
        ) {
            if (uiState.pairedPeer != null) {
                PairingSuccessContent(
                    peer = uiState.pairedPeer!!,
                    onDone = ::finishOnce,
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(24.dp),
                )
            } else {
                IosSegmentedControl(
                    options = PairingTab.entries,
                    selectedOption = selectedTab,
                    onSelect = { selectedTab = it },
                    labelProvider = { it.labelZh },
                    modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                )

                AnimatedVisibility(visible = uiState.isPairing, enter = fadeIn(), exit = fadeOut()) {
                    IosGroupedCard(
                        containerColor = colors.accentContainer,
                        borderColor = colors.accent.copy(alpha = 0.25f),
                        contentPadding = PaddingValues(14.dp),
                        modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                    ) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(12.dp),
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(20.dp),
                                strokeWidth = 2.2.dp,
                                color = colors.accent,
                            )
                            Text(
                                text = "正在与电脑完成加密配对并同步数据…",
                                style = MaterialTheme.typography.bodyMedium,
                                fontWeight = FontWeight.Medium,
                                color = colors.onAccentContainer,
                            )
                        }
                    }
                }

                AnimatedVisibility(visible = uiState.errorMessage != null, enter = fadeIn(), exit = fadeOut()) {
                    uiState.errorMessage?.let { error ->
                        IosGroupedCard(
                            containerColor = colors.dangerContainer,
                            borderColor = colors.danger.copy(alpha = 0.3f),
                            contentPadding = PaddingValues(horizontal = 14.dp, vertical = 10.dp),
                            modifier = Modifier.padding(horizontal = 16.dp, vertical = 6.dp),
                        ) {
                            Row(
                                modifier = Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.Top,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                Column(
                                    modifier = Modifier.weight(1f),
                                    verticalArrangement = Arrangement.spacedBy(3.dp),
                                ) {
                                    Text(
                                        text = "配对未成功",
                                        style = MaterialTheme.typography.titleSmall,
                                        color = colors.onDangerContainer,
                                    )
                                    Text(
                                        text = error,
                                        style = MaterialTheme.typography.bodySmall,
                                        color = colors.onDangerContainer,
                                    )
                                }
                                IconButton(
                                    onClick = viewModel::clearError,
                                    modifier = Modifier.size(28.dp),
                                ) {
                                    Icon(
                                        imageVector = Icons.Rounded.Close,
                                        contentDescription = "关闭错误提示",
                                        tint = colors.onDangerContainer,
                                        modifier = Modifier.size(16.dp),
                                    )
                                }
                            }
                        }
                    }
                }

                when (selectedTab) {
                    PairingTab.SCAN -> {
                        if (hasCameraPermission) {
                            QrScannerTab(
                                isPaused = uiState.isPairing || uiState.pairedPeer != null,
                                onQrScanned = { scanned ->
                                    viewModel.pairFromScannedQr(scanned)
                                },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(horizontal = 16.dp, vertical = 8.dp),
                            )
                        } else {
                            CameraPermissionPrompt(
                                showSettingsShortcut = hasRequestedPermissionOnce,
                                onRequestPermission = {
                                    permissionLauncher.launch(Manifest.permission.CAMERA)
                                },
                                onOpenSystemSettings = {
                                    runCatching {
                                        val intent = Intent(
                                            Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                                            Uri.parse("package:${context.packageName}"),
                                        ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                                        context.startActivity(intent)
                                    }
                                },
                                onSwitchToPaste = { selectedTab = PairingTab.PASTE },
                                modifier = Modifier
                                    .fillMaxSize()
                                    .padding(20.dp),
                            )
                        }
                    }

                    PairingTab.PASTE -> {
                        PastePairingCodeTab(
                            value = manualUri,
                            onValueChange = {
                                manualUri = it
                                if (uiState.errorMessage != null) viewModel.clearError()
                            },
                            isPairing = uiState.isPairing,
                            onPasteClipboard = {
                                val cm = context.getSystemService(ClipboardManager::class.java)
                                val clipText = cm?.primaryClip
                                    ?.takeIf { it.itemCount > 0 }
                                    ?.getItemAt(0)
                                    ?.coerceToText(context)
                                    ?.toString()
                                    ?.trim()
                                when {
                                    clipText.isNullOrBlank() -> {
                                        scope.launch {
                                            snackbarHostState.showSnackbar("剪贴板为空，请先在电脑端复制配对码")
                                        }
                                    }
                                    !clipText.startsWith(PairingUri.PREFIX, ignoreCase = true) -> {
                                        manualUri = clipText
                                        viewModel.clearError()
                                        scope.launch {
                                            snackbarHostState.showSnackbar("已粘贴内容，但似乎不是有效的配对码格式")
                                        }
                                    }
                                    else -> {
                                        manualUri = clipText
                                        viewModel.clearError()
                                        scope.launch {
                                            snackbarHostState.showSnackbar("已粘贴配对码")
                                        }
                                    }
                                }
                            },
                            onConfirm = { viewModel.pairFromUri(manualUri) },
                            modifier = Modifier
                                .fillMaxSize()
                                .padding(horizontal = 16.dp, vertical = 8.dp),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun PairingSuccessContent(
    peer: SyncPeer,
    onDone: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    var appeared by remember { mutableStateOf(false) }
    LaunchedEffect(Unit) { appeared = true }
    val scale by animateFloatAsState(
        targetValue = if (appeared) 1f else 0.6f,
        animationSpec = TodoMotion.SnappySpring,
        label = "pair_success_scale",
    )

    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        Box(
            modifier = Modifier
                .size(80.dp)
                .scale(scale)
                .clip(CircleShape)
                .background(colors.successContainer),
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                imageVector = Icons.Rounded.CheckCircle,
                contentDescription = null,
                tint = colors.success,
                modifier = Modifier.size(48.dp),
            )
        }
        Spacer(modifier = Modifier.height(18.dp))
        Text(
            text = "已成功配对",
            style = MaterialTheme.typography.headlineSmall,
            fontWeight = FontWeight.Bold,
            color = colors.textPrimary,
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = peer.serverDeviceName,
            style = MaterialTheme.typography.titleMedium,
            color = colors.accent,
        )
        peer.lastKnownEndpoint?.let { ep ->
            Spacer(modifier = Modifier.height(2.dp))
            Text(
                text = ep,
                style = MaterialTheme.typography.bodySmall,
                fontFamily = FontFamily.Monospace,
                color = colors.textSecondary,
            )
        }
        Spacer(modifier = Modifier.height(24.dp))
        Button(
            onClick = onDone,
            shape = RoundedCornerShape(12.dp),
            colors = ButtonDefaults.buttonColors(
                containerColor = colors.accent,
                contentColor = Color.White,
            ),
        ) {
            Text("完成")
        }
    }
}

@Composable
private fun CameraPermissionPrompt(
    showSettingsShortcut: Boolean,
    onRequestPermission: () -> Unit,
    onOpenSystemSettings: () -> Unit,
    onSwitchToPaste: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center,
    ) {
        IosGroupedCard(contentPadding = PaddingValues(24.dp)) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Box(
                    modifier = Modifier
                        .size(60.dp)
                        .clip(CircleShape)
                        .background(colors.accentContainer),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        imageVector = Icons.Rounded.CameraAlt,
                        contentDescription = null,
                        tint = colors.accent,
                        modifier = Modifier.size(30.dp),
                    )
                }
                Text(
                    text = "需要相机权限以扫描配对二维码",
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    color = colors.textPrimary,
                    textAlign = TextAlign.Center,
                )
                Text(
                    text = "完全离线识别二维码。请打开 Windows 端「设置 → 局域网同步」显示二维码后扫码。",
                    style = MaterialTheme.typography.bodySmall,
                    color = colors.textSecondary,
                    textAlign = TextAlign.Center,
                )
                Spacer(modifier = Modifier.height(4.dp))
                Button(
                    onClick = onRequestPermission,
                    shape = RoundedCornerShape(12.dp),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("授予相机权限")
                }
                if (showSettingsShortcut) {
                    OutlinedButton(
                        onClick = onOpenSystemSettings,
                        shape = RoundedCornerShape(12.dp),
                        modifier = Modifier.fillMaxWidth(),
                    ) {
                        Icon(Icons.Rounded.Settings, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("前往系统设置开启权限")
                    }
                }
                FilledTonalButton(
                    onClick = onSwitchToPaste,
                    shape = RoundedCornerShape(12.dp),
                    colors = ButtonDefaults.filledTonalButtonColors(
                        containerColor = colors.inputFill,
                        contentColor = colors.textPrimary,
                    ),
                    modifier = Modifier.fillMaxWidth(),
                ) {
                    Text("改为粘贴配对码")
                }
            }
        }
    }
}

@Composable
private fun QrScannerTab(
    isPaused: Boolean,
    onQrScanned: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current

    var boundCamera by remember { mutableStateOf<Camera?>(null) }
    var torchEnabled by remember { mutableStateOf(false) }
    var cameraError by remember { mutableStateOf<String?>(null) }

    val pausedFlag = remember { AtomicBoolean(false) }
    pausedFlag.set(isPaused)

    val previewView = remember {
        PreviewView(context).apply {
            implementationMode = PreviewView.ImplementationMode.COMPATIBLE
        }
    }

    val scanTransition = rememberInfiniteTransition(label = "qr_scan_beam")
    val beamFraction by scanTransition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 2_100, easing = LinearEasing),
            repeatMode = RepeatMode.Reverse,
        ),
        label = "qr_beam_y",
    )

    DisposableEffect(lifecycleOwner) {
        val analysisExecutor = Executors.newSingleThreadExecutor { runnable ->
            Thread(runnable, "TodoQrAnalysis").apply { isDaemon = true }
        }
        val mainExecutor = ContextCompat.getMainExecutor(context)
        val cameraProviderFuture = ProcessCameraProvider.getInstance(context)
        val qrAnalyzer = ZxingQrAnalyzer(
            isPaused = { pausedFlag.get() },
            onQrDetected = { raw ->
                if (raw.startsWith(PairingUri.PREFIX, ignoreCase = true)) {
                    mainExecutor.execute { onQrScanned(raw) }
                }
            },
        )

        var cameraProvider: ProcessCameraProvider? = null
        cameraProviderFuture.addListener(
            {
                runCatching {
                    val provider = cameraProviderFuture.get()
                    cameraProvider = provider

                    val preview = Preview.Builder().build().also {
                        it.surfaceProvider = previewView.surfaceProvider
                    }
                    val imageAnalysis = ImageAnalysis.Builder()
                        .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                        .build()
                        .also { it.setAnalyzer(analysisExecutor, qrAnalyzer) }

                    provider.unbindAll()
                    boundCamera = provider.bindToLifecycle(
                        lifecycleOwner,
                        CameraSelector.DEFAULT_BACK_CAMERA,
                        preview,
                        imageAnalysis,
                    )
                    cameraError = null
                }.onFailure { err ->
                    Log.e(TAG, "CameraX bind failed: ${err.message}", err)
                    cameraError = "无法启动相机：${err.message ?: "未知错误"}"
                }
            },
            mainExecutor,
        )

        onDispose {
            runCatching { boundCamera?.cameraControl?.enableTorch(false) }
            runCatching { cameraProvider?.unbindAll() }
            analysisExecutor.shutdown()
        }
    }

    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        Text(
            text = "将取景框对准 Windows 电脑端「同步配对」二维码",
            style = MaterialTheme.typography.bodyMedium,
            color = colors.textSecondary,
            textAlign = TextAlign.Center,
        )

        if (cameraError != null) {
            IosGroupedCard(
                containerColor = colors.dangerContainer,
                contentPadding = PaddingValues(16.dp),
            ) {
                Text(
                    text = cameraError!!,
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.onDangerContainer,
                )
            }
        } else {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(22.dp)),
                contentAlignment = Alignment.Center,
            ) {
                AndroidView(
                    factory = { previewView },
                    modifier = Modifier.fillMaxSize(),
                )

                // Darkened iOS-style viewfinder overlay + glowing corner brackets + animated scan beam
                val bracketColor = colors.accent
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val frameSize = size.minDimension * 0.68f
                    val left = (size.width - frameSize) / 2f
                    val top = (size.height - frameSize) / 2f
                    val right = left + frameSize
                    val bottom = top + frameSize
                    val maskColor = Color.Black.copy(alpha = 0.48f)

                    // 4 scrim rectangles surrounding the clear center viewfinder
                    drawRect(maskColor, Offset.Zero, Size(size.width, top))
                    drawRect(maskColor, Offset(0f, bottom), Size(size.width, size.height - bottom))
                    drawRect(maskColor, Offset(0f, top), Size(left, frameSize))
                    drawRect(maskColor, Offset(right, top), Size(size.width - right, frameSize))

                    // Animated scan beam inside viewfinder
                    if (!isPaused) {
                        val beamY = top + 10.dp.toPx() + (frameSize - 20.dp.toPx()) * beamFraction
                        drawLine(
                            brush = Brush.horizontalGradient(
                                colors = listOf(
                                    Color.Transparent,
                                    bracketColor.copy(alpha = 0.85f),
                                    Color.White.copy(alpha = 0.95f),
                                    bracketColor.copy(alpha = 0.85f),
                                    Color.Transparent,
                                ),
                                startX = left + 12.dp.toPx(),
                                endX = right - 12.dp.toPx(),
                            ),
                            start = Offset(left + 12.dp.toPx(), beamY),
                            end = Offset(right - 12.dp.toPx(), beamY),
                            strokeWidth = 2.5.dp.toPx(),
                            cap = StrokeCap.Round,
                        )
                    }

                    // Glowing corner L-brackets
                    val cornerLen = 26.dp.toPx()
                    val strokeW = 3.5.dp.toPx()
                    val corners = listOf(
                        Triple(Offset(left, top), Offset(left + cornerLen, top), Offset(left, top + cornerLen)),
                        Triple(Offset(right, top), Offset(right - cornerLen, top), Offset(right, top + cornerLen)),
                        Triple(Offset(left, bottom), Offset(left + cornerLen, bottom), Offset(left, bottom - cornerLen)),
                        Triple(Offset(right, bottom), Offset(right - cornerLen, bottom), Offset(right, bottom - cornerLen)),
                    )
                    corners.forEach { (origin, hEnd, vEnd) ->
                        drawLine(bracketColor, origin, hEnd, strokeWidth = strokeW, cap = StrokeCap.Round)
                        drawLine(bracketColor, origin, vEnd, strokeWidth = strokeW, cap = StrokeCap.Round)
                    }
                }

                if (boundCamera?.cameraInfo?.hasFlashUnit() == true) {
                    FilledTonalIconButton(
                        onClick = {
                            val next = !torchEnabled
                            torchEnabled = next
                            boundCamera?.cameraControl?.enableTorch(next)
                        },
                        modifier = Modifier
                            .align(Alignment.BottomEnd)
                            .padding(14.dp),
                    ) {
                        Icon(
                            imageVector = if (torchEnabled) Icons.Rounded.FlashlightOn else Icons.Rounded.FlashlightOff,
                            contentDescription = if (torchEnabled) "关闭手电筒" else "打开手电筒",
                        )
                    }
                }
            }
        }

        IosGroupedCard(contentPadding = PaddingValues(14.dp)) {
            Text(
                text = "提示：若两台设备尚未在同一 Wi-Fi，可先切换至「粘贴配对码」，配对后再在设置中填写 Tailscale 地址。",
                style = MaterialTheme.typography.bodySmall,
                color = colors.textSecondary,
            )
        }
    }
}

@Composable
private fun PastePairingCodeTab(
    value: String,
    onValueChange: (String) -> Unit,
    isPairing: Boolean,
    onPasteClipboard: () -> Unit,
    onConfirm: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val colors = TodoTheme.colors
    Column(
        modifier = modifier.verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(14.dp),
    ) {
        IosGroupedCard(contentPadding = PaddingValues(16.dp)) {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(
                    text = "在 Windows 端点击「复制配对码」，然后粘贴到下方输入框：",
                    style = MaterialTheme.typography.bodyMedium,
                    color = colors.textSecondary,
                )

                OutlinedTextField(
                    value = value,
                    onValueChange = onValueChange,
                    label = { Text("配对码") },
                    placeholder = { Text("todoassist://pair?v=1&id=...") },
                    minLines = 3,
                    maxLines = 6,
                    shape = RoundedCornerShape(12.dp),
                    colors = OutlinedTextFieldDefaults.colors(
                        unfocusedContainerColor = colors.inputFill,
                        focusedContainerColor = colors.inputFill,
                        unfocusedBorderColor = Color.Transparent,
                        focusedBorderColor = colors.accent,
                    ),
                    textStyle = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    modifier = Modifier.fillMaxWidth(),
                )

                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    FilledTonalButton(
                        onClick = onPasteClipboard,
                        enabled = !isPairing,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.filledTonalButtonColors(
                            containerColor = colors.inputFill,
                            contentColor = colors.textPrimary,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Icon(Icons.Rounded.ContentPaste, contentDescription = null, modifier = Modifier.size(18.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("粘贴")
                    }

                    Button(
                        onClick = onConfirm,
                        enabled = value.isNotBlank() && !isPairing,
                        shape = RoundedCornerShape(12.dp),
                        colors = ButtonDefaults.buttonColors(
                            containerColor = colors.accent,
                            contentColor = Color.White,
                        ),
                        modifier = Modifier.weight(1f),
                    ) {
                        Text("确认配对")
                    }
                }
            }
        }
    }
}

private class ZxingQrAnalyzer(
    private val isPaused: () -> Boolean,
    private val onQrDetected: (String) -> Unit,
) : ImageAnalysis.Analyzer {

    private val reader = MultiFormatReader().apply {
        setHints(
            mapOf(
                DecodeHintType.POSSIBLE_FORMATS to listOf(BarcodeFormat.QR_CODE),
                DecodeHintType.TRY_HARDER to true,
                DecodeHintType.CHARACTER_SET to "UTF-8",
            ),
        )
    }

    override fun analyze(image: ImageProxy) {
        try {
            if (isPaused()) return
            val yPlane = image.planes.firstOrNull() ?: return
            val width = image.width
            val height = image.height
            if (width <= 0 || height <= 0) return

            val buffer = yPlane.buffer
            val rowStride = yPlane.rowStride
            val yBytes = ByteArray(width * height)
            if (rowStride == width) {
                buffer.get(yBytes, 0, minOf(yBytes.size, buffer.remaining()))
            } else {
                val rowBuf = ByteArray(rowStride)
                for (row in 0 until height) {
                    val remaining = buffer.remaining()
                    if (remaining <= 0) break
                    val toRead = minOf(rowStride, remaining)
                    buffer.get(rowBuf, 0, toRead)
                    System.arraycopy(rowBuf, 0, yBytes, row * width, minOf(width, toRead))
                }
            }

            val source = PlanarYUVLuminanceSource(
                yBytes,
                width,
                height,
                0,
                0,
                width,
                height,
                false,
            )
            val bitmap = BinaryBitmap(HybridBinarizer(source))
            val text = try {
                reader.decodeWithState(bitmap).text
            } catch (_: NotFoundException) {
                null
            } finally {
                reader.reset()
            }

            if (!text.isNullOrBlank()) {
                onQrDetected(text.trim())
            }
        } catch (t: Throwable) {
            Log.d(TAG, "QR decode skipped frame: ${t.message}")
        } finally {
            image.close()
        }
    }
}

private const val TAG = "TodoQrPairing"
