package com.oriva.feature.settings

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.view.SurfaceHolder
import android.view.SurfaceView
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.core.content.ContextCompat
import java.util.concurrent.atomic.AtomicBoolean

@Composable
internal fun QrCodeScannerDialog(
    onResult: (String) -> Unit,
    onPickFromGallery: () -> Unit,
    onDismiss: () -> Unit,
    title: String = "扫描连接二维码",
    hint: String = "将网页端或部署完成页的二维码放入框内即可连接",
) {
    val context = LocalContext.current
    val latestOnResult by rememberUpdatedState(onResult)
    var cameraError by remember { mutableStateOf<String?>(null) }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false),
    ) {
        Surface(
            modifier = Modifier.fillMaxSize(),
            color = Color.Black,
        ) {
            Box(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.systemBars)) {
                if (cameraError == null) {
                    Camera2QrPreview(
                        context = context,
                        onDecoded = { latestOnResult(it) },
                        onFailure = { cameraError = it },
                        modifier = Modifier.fillMaxSize(),
                    )
                    Box(
                        Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center,
                    ) {
                        Box(
                            Modifier
                                .size(240.dp)
                                .border(BorderStroke(2.dp, Color.White.copy(alpha = 0.9f)), RoundedCornerShape(18.dp))
                        )
                    }
                } else {
                    Column(
                        Modifier.fillMaxSize().padding(32.dp),
                        verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        Text(cameraError.orEmpty(), color = Color.White, style = MaterialTheme.typography.bodyLarge)
                        Spacer(Modifier.height(16.dp))
                        Button(onClick = {
                            onDismiss()
                            onPickFromGallery()
                        }) { Text("从相册识别二维码") }
                    }
                }

                Row(
                    Modifier.fillMaxWidth().padding(16.dp).align(Alignment.TopCenter),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween,
                ) {
                    IconButton(
                        onClick = onDismiss,
                        modifier = Modifier.background(Color.Black.copy(alpha = 0.45f), RoundedCornerShape(50)),
                    ) {
                        Icon(Icons.Filled.Close, contentDescription = "关闭扫码", tint = Color.White)
                    }
                    Text(
                        title,
                        color = Color.White,
                        style = MaterialTheme.typography.titleMedium,
                    )
                    Spacer(Modifier.size(48.dp))
                }

                Column(
                    Modifier.fillMaxWidth().align(Alignment.BottomCenter).padding(24.dp),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    Text(
                        hint,
                        color = Color.White.copy(alpha = 0.85f),
                        style = MaterialTheme.typography.bodyMedium,
                    )
                    OutlinedButton(
                        onClick = {
                            onDismiss()
                            onPickFromGallery()
                        },
                        border = BorderStroke(1.dp, Color.White.copy(alpha = 0.6f)),
                    ) {
                        Text("从相册选择二维码图片", color = Color.White)
                    }
                }
            }
        }
    }
}

@Composable
private fun Camera2QrPreview(
    context: Context,
    onDecoded: (String) -> Unit,
    onFailure: (String) -> Unit,
    modifier: Modifier = Modifier,
) {
    val surfaceView = remember { SurfaceView(context) }
    val latestOnDecoded by rememberUpdatedState(onDecoded)
    val latestOnFailure by rememberUpdatedState(onFailure)

    DisposableEffect(context, surfaceView) {
        val manager = context.getSystemService(Context.CAMERA_SERVICE) as? CameraManager
        if (manager == null) {
            latestOnFailure("当前设备不支持相机，请从相册识别二维码或粘贴地址")
            return@DisposableEffect onDispose {}
        }
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            latestOnFailure("未获得相机权限，可从相册识别二维码或粘贴地址")
            return@DisposableEffect onDispose {}
        }
        val cameraId = runCatching {
            val ids = manager.cameraIdList
            ids.firstOrNull { id ->
                manager.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: ids.firstOrNull()
        }.getOrNull()
        if (cameraId == null) {
            latestOnFailure("未检测到可用相机，请从相册识别二维码或粘贴地址")
            return@DisposableEffect onDispose {}
        }

        val thread = HandlerThread("oriva-qr-camera").apply { start() }
        val bgHandler = Handler(thread.looper)
        val mainHandler = Handler(Looper.getMainLooper())
        val delivered = AtomicBoolean(false)
        var lastScanAt = 0L
        var cameraDevice: CameraDevice? = null
        var captureSession: CameraCaptureSession? = null
        var imageReader: ImageReader? = null
        var closed = false

        val analysisSize = runCatching {
            val map = manager.getCameraCharacteristics(cameraId).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val sizes = map?.getOutputSizes(ImageFormat.YUV_420_888).orEmpty()
            sizes.filter { it.width in 480..1280 && it.height in 360..960 }
                .maxByOrNull { it.width * it.height }
                ?: sizes.minByOrNull { it.width * it.height }
        }.getOrNull()
        val imgW = analysisSize?.width ?: 640
        val imgH = analysisSize?.height ?: 480

        val reader = ImageReader.newInstance(imgW, imgH, ImageFormat.YUV_420_888, 2).also {
            imageReader = it
        }
        reader.setOnImageAvailableListener({ r ->
            val image = runCatching { r.acquireLatestImage() }.getOrNull() ?: return@setOnImageAvailableListener
            try {
                if (closed || delivered.get()) return@setOnImageAvailableListener
                val now = System.currentTimeMillis()
                if (now - lastScanAt < 180L) return@setOnImageAvailableListener
                lastScanAt = now
                val plane = image.planes.firstOrNull() ?: return@setOnImageAvailableListener
                val width = image.width
                val height = image.height
                val rowStride = plane.rowStride
                val buffer = plane.buffer
                val yBytes = ByteArray(width * height)
                if (rowStride == width) {
                    buffer.get(yBytes)
                } else {
                    for (row in 0 until height) {
                        buffer.position(row * rowStride)
                        buffer.get(yBytes, row * width, width)
                    }
                }
                val text = ConnectionQr.decodeYuvOrNull(width, height, yBytes)
                if (text != null && delivered.compareAndSet(false, true)) {
                    mainHandler.post { if (!closed) latestOnDecoded(text) }
                }
            } finally {
                runCatching { image.close() }
            }
        }, bgHandler)

        fun startCapture(device: CameraDevice, surfaceHolder: SurfaceHolder) {
            if (closed || !surfaceHolder.surface.isValid) return
            runCatching {
                val previewSurface = surfaceHolder.surface
                val readerSurface = reader.surface
                val request = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                    addTarget(previewSurface)
                    addTarget(readerSurface)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                }
                val callback = object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        if (closed) { session.close(); return }
                        captureSession = session
                        runCatching { session.setRepeatingRequest(request.build(), null, bgHandler) }
                            .onFailure { mainHandler.post { if (!closed) latestOnFailure("相机预览启动失败") } }
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        mainHandler.post { if (!closed) latestOnFailure("相机配置失败，可从相册识别二维码") }
                    }
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                    val configs = listOf(OutputConfiguration(previewSurface), OutputConfiguration(readerSurface))
                    device.createCaptureSession(
                        SessionConfiguration(SessionConfiguration.SESSION_REGULAR, configs, { it.run() }, callback)
                    )
                } else {
                    @Suppress("DEPRECATION")
                    device.createCaptureSession(listOf(previewSurface, readerSurface), callback, bgHandler)
                }
            }.onFailure {
                mainHandler.post { if (!closed) latestOnFailure("无法开启相机预览，可从相册识别二维码") }
            }
        }

        val holderCallback = object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                cameraDevice?.let { startCapture(it, holder) }
            }
            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
            override fun surfaceDestroyed(holder: SurfaceHolder) = Unit
        }
        surfaceView.holder.addCallback(holderCallback)

        runCatching {
            openCameraChecked(
                manager = manager,
                cameraId = cameraId,
                stateCallback = object : CameraDevice.StateCallback() {
                    override fun onOpened(camera: CameraDevice) {
                        if (closed) { camera.close(); return }
                        cameraDevice = camera
                        if (surfaceView.holder.surface.isValid) {
                            startCapture(camera, surfaceView.holder)
                        }
                    }
                    override fun onDisconnected(camera: CameraDevice) { camera.close() }
                    override fun onError(camera: CameraDevice, error: Int) {
                        camera.close()
                        mainHandler.post { if (!closed) latestOnFailure("相机不可用（错误 $error），可从相册识别二维码") }
                    }
                },
                handler = bgHandler,
            )
        }.onFailure {
            latestOnFailure("无法打开相机，可从相册识别二维码或粘贴地址")
        }

        onDispose {
            closed = true
            surfaceView.holder.removeCallback(holderCallback)
            runCatching { captureSession?.close() }
            runCatching { cameraDevice?.close() }
            runCatching { reader.close() }
            thread.quitSafely()
        }
    }

    AndroidView(factory = { surfaceView }, modifier = modifier)
}

// Permission is checked at the start of DisposableEffect; caller handles SecurityException via runCatching.
@SuppressLint("MissingPermission")
private fun openCameraChecked(
    manager: CameraManager,
    cameraId: String,
    stateCallback: CameraDevice.StateCallback,
    handler: Handler,
) {
    manager.openCamera(cameraId, stateCallback, handler)
}
