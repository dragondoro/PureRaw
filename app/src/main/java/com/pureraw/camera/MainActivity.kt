package com.pureraw.camera

import android.Manifest
import android.app.Activity
import android.content.ContentValues
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.ImageFormat
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.PointF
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
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.HandlerThread
import android.os.SystemClock
import android.provider.MediaStore
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.graphics.PixelFormat
import android.util.Size
import android.view.Gravity
import android.view.MotionEvent
import android.view.Surface
import android.view.TextureView
import android.view.View
import android.widget.Button
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import java.io.IOException
import java.util.EnumSet
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import com.google.ar.core.Anchor
import com.google.ar.core.ArCoreApk
import com.google.ar.core.Config
import com.google.ar.core.Frame
import com.google.ar.core.HitResult
import com.google.ar.core.Plane
import com.google.ar.core.Point
import com.google.ar.core.Session
import com.google.ar.core.SharedCamera
import com.google.ar.core.TrackingState
import com.google.ar.core.exceptions.CameraNotAvailableException
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10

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
    private lateinit var focusStatus: TextView
    private lateinit var resolutionInfo: TextView
    private lateinit var lensRow: LinearLayout
    private lateinit var captureButton: Button
    private lateinit var focusIndicator: FocusIndicatorView
    private lateinit var glSurfaceView: GLSurfaceView
    private lateinit var cameraManager: CameraManager
    private val cameraExecutor = Executors.newSingleThreadExecutor()
    private val cameraThread = HandlerThread("CameraCallbacks").apply { start() }
    private val cameraHandler = Handler(cameraThread.looper)
    private val captureIds = AtomicLong()
    private val captureLock = Any()
    private val pendingSpatialTap = AtomicReference<PointF?>()
    private val anchorLock = Any()
    private val clearAnchorRequested = AtomicBoolean(false)

    @Volatile private var cameraDevice: CameraDevice? = null
    @Volatile private var session: CameraCaptureSession? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var previewSurface: Surface? = null
    private var previewSize: Size? = null
    @Volatile private var previewRequestBuilder: CaptureRequest.Builder? = null
    @Volatile private var activeProfile: SensorProfile? = null
    private var selectedOption: LensOption? = null
    private var lensOptions: List<LensOption> = emptyList()
    private var activeRawSession = false
    private var cameraOpening = false
    private var activityActive = false
    @Volatile private var arSession: Session? = null
    @Volatile private var sharedCamera: SharedCamera? = null
    @Volatile private var arCoreActive = false
    @Volatile private var arCoreSharedCameraActive = false
    private var arCameraId: String? = null
    private var arTextureSize: Size? = null
    @Volatile private var arTextureId = 0
    private var glViewportWidth = 0
    private var glViewportHeight = 0
    private var spatialAnchor: Anchor? = null
    @Volatile private var spatialStatus: String? = null
    @Volatile private var spatialMeteringPoint: PointF? = null
    @Volatile private var lastSpatialMeteringUpdateMs = 0L
    private var disableArCoreForCurrentCamera = false
    private var arCoreInstallRequested = false
    private var arCoreInstallPending = false
    private var arCoreDisplayGeometryDirty = true
    private val arCaptureCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureFailed(
            session: CameraCaptureSession,
            request: CaptureRequest,
            failure: CaptureFailure
        ) {
            if (arCoreSharedCameraActive) {
                setSpatialStatus("ARCore camera frame lost · waiting for tracking")
            }
        }
    }
    private var cameraEpoch = 0
    private var captureBatch: CaptureBatch? = null
    private var captureTimeoutRunnable: Runnable? = null
    @Volatile private var focusMeteringRegion: MeteringRectangle? = null
    @Volatile private var focusAfSupported = false
    @Volatile private var focusGeneration = 0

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
        glSurfaceView.onResume()
        if (checkSelfPermission(Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            textureView.post { openCamera() }
        }
    }

    override fun onPause() {
        activityActive = false
        disableArCoreForCurrentCamera = false
        glSurfaceView.onPause()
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
        val previewContainer = FrameLayout(this)
        textureView = TextureView(this)
        previewContainer.addView(
            textureView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        glSurfaceView = GLSurfaceView(this).apply {
            setZOrderMediaOverlay(true)
            holder.setFormat(PixelFormat.TRANSLUCENT)
            setEGLContextClientVersion(2)
            setEGLConfigChooser(8, 8, 8, 8, 16, 0)
            setRenderer(object : GLSurfaceView.Renderer {
                override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
                    GLES20.glClearColor(0f, 0f, 0f, 0f)
                    val textures = IntArray(1)
                    GLES20.glGenTextures(1, textures, 0)
                    arTextureId = textures[0]
                    GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, arTextureId)
                    GLES20.glTexParameteri(
                        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MIN_FILTER,
                        GLES20.GL_LINEAR
                    )
                    GLES20.glTexParameteri(
                        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_MAG_FILTER,
                        GLES20.GL_LINEAR
                    )
                    GLES20.glTexParameteri(
                        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_S,
                        GLES20.GL_CLAMP_TO_EDGE
                    )
                    GLES20.glTexParameteri(
                        GLES11Ext.GL_TEXTURE_EXTERNAL_OES,
                        GLES20.GL_TEXTURE_WRAP_T,
                        GLES20.GL_CLAMP_TO_EDGE
                    )
                    runOnUiThread { openCamera() }
                }

                override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
                    glViewportWidth = width
                    glViewportHeight = height
                    GLES20.glViewport(0, 0, width, height)
                    arCoreDisplayGeometryDirty = true
                }

                override fun onDrawFrame(gl: GL10?) {
                    GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT or GLES20.GL_DEPTH_BUFFER_BIT)
                    updateSpatialFrame()
                }
            })
            renderMode = GLSurfaceView.RENDERMODE_CONTINUOUSLY
        }
        previewContainer.addView(
            glSurfaceView,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        focusIndicator = FocusIndicatorView(this)
        previewContainer.addView(
            focusIndicator,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        )
        base.addView(
            previewContainer,
            LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f)
        )

        val bottom = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(20, 14, 20, 24)
            setBackgroundColor(0xFF080B10.toInt())
        }
        val title = TextView(this).apply {
            text = "PURERAW 0.4"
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
        focusStatus = TextView(this).apply {
            text = "Tap preview to focus · screen-only marker · world tracking unavailable"
            textSize = 10f
            setTextColor(0xFF8898AA.toInt())
            gravity = Gravity.CENTER
            setPadding(0, 0, 0, 8)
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
        focusIndicator.isClickable = true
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
        bottom.addView(focusStatus)
        bottom.addView(lensScroll)
        bottom.addView(captureButton)
        bottom.addView(note)
        base.addView(bottom)
        setContentView(base)

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                openCamera()
            }

            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {
                configurePreviewTransform(width, height)
            }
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

            val arCoreAvailable = tryPrepareArCore(option)
            if (arCoreInstallPending) {
                cameraOpening = false
                return
            }
            if (canAttemptArCore(option) && arTextureId == 0) {
                cameraOpening = false
                return
            }
            val preferredPreviewSize = if (arCoreAvailable) arTextureSize else null
            prepareCameraOutputs(option.profile, preferredPreviewSize)
            if (arCoreAvailable) {
                val appSurfaces = buildList {
                    previewSurface?.let(::add)
                    jpegReader?.surface?.let(::add)
                    rawReader?.surface?.let(::add)
                }
                sharedCamera?.setAppSurfaces(arCameraId!!, appSurfaces)
            }

            val epoch = ++cameraEpoch
            cameraOpening = true
            val deviceStateCallback = object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    if (!activityActive || epoch != cameraEpoch) {
                        camera.close()
                        return
                    }
                    cameraOpening = false
                    cameraDevice = camera
                    createSession(camera, epoch, includeRaw = rawReader != null)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    if (epoch == cameraEpoch) {
                        cameraDevice = null
                        cameraOpening = false
                        if (arCoreSharedCameraActive) {
                            fallBackFromArCore("ARCore camera disconnected")
                        } else {
                            closeActiveCamera()
                            updateStatus("Camera disconnected")
                        }
                    }
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    if (epoch == cameraEpoch) {
                        cameraDevice = null
                        cameraOpening = false
                        if (arCoreSharedCameraActive) {
                            fallBackFromArCore("ARCore camera error: $error")
                        } else {
                            closeActiveCamera()
                            updateStatus("Camera error: $error")
                        }
                    }
                }
            }
            val cameraId = if (arCoreAvailable) arCameraId!! else option.profile.cameraId
            val arCamera = sharedCamera
            if (arCoreAvailable && arCamera != null) {
                val wrappedCallback = arCamera.createARDeviceStateCallback(
                    deviceStateCallback,
                    cameraHandler
                )
                cameraManager.openCamera(cameraId, wrappedCallback, cameraHandler)
                updateStatus("Opening shared Camera2 / ARCore camera…")
            } else {
                cameraManager.openCamera(cameraId, deviceStateCallback, cameraHandler)
                updateStatus("Opening camera…")
            }
        } catch (e: Exception) {
            cameraOpening = false
            if (arCoreSharedCameraActive) {
                fallBackFromArCore("ARCore shared-camera setup failed")
                return
            }
            closeActiveCamera()
            updateStatus("Camera unavailable: ${e.message ?: e.javaClass.simpleName}")
        }
    }

    private fun canAttemptArCore(option: LensOption): Boolean =
        !disableArCoreForCurrentCamera &&
            option.profile.physicalCameraId == null &&
            option.targetRatio == 1f

    private fun tryPrepareArCore(option: LensOption): Boolean {
        arCoreSharedCameraActive = false
        if (!canAttemptArCore(option)) {
            updateFocusStatus("Spatial tracking unavailable for this lens/zoom · screen focus")
            return false
        }
        if (arTextureId == 0) return false
        val installStatus = try {
            ArCoreApk.getInstance().requestInstall(this, !arCoreInstallRequested)
        } catch (e: Exception) {
            updateFocusStatus("ARCore unavailable · screen-only focus")
            return false
        }
        if (installStatus == ArCoreApk.InstallStatus.INSTALL_REQUESTED) {
            arCoreInstallRequested = true
            arCoreInstallPending = true
            updateFocusStatus("Installing ARCore · camera will open when setup finishes")
            return false
        }
        arCoreInstallRequested = false
        arCoreInstallPending = false

        return try {
            val session = Session(this, EnumSet.of(Session.Feature.SHARED_CAMERA))
            val config = session.config.apply { focusMode = Config.FocusMode.AUTO }
            session.configure(config)
            val configCameraId = session.cameraConfig.cameraId
            if (configCameraId != option.profile.cameraId) {
                session.close()
                updateFocusStatus("ARCore camera does not match selected sensor · screen-only focus")
                return false
            }
            val textureSize = session.cameraConfig.textureSize
            if (!bindArCoreTexture(session)) {
                session.close()
                updateFocusStatus("ARCore camera texture unavailable · screen-only focus")
                return false
            }
            arSession = session
            sharedCamera = session.sharedCamera
            arCameraId = configCameraId
            arTextureSize = Size(textureSize.width, textureSize.height)
            arCoreSharedCameraActive = true
            updateFocusStatus("ARCore world tracking starting…")
            true
        } catch (e: Exception) {
            closeArCoreSession()
            updateFocusStatus("ARCore unavailable · screen-only focus")
            false
        }
    }

    private fun bindArCoreTexture(session: Session): Boolean {
        if (arTextureId == 0) return false
        val latch = CountDownLatch(1)
        val failure = AtomicReference<Throwable?>()
        glSurfaceView.queueEvent {
            try {
                session.setCameraTextureName(arTextureId)
            } catch (e: Throwable) {
                failure.set(e)
            } finally {
                latch.countDown()
            }
        }
        glSurfaceView.requestRender()
        return latch.await(3, TimeUnit.SECONDS) && failure.get() == null
    }

    private fun fallBackFromArCore(reason: String) {
        if (!arCoreSharedCameraActive) return
        disableArCoreForCurrentCamera = true
        val restart = activityActive
        closeActiveCamera()
        updateFocusStatus("$reason · continuing with screen-only focus")
        if (restart) textureView.postDelayed({ openCamera() }, CAMERA_REOPEN_DELAY_MS)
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

    private fun prepareCameraOutputs(profile: SensorProfile, preferredPreviewSize: Size?) {
        val texture = textureView.surfaceTexture ?: return
        val map = profile.characteristics.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val previewSizes = map?.getOutputSizes(SurfaceTexture::class.java).orEmpty().toList()
        val previewSize = if (preferredPreviewSize != null) {
            previewSizes.minByOrNull {
                abs(it.width.toFloat() / it.height -
                    preferredPreviewSize.width.toFloat() / preferredPreviewSize.height)
            }
        } else {
            previewSizes.minByOrNull { abs(it.width.toFloat() / it.height - 4f / 3f) }
        }
        val jpegSize = profile.jpegSize
        if (previewSize == null || jpegSize == null) {
            throw IllegalStateException("Selected camera does not expose preview and JPEG outputs")
        }
        texture.setDefaultBufferSize(previewSize.width, previewSize.height)
        this.previewSize = previewSize
        configurePreviewTransform(textureView.width, textureView.height)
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
    }

    private fun createSession(device: CameraDevice, epoch: Int, includeRaw: Boolean) {
        val preview = previewSurface ?: return
        val jpeg = jpegReader?.surface ?: return
        val profile = activeProfile ?: return
        val surfaces = mutableListOf<Surface>()
        if (arCoreSharedCameraActive) {
            surfaces.addAll(sharedCamera?.arCoreSurfaces.orEmpty())
        }
        surfaces.add(preview)
        surfaces.add(jpeg)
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
                    previewRequestBuilder = device.createCaptureRequest(
                        if (arCoreSharedCameraActive) {
                            CameraDevice.TEMPLATE_RECORD
                        } else {
                            CameraDevice.TEMPLATE_PREVIEW
                        }
                    ).apply {
                        surfaces.forEach(::addTarget)
                        set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        applyFocusRegions(this)
                        applyZoom(this)
                    }
                    configuredSession.setRepeatingRequest(
                        previewRequestBuilder!!.build(),
                        if (arCoreSharedCameraActive) arCaptureCallback else null,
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
                    if (arCoreSharedCameraActive) {
                        updateFocusStatus("ARCore camera session ready · starting world tracking")
                    }
                } catch (e: Exception) {
                    if (arCoreSharedCameraActive) {
                        fallBackFromArCore("ARCore preview request failed")
                    } else {
                        failCameraSession(epoch, "Preview error: ${e.message ?: e.javaClass.simpleName}")
                    }
                }
            }

            override fun onConfigureFailed(failedSession: CameraCaptureSession) {
                failedSession.close()
                if (includeRaw && epoch == cameraEpoch) {
                    createSession(device, epoch, includeRaw = false)
                } else if (arCoreSharedCameraActive && epoch == cameraEpoch) {
                    fallBackFromArCore("ARCore camera stream combination unsupported")
                } else {
                    failCameraSession(epoch, "Camera session configuration failed")
                }
            }

            override fun onActive(activeSession: CameraCaptureSession) {
                if (!arCoreSharedCameraActive || arCoreActive) return
                try {
                    val session = arSession ?: return
                    session.resume()
                    arCoreActive = true
                    sharedCamera?.setCaptureCallback(arCaptureCallback, cameraHandler)
                    glSurfaceView.requestRender()
                    updateFocusStatus("ARCore tracking: move phone slowly to map the scene")
                } catch (e: CameraNotAvailableException) {
                    fallBackFromArCore("ARCore could not start camera tracking")
                } catch (e: RuntimeException) {
                    fallBackFromArCore("ARCore could not initialize camera tracking")
                }
            }
        }

        try {
            val arCallback = if (arCoreSharedCameraActive) {
                sharedCamera!!.createARSessionStateCallback(callback, cameraHandler)
            } else {
                callback
            }
            device.createCaptureSessionByOutputConfigurations(outputs, arCallback, cameraHandler)
        } catch (e: Exception) {
            if (includeRaw && epoch == cameraEpoch) {
                createSession(device, epoch, includeRaw = false)
            } else if (arCoreSharedCameraActive && epoch == cameraEpoch) {
                fallBackFromArCore("ARCore camera session could not be configured")
            } else {
                failCameraSession(epoch, "Session error: ${e.message ?: e.javaClass.simpleName}")
            }
        }
    }

    private fun failCameraSession(epoch: Int, message: String) {
        if (epoch != cameraEpoch) return
        closeActiveCamera()
        updateStatus(message)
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
                set(
                    CaptureRequest.CONTROL_AF_MODE,
                    if (!focusAfSupported) {
                        CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                    } else {
                        CaptureRequest.CONTROL_AF_MODE_AUTO
                    }
                )
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                applyFocusRegions(this)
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
        disableArCoreForCurrentCamera = false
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

    private fun focusAtPreviewPoint(viewX: Float, viewY: Float) {
        val device = cameraDevice
        val activeSession = session
        if (device == null || activeSession == null || previewRequestBuilder == null) {
            updateFocusStatus("Camera not ready · no world tracking")
            return
        }
        val generation = ++focusGeneration
        if (arCoreSharedCameraActive) {
            pendingSpatialTap.set(PointF(viewX, viewY))
            spatialMeteringPoint = PointF(viewX, viewY)
            glSurfaceView.requestRender()
        } else {
            pendingSpatialTap.set(null)
        }
        focusIndicator.setFocusPoint(viewX, viewY)
        cameraHandler.post {
            if (generation != focusGeneration || this.session !== activeSession ||
                cameraDevice !== device
            ) return@post
            applyTapFocus(viewX, viewY, activeSession, generation)
        }
    }

    private fun applyTapFocus(
        viewX: Float,
        viewY: Float,
        activeSession: CameraCaptureSession,
        generation: Int
    ) {
        val builder = previewRequestBuilder ?: return
        val profile = activeProfile ?: return
        val region = meteringRegionForViewPoint(viewX, viewY)
        val maxAfRegions = profile.characteristics
            .get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = profile.characteristics
            .get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        if (region == null || (maxAfRegions == 0 && maxAeRegions == 0)) {
            focusMeteringRegion = null
            focusAfSupported = false
            builder.set(
                CaptureRequest.CONTROL_AF_MODE,
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            applyFocusRegions(builder)
            try {
                activeSession.setRepeatingRequest(builder.build(), null, cameraHandler)
            } catch (e: Exception) {
                updateFocusStatus("Camera metering unavailable · screen marker only")
                return
            }
            updateFocusStatus("Screen marker only · camera metering regions unavailable")
            return
        }

        focusMeteringRegion = region
        focusAfSupported = maxAfRegions > 0
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            if (focusAfSupported) {
                CaptureRequest.CONTROL_AF_MODE_AUTO
            } else {
                CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            }
        )
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        applyFocusRegions(builder)

        try {
            activeSession.setRepeatingRequest(builder.build(), null, cameraHandler)
            if (!focusAfSupported) {
                updateFocusStatus("Camera AE metered at tap · AF region unavailable · screen-only marker")
                return
            }
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            activeSession.capture(builder.build(), object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    result: TotalCaptureResult
                ) {
                    if (generation != focusGeneration) return
                    builder.set(
                        CaptureRequest.CONTROL_AF_TRIGGER,
                        CameraMetadata.CONTROL_AF_TRIGGER_IDLE
                    )
                    if (arCoreSharedCameraActive) {
                        builder.set(
                            CaptureRequest.CONTROL_AF_MODE,
                            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
                        )
                    }
                    try {
                        this@MainActivity.session?.setRepeatingRequest(
                            builder.build(),
                            object : CameraCaptureSession.CaptureCallback() {
                                override fun onCaptureCompleted(
                                    session: CameraCaptureSession,
                                    request: CaptureRequest,
                                    result: TotalCaptureResult
                                ) {
                                    if (generation == focusGeneration) {
                                        val focused = result.get(CaptureResult.CONTROL_AF_STATE) ==
                                            CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED
                                        runOnUiThread { focusIndicator.setFocused(focused) }
                                    }
                                }
                            },
                            cameraHandler
                        )
                    } catch (e: Exception) {
                        updateFocusStatus("Focus request failed · world tracking unavailable")
                    }
                }

                override fun onCaptureFailed(
                    session: CameraCaptureSession,
                    request: CaptureRequest,
                    failure: CaptureFailure
                ) {
                    if (generation == focusGeneration) {
                        builder.set(
                            CaptureRequest.CONTROL_AF_TRIGGER,
                            CameraMetadata.CONTROL_AF_TRIGGER_IDLE
                        )
                        runOnUiThread { focusIndicator.setFocused(false) }
                        updateFocusStatus("Autofocus failed · screen marker only")
                    }
                }
            }, cameraHandler)
            updateFocusStatus(
                if (maxAeRegions > 0) {
                    "Camera AF/AE at tap · screen-only marker · world tracking unavailable"
                } else {
                    "Camera AF at tap · AE region unavailable · screen-only marker"
                }
            )
        } catch (e: Exception) {
            builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            runOnUiThread { focusIndicator.setFocused(false) }
            updateFocusStatus("Focus request failed · world tracking unavailable")
        }
    }

    private fun meteringRegionForViewPoint(viewX: Float, viewY: Float): MeteringRectangle? {
        val profile = activeProfile ?: return null
        if (focusIndicator.width <= 0 || focusIndicator.height <= 0) return null
        val activeArray = profile.characteristics
            .get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: return null
        val requestedCrop = previewRequestBuilder?.get(CaptureRequest.SCALER_CROP_REGION)
        val crop = Rect(requestedCrop ?: activeArray).apply {
            intersect(activeArray)
        }
        if (crop.isEmpty) return null

        val ratio = if (selectedOption?.optical == true) {
            1f
        } else {
            selectedOption?.targetRatio ?: 1f
        }
        val hasZoomRatioControl = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R &&
            profile.characteristics.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE) != null
        if (hasZoomRatioControl && ratio > 1f) {
            val width = (crop.width() / ratio).toInt().coerceAtLeast(1)
            val height = (crop.height() / ratio).toInt().coerceAtLeast(1)
            val left = crop.left + (crop.width() - width) / 2
            val top = crop.top + (crop.height() - height) / 2
            crop.set(left, top, left + width, top + height)
        }
        val streamSize = previewSize ?: return null
        val streamAspect = streamSize.width.toFloat() / streamSize.height
        val cropAspect = crop.width().toFloat() / crop.height()
        if (cropAspect > streamAspect) {
            val visibleWidth = (crop.height() * streamAspect).toInt().coerceAtLeast(1)
            val left = crop.left + (crop.width() - visibleWidth) / 2
            crop.set(left, crop.top, left + visibleWidth, crop.bottom)
        } else if (cropAspect < streamAspect) {
            val visibleHeight = (crop.width() / streamAspect).toInt().coerceAtLeast(1)
            val top = crop.top + (crop.height() - visibleHeight) / 2
            crop.set(crop.left, top, crop.right, top + visibleHeight)
        }

        val displayX = (viewX / focusIndicator.width).coerceIn(0f, 1f)
        val displayY = (viewY / focusIndicator.height).coerceIn(0f, 1f)
        val sensorOrientation = profile.characteristics
            .get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val displayDegrees = displayRotationDegrees()
        val relativeRotation = (sensorOrientation - displayDegrees + 360) % 360
        val rotatedAspect = if (relativeRotation == 90 || relativeRotation == 270) {
            crop.height().toFloat() / crop.width()
        } else {
            crop.width().toFloat() / crop.height()
        }
        val viewAspect = focusIndicator.width.toFloat() / focusIndicator.height

        var imageX = displayX
        var imageY = displayY
        if (rotatedAspect > viewAspect) {
            val visibleWidth = viewAspect / rotatedAspect
            imageX = (1f - visibleWidth) / 2f + displayX * visibleWidth
        } else if (rotatedAspect < viewAspect) {
            val visibleHeight = rotatedAspect / viewAspect
            imageY = (1f - visibleHeight) / 2f + displayY * visibleHeight
        }

        val (sensorX, sensorY) = when (relativeRotation) {
            90 -> imageY to (1f - imageX)
            180 -> (1f - imageX) to (1f - imageY)
            270 -> (1f - imageY) to imageX
            else -> imageX to imageY
        }
        val centerX = crop.left + sensorX * crop.width()
        val centerY = crop.top + sensorY * crop.height()
        val regionWidth = (crop.width() / FOCUS_REGION_DIVISOR)
            .coerceAtLeast(MIN_FOCUS_REGION_SIZE)
            .coerceAtMost(crop.width())
        val regionHeight = (crop.height() / FOCUS_REGION_DIVISOR)
            .coerceAtLeast(MIN_FOCUS_REGION_SIZE)
            .coerceAtMost(crop.height())
        val halfWidth = regionWidth / 2
        val halfHeight = regionHeight / 2
        val left = (centerX.toInt() - halfWidth).coerceIn(crop.left, crop.right - regionWidth)
        val top = (centerY.toInt() - halfHeight).coerceIn(crop.top, crop.bottom - regionHeight)
        return MeteringRectangle(
            Rect(left, top, left + regionWidth, top + regionHeight),
            MeteringRectangle.METERING_WEIGHT_MAX
        )
    }

    private fun applyFocusRegions(builder: CaptureRequest.Builder) {
        val region = focusMeteringRegion
        val profile = activeProfile ?: return
        val characteristics = profile.characteristics
        val maxAfRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0
        val maxAeRegions = characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0
        val regions = region?.let { arrayOf(it) }
        builder.set(CaptureRequest.CONTROL_AF_REGIONS, if (maxAfRegions > 0) regions else null)
        builder.set(CaptureRequest.CONTROL_AE_REGIONS, if (maxAeRegions > 0) regions else null)
    }

    private fun displayRotationDegrees(): Int = when (windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun configurePreviewTransform(viewWidth: Int, viewHeight: Int) {
        val size = previewSize ?: return
        if (viewWidth <= 0 || viewHeight <= 0) return
        val sensorOrientation = activeProfile?.characteristics
            ?.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 0
        val rotation = (sensorOrientation - displayRotationDegrees() + 360) % 360
        val rotatedWidth = if (rotation == 90 || rotation == 270) size.height else size.width
        val rotatedHeight = if (rotation == 90 || rotation == 270) size.width else size.height
        val scale = maxOf(
            viewWidth.toFloat() / rotatedWidth,
            viewHeight.toFloat() / rotatedHeight
        )
        val offsetX = (viewWidth - rotatedWidth * scale) / 2f
        val offsetY = (viewHeight - rotatedHeight * scale) / 2f
        val matrixValues = when (rotation) {
            90 -> floatArrayOf(
                0f, -scale, offsetX + size.height * scale,
                scale, 0f, offsetY,
                0f, 0f, 1f
            )
            180 -> floatArrayOf(
                -scale, 0f, offsetX + size.width * scale,
                0f, -scale, offsetY + size.height * scale,
                0f, 0f, 1f
            )
            270 -> floatArrayOf(
                0f, scale, offsetX,
                -scale, 0f, offsetY + size.width * scale,
                0f, 0f, 1f
            )
            else -> floatArrayOf(
                scale, 0f, offsetX,
                0f, scale, offsetY,
                0f, 0f, 1f
            )
        }
        textureView.setTransform(Matrix().apply { setValues(matrixValues) })
    }

    private fun updateFocusStatus(message: String) {
        runOnUiThread { if (::focusStatus.isInitialized) focusStatus.text = message }
    }

    private fun updateSpatialFrame() {
        val activeArSession = arSession ?: return
        if (!arCoreActive || !arCoreSharedCameraActive ||
            glViewportWidth <= 0 || glViewportHeight <= 0
        ) return
        try {
            if (arCoreDisplayGeometryDirty) {
                activeArSession.setDisplayGeometry(
                    windowManager.defaultDisplay.rotation,
                    glViewportWidth,
                    glViewportHeight
                )
                arCoreDisplayGeometryDirty = false
            }
            val frame = activeArSession.update()
            val camera = frame.camera
            if (camera.trackingState != TrackingState.TRACKING) {
                val currentAnchor = synchronized(anchorLock) { spatialAnchor }
                if (currentAnchor?.trackingState == TrackingState.STOPPED) {
                    loseSpatialAnchor("World tracking lost · showing screen-only focus")
                    return
                }
                val anchorExists = currentAnchor != null
                setSpatialStatus(
                    if (anchorExists) {
                        runOnUiThread { focusIndicator.setTrackingPaused() }
                        "Tracking paused · ARCore is relocalizing; anchor retained"
                    } else {
                        "ARCore tracking paused · move phone slowly to map the scene"
                    }
                )
                if (camera.trackingState == TrackingState.STOPPED) {
                    loseSpatialAnchor("World tracking lost · showing screen-only focus")
                }
                return
            }

            pendingSpatialTap.getAndSet(null)?.let { tap ->
                replaceSpatialAnchor(frame, camera, tap)
            }

            val anchor = synchronized(anchorLock) { spatialAnchor }
            if (anchor == null) {
                if (spatialStatus == null || spatialStatus!!.startsWith("ARCore tracking paused")) {
                    setSpatialStatus("ARCore tracking · tap a visible surface to anchor focus")
                }
                return
            }
            when (anchor.trackingState) {
                TrackingState.TRACKING -> {
                    val projected = projectAnchor(frame, anchor)
                    if (projected == null) {
                        runOnUiThread {
                            focusIndicator.setIndicatorVisible(false)
                            focusIndicator.contentDescription =
                                "Spatial focus target is tracked but outside the preview"
                        }
                        setSpatialStatus("3D focus anchor active · target is outside the preview")
                    } else {
                        runOnUiThread {
                            focusIndicator.setSpatialFocusPoint(projected.x, projected.y)
                        }
                        retargetCameraMetering(projected)
                        setSpatialStatus(spatialMeteringStatus())
                    }
                }
                TrackingState.PAUSED ->
                    setSpatialStatus("Tracking paused · ARCore is relocalizing; anchor retained")
                TrackingState.STOPPED ->
                    loseSpatialAnchor("Spatial tracking lost · showing screen-only focus")
            }
        } catch (e: CameraNotAvailableException) {
            loseSpatialAnchor("ARCore camera tracking interrupted · screen-only focus")
        } catch (e: RuntimeException) {
            loseSpatialAnchor("ARCore tracking unavailable · screen-only focus")
        }
    }

    private fun replaceSpatialAnchor(frame: Frame, camera: com.google.ar.core.Camera, tap: PointF) {
        synchronized(anchorLock) {
            spatialAnchor?.detach()
            spatialAnchor = null
        }
        val hit = try {
            frame.hitTest(tap.x, tap.y).firstOrNull { hitResult ->
                when (val trackable = hitResult.trackable) {
                    is Plane -> trackable.trackingState == TrackingState.TRACKING &&
                        trackable.isPoseInPolygon(hitResult.hitPose) &&
                        distanceBetween(hitResult.hitPose.translation, camera.pose.translation) > 0f
                    is Point -> trackable.trackingState == TrackingState.TRACKING &&
                        trackable.orientationMode == Point.OrientationMode.ESTIMATED_SURFACE_NORMAL
                    else -> false
                }
            }
        } catch (e: RuntimeException) {
            null
        }
        if (hit == null) {
            setSpatialStatus("No reliable ARCore surface hit · screen-only focus")
            return
        }
        try {
            val newAnchor = hit.createAnchor()
            synchronized(anchorLock) { spatialAnchor = newAnchor }
            setSpatialStatus("Surface found · locking spatial focus")
        } catch (e: RuntimeException) {
            setSpatialStatus("Could not anchor this surface · screen-only focus")
        }
    }

    private fun projectAnchor(frame: Frame, anchor: Anchor): PointF? {
        val camera = frame.camera
        val anchorMatrix = FloatArray(16)
        anchor.pose.toMatrix(anchorMatrix, 0)
        val viewMatrix = FloatArray(16)
        val projectionMatrix = FloatArray(16)
        camera.getViewMatrix(viewMatrix, 0)
        camera.getProjectionMatrix(projectionMatrix, 0, 0.05f, 100f)
        val viewProjection = FloatArray(16)
        android.opengl.Matrix.multiplyMM(viewProjection, 0, projectionMatrix, 0, viewMatrix, 0)
        val worldOrigin = floatArrayOf(anchorMatrix[12], anchorMatrix[13], anchorMatrix[14], 1f)
        val clip = FloatArray(4)
        android.opengl.Matrix.multiplyMV(clip, 0, viewProjection, 0, worldOrigin, 0)
        if (clip[3] <= 0f) return null
        val x = ((clip[0] / clip[3] + 1f) * 0.5f) * focusIndicator.width
        val y = ((1f - clip[1] / clip[3]) * 0.5f) * focusIndicator.height
        if (x !in 0f..focusIndicator.width.toFloat() ||
            y !in 0f..focusIndicator.height.toFloat()
        ) return null
        return PointF(x, y)
    }

    private fun retargetCameraMetering(point: PointF) {
        val previous = spatialMeteringPoint
        if (previous != null && hypot((point.x - previous.x).toDouble(), (point.y - previous.y).toDouble()) <
            METERING_REPROJECT_THRESHOLD_PX
        ) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastSpatialMeteringUpdateMs < SPATIAL_METERING_INTERVAL_MS) return
        lastSpatialMeteringUpdateMs = now
        spatialMeteringPoint = PointF(point.x, point.y)
        cameraHandler.post { applyAnchorMeteringPoint(point.x, point.y) }
    }

    private fun spatialMeteringStatus(): String {
        val characteristics = activeProfile?.characteristics
            ?: return "3D anchor tracked · camera metering unavailable"
        val hasAf = (characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        val hasAe = (characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0
        return when {
            hasAf && hasAe -> "3D focus anchored · Camera2 AF/AE follow the point"
            hasAf -> "3D anchor active · Camera2 AF follows; AE region unavailable"
            hasAe -> "3D anchor active · AF region unavailable; Camera2 AE follows"
            else -> "3D anchor tracked · camera metering regions unsupported"
        }
    }

    private fun applyAnchorMeteringPoint(x: Float, y: Float) {
        if (!arCoreActive) return
        val builder = previewRequestBuilder ?: return
        val activeSession = session ?: return
        val profile = activeProfile ?: return
        val region = meteringRegionForViewPoint(x, y) ?: return
        if ((profile.characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) == 0 &&
            (profile.characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) == 0
        ) return
        focusMeteringRegion = region
        focusAfSupported =
            (profile.characteristics.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0
        builder.set(
            CaptureRequest.CONTROL_AF_MODE,
            CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
        )
        builder.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
        applyFocusRegions(builder)
        try {
            activeSession.setRepeatingRequest(builder.build(), arCaptureCallback, cameraHandler)
        } catch (e: Exception) {
            setSpatialStatus("Camera2 focus could not follow anchor · screen marker retained")
        }
    }

    private fun loseSpatialAnchor(message: String) {
        synchronized(anchorLock) {
            spatialAnchor?.detach()
            spatialAnchor = null
        }
        runOnUiThread { focusIndicator.setTrackingLostState() }
        setSpatialStatus(message)
    }

    private fun setSpatialStatus(message: String) {
        if (spatialStatus == message) return
        spatialStatus = message
        updateFocusStatus(message)
    }

    private fun distanceBetween(first: FloatArray, second: FloatArray): Float {
        val dx = first[0] - second[0]
        val dy = first[1] - second[1]
        val dz = first[2] - second[2]
        return kotlin.math.sqrt(dx * dx + dy * dy + dz * dz)
    }

    private fun closeArCoreSession() {
        arCoreActive = false
        arCoreSharedCameraActive = false
        pendingSpatialTap.set(null)
        synchronized(anchorLock) {
            try {
                spatialAnchor?.detach()
            } catch (_: RuntimeException) {
            }
            spatialAnchor = null
        }
        val previous = arSession
        arSession = null
        sharedCamera = null
        arCameraId = null
        arTextureSize = null
        if (previous != null) {
            try {
                previous.close()
            } catch (_: RuntimeException) {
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
        if (arCoreActive) {
            try {
                arSession?.pause()
            } catch (_: CameraNotAvailableException) {
            }
        }
        arCoreActive = false
        focusGeneration++
        focusMeteringRegion = null
        focusAfSupported = false
        spatialMeteringPoint = null
        lastSpatialMeteringUpdateMs = 0L
        focusIndicator.clearFocusMarker()
        updateFocusStatus("World tracking unavailable · screen focus cleared")
        captureTimeoutRunnable?.let(cameraHandler::removeCallbacks)
        captureTimeoutRunnable = null
        session?.close()
        session = null
        cameraDevice?.close()
        cameraDevice = null
        closeArCoreSession()
        previewRequestBuilder = null
        previewSize = null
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

    private inner class FocusIndicatorView(context: android.content.Context) : View(context) {
        private val ringPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE6F0F6.toInt()
            style = Paint.Style.STROKE
            strokeWidth = dp(1.5f)
        }
        private val tickPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xDDE6F0F6.toInt()
            style = Paint.Style.STROKE
            strokeWidth = dp(2f)
            strokeCap = Paint.Cap.ROUND
        }
        private val centerPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = 0xFFE6F0F6.toInt()
            style = Paint.Style.FILL
        }
        private var point: PointF? = null
        private var focused = false
        private var indicatorVisible = false

        init {
            contentDescription = "Screen-fixed focus marker; world tracking unavailable"
        }

        fun setFocusPoint(x: Float, y: Float) {
            point = PointF(x, y)
            focused = false
            indicatorVisible = true
            contentDescription = "Screen-fixed focus marker; not world-anchored"
            invalidate()
        }

        fun setSpatialFocusPoint(x: Float, y: Float) {
            point = PointF(x, y)
            focused = true
            indicatorVisible = true
            contentDescription = "Focus marker projected from a tracked 3D world anchor"
            invalidate()
        }

        fun setTrackingPaused() {
            indicatorVisible = true
            focused = false
            contentDescription = "Spatial anchor retained; tracking paused, marker at last known projection"
            invalidate()
        }

        fun setTrackingLostState() {
            indicatorVisible = true
            focused = false
            contentDescription = "World tracking lost; showing screen-fixed focus fallback"
            invalidate()
        }

        fun setFocused(value: Boolean) {
            focused = value
            invalidate()
        }

        fun clearFocusMarker() {
            point = null
            focused = false
            indicatorVisible = false
            invalidate()
        }

        fun setIndicatorVisible(visible: Boolean) {
            indicatorVisible = visible
            if (!visible) {
                contentDescription = "Spatial focus target is outside the preview"
            }
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            if (!indicatorVisible) return
            val marker = point ?: return
            val color = if (focused) 0xFFC9E4D7.toInt() else 0xFFE6F0F6.toInt()
            ringPaint.color = color
            centerPaint.color = color
            val radius = dp(17f)
            val tickInner = dp(22f)
            val tickOuter = dp(28f)
            canvas.drawCircle(marker.x, marker.y, radius, ringPaint)
            canvas.drawCircle(marker.x, marker.y, dp(3f), centerPaint)
            for (index in 0 until 4) {
                val angle = Math.toRadians(index * 90.0)
                val dx = kotlin.math.cos(angle).toFloat()
                val dy = kotlin.math.sin(angle).toFloat()
                canvas.drawLine(
                    marker.x + dx * tickInner,
                    marker.y + dy * tickInner,
                    marker.x + dx * tickOuter,
                    marker.y + dy * tickOuter,
                    tickPaint
                )
            }
        }

        override fun onTouchEvent(event: MotionEvent): Boolean {
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> return true
                MotionEvent.ACTION_UP -> {
                    if (event.pointerCount == 1) focusAtPreviewPoint(event.x, event.y)
                    performClick()
                    return true
                }
                MotionEvent.ACTION_CANCEL -> return true
            }
            return true
        }

        override fun performClick(): Boolean {
            super.performClick()
            return true
        }

        private fun dp(value: Float): Float = value * resources.displayMetrics.density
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
        const val CAMERA_REOPEN_DELAY_MS = 250L
        const val FOCUS_REGION_DIVISOR = 12
        const val MIN_FOCUS_REGION_SIZE = 64
        const val METERING_REPROJECT_THRESHOLD_PX = 12f
        const val SPATIAL_METERING_INTERVAL_MS = 100L
        const val STANDARD_WIDE_EQUIVALENT_MM = 24f
        const val STANDARD_FULL_FRAME_DIAGONAL_MM = 43.266f
        const val OPTICAL_MATCH_TOLERANCE = 0.20f
    }
}
