package com.pureraw.camera

import android.Manifest
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.SurfaceTexture
import android.hardware.camera2.*
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.os.Handler
import android.media.Image
import android.media.ImageReader
import android.os.Build
import android.os.Bundle
import android.os.HandlerThread
import android.provider.MediaStore
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.LinearLayout
import android.widget.HorizontalScrollView
import android.widget.TextView
import android.widget.Toast
import android.app.Activity
import java.util.concurrent.Executor
import java.util.concurrent.Executors

class MainActivity : Activity() {
    private lateinit var textureView: TextureView
    private lateinit var status: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var cameraManager: CameraManager
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val cameraThread = HandlerThread("CameraCallbacks").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var characteristics: CameraCharacteristics? = null
    private var lastCaptureResult: TotalCaptureResult? = null
    private var rawAvailable = false
    private var selectedCameraId: String? = null
    private var currentZoomRatio = 1.0f
    private var previewSurface: Surface? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var supportedLensSteps: List<Float> = emptyList()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        buildUi()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            textureView.post { openCamera() }
        } else {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), 10)
        }
    }

    private fun buildUi() {
        val base = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF080B10.toInt())
        }
        textureView = TextureView(this)
        base.addView(textureView, LinearLayout.LayoutParams(
            LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
        ))
        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(20, 14, 20, 24)
            setBackgroundColor(0xFF080B10.toInt())
        }
        val title = TextView(this).apply {
            text = "PURERAW"
            textSize = 18f
            letterSpacing = 0.22f
            setTextColor(0xFFF2F5FA.toInt())
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            text = "Starting camera…"
            textSize = 12f
            setTextColor(0xFF9BA8B8.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 14)
        }
        val capture = Button(this).apply {
            text = "CAPTURE  •  RAW + JPEG"
            setOnClickListener { capturePhoto() }
        }
        val info = TextView(this).apply {
            text = "Independent Camera2 capture · no Samsung Gallery enhancement"
            textSize = 10f
            setTextColor(0xFF778394.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 10, 0, 0)
        }
        bottom.addView(title)
        bottom.addView(status)
        lensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val lensScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(lensRow)
        }
        bottom.addView(lensScroll)
        bottom.addView(capture)
        bottom.addView(info)
        base.addView(bottom)
        setContentView(base)
        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) = openCamera()
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }
    }

    private fun openCamera() {
        if (!textureView.isAvailable || checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        try {
            val cameraId = cameraManager.cameraIdList.firstOrNull { id ->
                val c = cameraManager.getCameraCharacteristics(id)
                c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
            } ?: cameraManager.cameraIdList.first()
            selectedCameraId = cameraId
            characteristics = cameraManager.getCameraCharacteristics(cameraId)
            val configs = characteristics!!.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewSize = configs?.getOutputSizes(SurfaceTexture::class.java)
                ?.minByOrNull { kotlin.math.abs(it.width.toFloat() / it.height - 4f / 3f) }
            val jpegSize = configs?.getOutputSizes(android.graphics.ImageFormat.JPEG)
                ?.maxByOrNull { it.width.toLong() * it.height }
            rawAvailable = configs?.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR)?.isNotEmpty() == true
            supportedLensSteps = getSupportedLensSteps(characteristics!!)
            currentZoomRatio = when {
                supportedLensSteps.contains(1.0f) -> 1.0f
                supportedLensSteps.isNotEmpty() -> supportedLensSteps.first()
                else -> 1.0f
            }
            renderLensButtons()
            if (jpegSize == null) {
                updateStatus("Camera does not expose JPEG output")
                return
            }
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, android.graphics.ImageFormat.JPEG, 2)
            jpegReader!!.setOnImageAvailableListener({ reader ->
                cameraExecutor.execute { reader.acquireNextImage()?.use { saveJpeg(it) } }
            }, cameraHandler)

            if (rawAvailable) {
                val rawSize = configs!!.getOutputSizes(android.graphics.ImageFormat.RAW_SENSOR)
                    .maxByOrNull { it.width.toLong() * it.height }!!
                rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, android.graphics.ImageFormat.RAW_SENSOR, 2)
                rawReader!!.setOnImageAvailableListener({ reader ->
                    cameraExecutor.execute { reader.acquireNextImage()?.use { image -> saveDng(image) } }
                }, cameraHandler)
            }

            cameraManager.openCamera(cameraId, cameraExecutor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    startPreview()
                }
                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                    updateStatus("Camera disconnected")
                }
                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    updateStatus("Camera error: $error")
                }
            })
            updateStatus(if (rawAvailable) "RAW supported · preparing preview" else "JPEG only on selected camera")
        } catch (e: Exception) {
            updateStatus("Camera unavailable: ${e.message}")
        }
    }

    private fun startPreview() {
        val device = cameraDevice ?: return
        val texture = textureView.surfaceTexture ?: return
        val map = characteristics?.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val size = map?.getOutputSizes(SurfaceTexture::class.java)?.firstOrNull()
        if (size != null) texture.setDefaultBufferSize(size.width, size.height)
        val previewSurface = Surface(texture)
        this.previewSurface = previewSurface
        val outputs = mutableListOf(previewSurface, jpegReader!!.surface)
        rawReader?.let { outputs.add(it.surface) }
        try {
            device.createCaptureSession(outputs, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    try {
                        previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                            addTarget(previewSurface)
                            set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                            set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        }
                        applyZoom(previewRequestBuilder!!)
                        s.setRepeatingRequest(previewRequestBuilder!!.build(), null, cameraHandler)
                        updateStatus(if (rawAvailable) "Ready · RAW + JPEG available" else "Ready · JPEG only")
                    } catch (e: Exception) { updateStatus("Preview error: ${e.message}") }
                }
                override fun onConfigureFailed(s: CameraCaptureSession) {
                    updateStatus("Camera session configuration failed")
                }
            }, cameraHandler)
        } catch (e: Exception) { updateStatus("Session error: ${e.message}") }
    }

    private fun capturePhoto() {
        val device = cameraDevice ?: run { updateStatus("Camera is not ready"); return }
        val s = session ?: run { updateStatus("Camera is not ready"); return }
        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegReader!!.surface)
                rawReader?.let { addTarget(it.surface) }
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, windowManager.defaultDisplay.rotation.let { rotation -> rotationToDegrees(rotation) })
                applyZoom(this)
            }.build()
            s.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
                    lastCaptureResult = result
                    updateStatus(if (rawAvailable) "Captured · saving RAW + JPEG…" else "Captured · saving JPEG…")
                }
            }, cameraHandler)
        } catch (e: Exception) { updateStatus("Capture failed: ${e.message}") }
    }

    /**
     * Uses the logical camera's advertised zoom-ratio range. On Samsung multi-camera
     * devices this lets the camera HAL switch between physical lenses when available.
     * It does not assume every requested lens exists: unsupported steps are hidden.
     */
    private fun getSupportedLensSteps(chars: CameraCharacteristics): List<Float> {
        val desired = listOf(0.6f, 1.0f, 3.0f, 5.0f)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                return desired.filter { it >= range.lower && it <= range.upper }
            }
        }
        // Older camera APIs cannot request sub-1x zoom ratios. Expose only
        // conservative digital zoom steps that fit the advertised maximum.
        val maxZoom = chars.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        return desired.filter { it >= 1.0f && it <= maxZoom }
    }

    private fun renderLensButtons() {
        if (!::lensRow.isInitialized) return
        runOnUiThread {
            lensRow.removeAllViews()
            if (supportedLensSteps.isEmpty()) {
                val unavailable = TextView(this).apply {
                    text = "Lens zoom unavailable"
                    textSize = 12f
                    setTextColor(0xFF9BA8B8.toInt())
                    setPadding(8, 8, 8, 8)
                }
                lensRow.addView(unavailable)
                return@runOnUiThread
            }
            supportedLensSteps.forEach { ratio ->
                val label = when (ratio) {
                    0.6f -> "0.6x"
                    1.0f -> "1x"
                    3.0f -> "3x"
                    5.0f -> "5x"
                    else -> "${ratio}x"
                }
                val button = Button(this).apply {
                    text = if (kotlin.math.abs(currentZoomRatio - ratio) < 0.01f) "• $label" else label
                    textSize = 12f
                    minWidth = 0
                    setPadding(10, 0, 10, 0)
                    alpha = if (kotlin.math.abs(currentZoomRatio - ratio) < 0.01f) 1f else 0.72f
                    setOnClickListener { selectZoom(ratio) }
                }
                val params = LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT,
                    LinearLayout.LayoutParams.WRAP_CONTENT
                ).apply { marginStart = 4; marginEnd = 4 }
                lensRow.addView(button, params)
            }
        }
    }

    private fun selectZoom(ratio: Float) {
        currentZoomRatio = ratio
        val builder = previewRequestBuilder
        val activeSession = session
        if (builder != null && activeSession != null) {
            try {
                applyZoom(builder)
                activeSession.setRepeatingRequest(builder.build(), null, cameraHandler)
                updateStatus("Lens set to ${ratio}x · ${if (rawAvailable) "RAW + JPEG" else "JPEG"}")
            } catch (e: Exception) {
                updateStatus("Could not change lens: ${e.message}")
            }
        }
        renderLensButtons()
    }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoomRatio.coerceIn(range.lower, range.upper))
                return
            }
        }
        // Fallback for devices without CONTROL_ZOOM_RATIO (digital zoom >= 1x only).
        val activeArray = characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (activeArray != null) {
            val maxZoom = characteristics?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            val zoom = currentZoomRatio.coerceIn(1f, maxZoom)
            val cropWidth = (activeArray.width() / zoom).toInt()
            val cropHeight = (activeArray.height() / zoom).toInt()
            val left = (activeArray.width() - cropWidth) / 2 + activeArray.left
            val top = (activeArray.height() - cropHeight) / 2 + activeArray.top
            builder.set(CaptureRequest.SCALER_CROP_REGION,
                android.graphics.Rect(left, top, left + cropWidth, top + cropHeight))
        }
    }

    private fun rotationToDegrees(rotation: Int): Int = when (rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun saveJpeg(image: Image) {
        try {
            val bytes = ByteArray(image.planes[0].buffer.remaining()).also { image.planes[0].buffer.get(it) }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "PureRAW_${System.currentTimeMillis()}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/PureRAW")
            }
            contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)?.let { uri ->
                contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            }
            updateStatus("JPEG saved to DCIM/PureRAW")
        } catch (e: Exception) { updateStatus("JPEG save failed: ${e.message}") }
    }

    private fun saveDng(image: Image) {
        try {
            val result = lastCaptureResult
            val chars = characteristics
            if (result == null || chars == null) {
                updateStatus("RAW received, but capture metadata was unavailable")
                return
            }
            val creator = DngCreator(chars, result)
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "PureRAW_${System.currentTimeMillis()}.dng")
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/PureRAW")
            }
            val uri = contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) contentResolver.openOutputStream(uri)?.use { creator.writeImage(it, image) }
            creator.close()
            updateStatus("DNG saved to DCIM/PureRAW")
        } catch (e: Exception) { updateStatus("DNG save failed: ${e.message}") }
    }

    private fun updateStatus(message: String) {
        runOnUiThread { if (::status.isInitialized) status.text = message }
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == 10 && grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED) {
            textureView.post { openCamera() }
        } else updateStatus("Camera permission is required")
    }

    override fun onPause() {
        super.onPause()
        session?.close()
        session = null
        previewRequestBuilder = null
        previewSurface?.release()
        previewSurface = null
        cameraDevice?.close()
        cameraDevice = null
    }

    override fun onDestroy() {
        super.onDestroy()
        jpegReader?.close()
        rawReader?.close()
        cameraExecutor.shutdown()
        cameraThread.quitSafely()
    }
}
