package com.pureraw.camera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Size
import android.view.Gravity
import android.view.Surface
import android.view.TextureView
import android.widget.Button
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.util.concurrent.Executor
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln

class MainActivity : Activity() {
    private data class SensorProfile(
        val cameraId: String,
        val physicalCameraId: String?,
        val characteristics: CameraCharacteristics,
        val jpegSize: Size?,
        val rawSize: Size?,
        val equivalentFocalLength: Float?
    )

    private data class LensOption(
        val label: String,
        val targetRatio: Float,
        val profile: SensorProfile,
        val optical: Boolean
    )

    private data class CaptureBatch(
        val id: String,
        val expectsRaw: Boolean,
        val profile: SensorProfile,
        var result: TotalCaptureResult? = null,
        var jpeg: Image? = null,
        var raw: Image? = null
    )

    private lateinit var textureView: TextureView
    private lateinit var status: TextView
    private lateinit var resolutionInfo: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var captureButton: Button
    private lateinit var cameraManager: CameraManager
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val cameraThread = HandlerThread("CameraCallbacks").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val captureIds = AtomicLong()
    private val captureLock = Any()

    private var cameraDevice: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewRequestBuilder: CaptureRequest.Builder? = null
    private var activeProfile: SensorProfile? = null
    private var selectedOption: LensOption? = null
    private var lensOptions: List<LensOption> = emptyList()
    private var activeRawSession = false
    private var cameraOpening = false
    private var activityActive = false
    private var cameraEpoch = 0
    private var captureBatch: CaptureBatch? = null
    private var captureTimeoutRunnable: Runnable? = null

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        cameraManager = getSystemService(CAMERA_SERVICE) as CameraManager
        buildUi()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            requestPermissions(arrayOf(Manifest.permission.CAMERA), CAMERA_PERMISSION_REQUEST)
        }
    }

    override fun onResume() {
        super.onResume()
        activityActive = true
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            textureView.post { openCamera() }
        }
    }

    override fun onPause() {
        activityActive = false
        closeActiveCamera()
        super.onPause()
    }

    override fun onDestroy() {
        cameraExecutor.shutdown()
        cameraThread.quitSafely()
        super.onDestroy()
    }

    private fun buildUi() {
        val base = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(0xFF080B10.toInt())
        }
        textureView = TextureView(this)
        base.addView(
            textureView,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(20, 14, 20, 24)
            setBackgroundColor(0xFF080B10.toInt())
        }
        val title = TextView(this).apply {
            text = "PURERAW 0.3"
            textSize = 18f
            letterSpacing = 0.22f
            setTextColor(0xFFF2F5FA.toInt())
            gravity = Gravity.CENTER
        }
        status = TextView(this).apply {
            text = "Camera permission is required"
            textSize = 12f
            setTextColor(0xFF9BA8B8.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 6)
        }
        resolutionInfo = TextView(this).apply {
            text = ""
            textSize = 11f
            setTextColor(0xFFB7C7DA.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 10)
        }
        lensRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
        }
        val lensScroll = HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(lensRow)
        }
        captureButton = Button(this).apply {
            text = "CAPTURE  •  RAW + JPEG"
            setOnClickListener { capturePhoto() }
        }
        val note = TextView(this).apply {
            text = "Camera2 capture · JPEG quality 100 · no app-side image filters"
            textSize = 10f
            setTextColor(0xFF778394.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 8, 0, 0)
        }
        bottom.addView(title)
        bottom.addView(status)
        bottom.addView(resolutionInfo)
        bottom.addView(lensScroll)
        bottom.addView(captureButton)
        bottom.addView(note)
        base.addView(bottom)
        setContentView(base)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) = Unit
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) = Unit
        }
    }

    private fun openCamera() {
        if (!activityActive || !textureView.isAvailable ||
            checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED ||
            cameraOpening || cameraDevice != null
        ) return

        try {
            if (lensOptions.isEmpty()) discoverCameras()
            val option = selectedOption ?: lensOptions.firstOrNull()
            if (option == null) {
                updateStatus("No usable rear camera was found")
                return
            }
            selectedOption = option
            activeProfile = option.profile
            updateResolutionInfo(option.profile)
            renderLensButtons()

            val epoch = ++cameraEpoch
            cameraOpening = true
            val executor: Executor = cameraExecutor
            cameraManager.openCamera(option.profile.cameraId, executor, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!activityActive || epoch != cameraEpoch) {
                        camera.close()
                        return
                    }
                    cameraOpening = false
                    cameraDevice = camera
                    configurePreview(camera, epoch)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (epoch == cameraEpoch) {
                        cameraDevice = null
                        cameraOpening = false
                        updateStatus("Camera disconnected")
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (epoch == cameraEpoch) {
                        cameraDevice = null
                        cameraOpening = false
                        updateStatus("Camera error: $error")
                    }
                }
            })
            updateStatus("Opening camera…")
        } catch (e: Exception) {
            cameraOpening = false
            updateStatus("Camera unavailable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun discoverCameras() {
        val cameras = cameraManager.cameraIdList.mapNotNull { id ->
            val chars = cameraManager.getCameraCharacteristics(id)
            if (chars.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                id to chars
            } else {
                null
            }
        }
        if (cameras.isEmpty()) return
        val jpegCameras = cameras.filter { (_, chars) ->
            chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                ?.getOutputSizes(ImageFormat.JPEG)
                ?.isNotEmpty() == true
        }
        if (jpegCameras.isEmpty()) return

        val logical = jpegCameras.firstOrNull { (_, chars) ->
            chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
        } ?: jpegCameras.first()
        val profiles = mutableListOf<SensorProfile>()
        cameras.forEach { (id, chars) ->
            profiles += sensorProfile(id, null, chars)
        }
        cameras.forEach { (id, chars) ->
            val isLogical = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_LOGICAL_MULTI_CAMERA) == true
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P && isLogical) {
                physicalCameraIds(chars).forEach { physicalId ->
                    val physicalChars = physicalCharacteristics(chars, physicalId)
                    if (physicalChars != null) {
                        profiles += sensorProfile(id, physicalId, physicalChars)
                    }
                }
            }
        }

        val rootProfile = profiles.firstOrNull {
            it.cameraId == logical.first && it.physicalCameraId == null
        } ?: return
        val physicalProfiles = profiles.filter {
            it.jpegSize != null && (it.physicalCameraId != null || it.cameraId != logical.first)
        }
        val referenceFocal = physicalProfiles.mapNotNull { it.equivalentFocalLength }
            .minByOrNull { abs(it - STANDARD_WIDE_EQUIVALENT_MM) }
            ?: STANDARD_WIDE_EQUIVALENT_MM

        val zoomRange = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            rootProfile.characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
        } else {
            null
        }
        val maxDigitalZoom = rootProfile.characteristics
            .get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
        val desired = listOf(
            "0.6x" to 0.6f,
            "1x" to 1f,
            "2x" to 2f,
            "3x" to 3f,
            "5x" to 5f
        )

        lensOptions = desired.mapNotNull { (label, ratio) ->
            val opticalProfile = physicalProfiles
                .filter { it.equivalentFocalLength != null }
                .minByOrNull { opticalRatioDistance(it, referenceFocal, ratio) }
                ?.takeIf { opticalRatioDistance(it, referenceFocal, ratio) <= OPTICAL_MATCH_TOLERANCE }
            when {
                opticalProfile != null -> LensOption(label, ratio, opticalProfile, optical = true)
                zoomRange != null && ratio >= zoomRange.lower && ratio <= zoomRange.upper ->
                    LensOption(label, ratio, rootProfile, optical = false)
                zoomRange == null && ratio >= 1f && ratio <= maxDigitalZoom ->
                    LensOption(label, ratio, rootProfile, optical = false)
                else -> null
            }
        }

        selectedOption = lensOptions.firstOrNull { it.label == "1x" }
        if (selectedOption == null) {
            selectedOption = LensOption("1x", 1f, rootProfile, optical = false)
            lensOptions = listOf(selectedOption!!) + lensOptions
        }
    }

    private fun sensorProfile(
        cameraId: String,
        physicalCameraId: String?,
        chars: CameraCharacteristics
    ): SensorProfile {
        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val jpegSize = map?.allOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.area() }
        val rawSize = if (
            chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES)
                ?.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW) == true
        ) {
            map?.allOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.area() }
        } else {
            null
        }
        val physicalSize = chars.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)
        val sensorDiagonalMm = physicalSize?.let {
            hypot(it.width.toDouble(), it.height.toDouble()).toFloat()
        }
        val equivalentFocalLength = if (sensorDiagonalMm != null && sensorDiagonalMm > 0f) {
            chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)
                ?.maxOrNull()
                ?.let { it / sensorDiagonalMm * STANDARD_FULL_FRAME_DIAGONAL_MM }
        } else {
            null
        }
        return SensorProfile(cameraId, physicalCameraId, chars, jpegSize, rawSize, equivalentFocalLength)
    }

    @Suppress("UNCHECKED_CAST")
    private fun physicalCameraIds(chars: CameraCharacteristics): Set<String> {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return emptySet()
        return try {
            val keyField = CameraCharacteristics::class.java.getField(
                "LOGICAL_MULTI_CAMERA_PHYSICAL_IDS"
            )
            val key = keyField.get(null) as CameraCharacteristics.Key<Set<String>>
            chars.get(key).orEmpty()
        } catch (_: Exception) {
            emptySet()
        }
    }

    private fun physicalCharacteristics(
        chars: CameraCharacteristics,
        physicalId: String
    ): CameraCharacteristics? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.P) return null
        return try {
            cameraManager.getCameraCharacteristics(physicalId)
        } catch (_: Exception) {
            null
        }
    }

    private fun configurePreview(device: CameraDevice, epoch: Int) {
        val profile = activeProfile ?: return
        val texture = textureView.surfaceTexture ?: return
        try {
            val map = profile.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
            val previewSize = map?.getOutputSizes(SurfaceTexture::class.java)
                ?.minByOrNull { abs(it.width.toFloat() / it.height - 4f / 3f) }
            val jpegSize = profile.jpegSize
            if (previewSize == null || jpegSize == null) {
                updateStatus("Selected camera does not expose a preview and JPEG output")
                return
            }
            texture.setDefaultBufferSize(previewSize.width, previewSize.height)
            previewSurface = Surface(texture)
            jpegReader = ImageReader.newInstance(jpegSize.width, jpegSize.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ reader ->
                    reader.acquireNextImage()?.let { image -> receiveImage(image, isRaw = false) }
                }, cameraHandler)
            }
            profile.rawSize?.let { rawSize ->
                rawReader = ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 2).apply {
                    setOnImageAvailableListener({ reader ->
                        reader.acquireNextImage()?.let { image -> receiveImage(image, isRaw = true) }
                    }, cameraHandler)
                }
            }
            createSession(device, epoch, includeRaw = rawReader != null)
        } catch (e: Exception) {
            updateStatus("Preview setup failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun createSession(device: CameraDevice, epoch: Int, includeRaw: Boolean) {
        val preview = previewSurface ?: return
        val jpeg = jpegReader?.surface ?: return
        val profile = activeProfile ?: return
        val surfaces = mutableListOf(preview, jpeg)
        if (includeRaw) rawReader?.surface?.let(surfaces::add)

        val outputs = surfaces.map { surface ->
            OutputConfiguration(surface).apply {
                profile.physicalCameraId?.let { setPhysicalCameraId(it) }
            }
        }
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(configuredSession: CameraCaptureSession) {
                if (!activityActive || epoch != cameraEpoch) {
                    configuredSession.close()
                    return
                }
                session = configuredSession
                activeRawSession = includeRaw
                try {
                    previewRequestBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                        addTarget(preview)
                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        applyZoom(this)
                    }
                    configuredSession.setRepeatingRequest(
                        previewRequestBuilder!!.build(),
                        null,
                        cameraHandler
                    )
                    runOnUiThread {
                        captureButton.isEnabled = true
                        captureButton.text =
                            if (activeRawSession) "CAPTURE  •  RAW + JPEG" else "CAPTURE  •  JPEG"
                    }
                    updateStatus(
                        if (activeRawSession) selectedLensDescription()
                        else "${selectedLensDescription()} · simultaneous RAW/JPEG unavailable"
                    )
                } catch (e: Exception) {
                    updateStatus("Preview error: ${e.message ?: e.javaClass.simpleName}")
                }
            }

            override fun onConfigureFailed(failedSession: CameraCaptureSession) {
                failedSession.close()
                if (includeRaw && epoch == cameraEpoch) {
                    createSession(device, epoch, includeRaw = false)
                } else {
                    updateStatus("Camera session configuration failed")
                }
            }
        }

        try {
            val configuration = SessionConfiguration(
                SessionConfiguration.SESSION_REGULAR,
                outputs,
                cameraExecutor,
                callback
            )
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q &&
                !device.isSessionConfigurationSupported(configuration)
            ) {
                if (includeRaw) {
                    createSession(device, epoch, includeRaw = false)
                } else {
                    updateStatus("Camera cannot configure preview and JPEG at the advertised size")
                }
                return
            }
            device.createCaptureSession(configuration)
        } catch (e: Exception) {
            if (includeRaw && epoch == cameraEpoch) {
                createSession(device, epoch, includeRaw = false)
            } else {
                updateStatus("Session error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun capturePhoto() {
        val device = cameraDevice ?: run {
            updateStatus("Camera is not ready")
            return
        }
        val activeSession = session ?: run {
            updateStatus("Camera is not ready")
            return
        }
        val jpegSurface = jpegReader?.surface ?: run {
            updateStatus("JPEG output is unavailable")
            return
        }
        synchronized(captureLock) {
            if (captureBatch != null) {
                updateStatus("Saving the previous capture…")
                return
            }
            val captureId = "${System.currentTimeMillis()}_${captureIds.incrementAndGet()}"
            val batch = CaptureBatch(
                captureId,
                activeRawSession,
                activeProfile ?: run {
                    updateStatus("Camera metadata is unavailable")
                    return
                }
            )
            captureBatch = batch
            runOnUiThread { captureButton.isEnabled = false }
            captureTimeoutRunnable = Runnable {
                synchronized(captureLock) {
                    if (captureBatch?.id == batch.id) {
                        closeBatchImages(captureBatch)
                        captureBatch = null
                        captureTimeoutRunnable = null
                        runOnUiThread { captureButton.isEnabled = true }
                        updateStatus("Capture timed out; please try again")
                    }
                }
            }.also { cameraHandler.postDelayed(it, CAPTURE_TIMEOUT_MS) }
        }

        try {
            val request = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(jpegSurface)
                if (activeRawSession) rawReader?.let { addTarget(it.surface) }
                set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                applyZoom(this)
            }.build()
            activeSession.capture(request, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    synchronized(captureLock) {
                        captureBatch?.result = result
                        discardImagesWithMismatchedTimestamp(captureBatch)
                        dispatchCompletedCaptureIfReady()
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    synchronized(captureLock) {
                        closeBatchImages(captureBatch)
                        captureBatch = null
                    }
                    runOnUiThread { captureButton.isEnabled = true }
                    updateStatus("Capture failed: ${failure.reason}")
                }
            }, cameraHandler)
            updateStatus("Capturing full-resolution image…")
        } catch (e: Exception) {
            synchronized(captureLock) {
                closeBatchImages(captureBatch)
                captureBatch = null
            }
            runOnUiThread { captureButton.isEnabled = true }
            updateStatus("Capture failed: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun receiveImage(image: Image, isRaw: Boolean) {
        synchronized(captureLock) {
            val batch = captureBatch
            if (batch == null) {
                image.close()
                return
            }
            val resultTimestamp = batch.result?.get(CaptureResult.SENSOR_TIMESTAMP)
            if (resultTimestamp != null && image.timestamp != resultTimestamp) {
                image.close()
                return
            }
            if (isRaw) batch.raw = image else batch.jpeg = image
            dispatchCompletedCaptureIfReady()
        }
    }

    private fun discardImagesWithMismatchedTimestamp(batch: CaptureBatch?) {
        val resultTimestamp = batch?.result?.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
        if (batch.jpeg?.timestamp?.let { it != resultTimestamp } == true) {
            batch.jpeg?.close()
            batch.jpeg = null
        }
        if (batch.raw?.timestamp?.let { it != resultTimestamp } == true) {
            batch.raw?.close()
            batch.raw = null
        }
    }

    private fun dispatchCompletedCaptureIfReady() {
        val batch = captureBatch ?: return
        val result = batch.result ?: return
        val jpeg = batch.jpeg ?: return
        val raw = if (batch.expectsRaw) batch.raw ?: return else null
        captureBatch = null
        captureTimeoutRunnable?.let(cameraHandler::removeCallbacks)
        captureTimeoutRunnable = null
        cameraExecutor.execute {
            try {
                saveJpeg(jpeg, batch.id)
                if (raw != null) saveDng(raw, batch.id, batch.profile, result)
                updateStatus(if (raw != null) "RAW + JPEG saved to DCIM/PureRAW" else "JPEG saved to DCIM/PureRAW")
            } catch (e: Exception) {
                updateStatus("Image save failed: ${e.message ?: e.javaClass.simpleName}")
            } finally {
                jpeg.close()
                raw?.close()
                runOnUiThread { captureButton.isEnabled = true }
            }
        }
    }

    private fun closeBatchImages(batch: CaptureBatch?) {
        batch?.jpeg?.close()
        batch?.raw?.close()
    }

    private fun selectLens(option: LensOption) {
        if (selectedOption == option || cameraOpening) return
        selectedOption = option
        captureButton.isEnabled = false
        closeActiveCamera()
        renderLensButtons()
        if (activityActive) openCamera()
    }

    private fun renderLensButtons() {
        if (!::lensRow.isInitialized) return
        runOnUiThread {
            lensRow.removeAllViews()
            lensOptions.forEach { option ->
                val isSelected = selectedOption == option
                val button = Button(this).apply {
                    text = option.label
                    contentDescription = "${option.label} ${if (option.optical) "optical lens" else "camera zoom"}"
                    textSize = 12f
                    minWidth = 0
                    setPadding(10, 0, 10, 0)
                    alpha = if (isSelected) 1f else 0.72f
                    setOnClickListener { selectLens(option) }
                }
                lensRow.addView(
                    button,
                    LinearLayout.LayoutParams(
                        LinearLayout.LayoutParams.WRAP_CONTENT,
                        LinearLayout.LayoutParams.WRAP_CONTENT
                    ).apply {
                        marginStart = 3
                        marginEnd = 3
                    }
                )
            }
        }
    }

    private fun applyZoom(builder: CaptureRequest.Builder) {
        val option = selectedOption ?: return
        val ratio = if (option.optical) 1f else option.targetRatio
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            val range = activeProfile?.characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)
            if (range != null) {
                builder.set(CaptureRequest.CONTROL_ZOOM_RATIO, ratio.coerceIn(range.lower, range.upper))
                return
            }
        }
        val activeArray = activeProfile?.characteristics?.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE)
        if (activeArray != null) {
            val maxZoom = activeProfile?.characteristics
                ?.get(CameraCharacteristics.SCALER_AVAILABLE_MAX_DIGITAL_ZOOM) ?: 1f
            val cropZoom = ratio.coerceIn(1f, maxZoom)
            val cropWidth = (activeArray.width() / cropZoom).toInt()
            val cropHeight = (activeArray.height() / cropZoom).toInt()
            val left = (activeArray.width() - cropWidth) / 2 + activeArray.left
            val top = (activeArray.height() - cropHeight) / 2 + activeArray.top
            builder.set(
                CaptureRequest.SCALER_CROP_REGION,
                Rect(left, top, left + cropWidth, top + cropHeight)
            )
        }
    }

    private fun selectedLensDescription(): String {
        val option = selectedOption ?: return "Camera ready"
        return if (option.optical) {
            "${option.label} · physical optical lens"
        } else if (
            Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            activeProfile?.characteristics?.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null
        ) {
            "${option.label} · camera HAL zoom (may switch sensors or crop)"
        } else if (option.targetRatio > 1f) {
            "${option.label} · digital sensor crop"
        } else {
            "${option.label} · native camera view"
        }
    }

    private fun updateResolutionInfo(profile: SensorProfile) {
        val jpeg = profile.jpegSize?.let { "${it.width}×${it.height}" } ?: "unavailable"
        val raw = profile.rawSize?.let { "${it.width}×${it.height}" } ?: "not supported"
        resolutionInfo.text = "JPEG $jpeg  ·  RAW $raw"
    }

    private fun opticalRatioDistance(
        profile: SensorProfile,
        referenceFocal: Float,
        targetRatio: Float
    ): Float {
        val actualRatio = (profile.equivalentFocalLength ?: return Float.POSITIVE_INFINITY) / referenceFocal
        return abs(ln((actualRatio / targetRatio).toDouble())).toFloat()
    }

    private fun jpegOrientation(): Int {
        val sensorOrientation = activeProfile?.characteristics
            ?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val displayDegrees = when (windowManager.defaultDisplay.rotation) {
            Surface.ROTATION_90 -> 90
            Surface.ROTATION_180 -> 180
            Surface.ROTATION_270 -> 270
            else -> 0
        }
        return (sensorOrientation - displayDegrees + 360) % 360
    }

    private fun saveJpeg(image: Image, captureId: String) {
        val bytes = image.planes[0].buffer.let { buffer ->
            ByteArray(buffer.remaining()).also(buffer::get)
        }
        val uri = createMediaItem("PureRAW_$captureId.jpg", "image/jpeg")
        try {
            contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
                ?: throw IOException("Could not open JPEG output stream")
            publishMediaItem(uri)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        }
    }

    private fun saveDng(
        image: Image,
        captureId: String,
        profile: SensorProfile,
        result: TotalCaptureResult
    ) {
        val physicalId = profile.physicalCameraId
        val metadata: CaptureResult = if (physicalId != null) {
            result.physicalCameraResults[physicalId]
                ?: throw IOException("Physical camera capture metadata is unavailable")
        } else {
            result
        }
        val creator = DngCreator(profile.characteristics, metadata)
        val uri = createMediaItem("PureRAW_$captureId.dng", "image/x-adobe-dng")
        try {
            contentResolver.openOutputStream(uri)?.use { creator.writeImage(it, image) }
                ?: throw IOException("Could not open DNG output stream")
            publishMediaItem(uri)
        } catch (e: Exception) {
            contentResolver.delete(uri, null, null)
            throw e
        } finally {
            creator.close()
        }
    }

    private fun createMediaItem(name: String, mimeType: String): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mimeType)
            put(MediaStore.Images.Media.RELATIVE_PATH, "DCIM/PureRAW")
            put(MediaStore.Images.Media.IS_PENDING, 1)
        }
        return contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IOException("MediaStore did not create an output file")
    }

    private fun publishMediaItem(uri: Uri) {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.IS_PENDING, 0)
        }
        if (contentResolver.update(uri, values, null, null) != 1) {
            throw IOException("MediaStore could not publish the saved image")
        }
    }

    private fun closeActiveCamera() {
        cameraEpoch++
        cameraOpening = false
        captureTimeoutRunnable?.let(cameraHandler::removeCallbacks)
        captureTimeoutRunnable = null
        session?.close()
        session = null
        cameraDevice?.close()
        cameraDevice = null
        previewRequestBuilder = null
        previewSurface?.release()
        previewSurface = null
        jpegReader?.close()
        jpegReader = null
        rawReader?.close()
        rawReader = null
        activeRawSession = false
        synchronized(captureLock) {
            closeBatchImages(captureBatch)
            captureBatch = null
        }
        runOnUiThread { captureButton.isEnabled = false }
    }

    private fun updateStatus(message: String) {
        runOnUiThread { if (::status.isInitialized) status.text = message }
    }

    override fun onRequestPermissionsResult(
        requestCode: Int,
        permissions: Array<out String>,
        grantResults: IntArray
    ) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (requestCode == CAMERA_PERMISSION_REQUEST &&
            grantResults.firstOrNull() == PackageManager.PERMISSION_GRANTED
        ) {
            textureView.post { openCamera() }
        } else if (requestCode == CAMERA_PERMISSION_REQUEST) {
            updateStatus("Camera permission denied · allow it in Android Settings to use PureRAW")
            Toast.makeText(this, "Camera permission is required to capture photos", Toast.LENGTH_LONG).show()
        }
    }

    private fun Size.area(): Long = width.toLong() * height.toLong()

    private fun StreamConfigurationMap.allOutputSizes(format: Int): List<Size> =
        (getOutputSizes(format).orEmpty().asList() +
            getHighResolutionOutputSizes(format).orEmpty().asList()).distinct()

    private companion object {
        const val CAMERA_PERMISSION_REQUEST = 10
        const val CAPTURE_TIMEOUT_MS = 15_000L
        const val STANDARD_WIDE_EQUIVALENT_MM = 24f
        const val STANDARD_FULL_FRAME_DIAGONAL_MM = 43.266f
        const val OPTICAL_MATCH_TOLERANCE = 0.20f
    }
}
