package com.meganevra.strobeopt

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.ImageFormat
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraConstrainedHighSpeedCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.params.StreamConfigurationMap
import android.media.Image
import android.media.ImageReader
import android.media.MediaRecorder
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.os.ParcelFileDescriptor
import android.os.Process
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToLong
import kotlin.math.sqrt

class FlareReceiverController(
    private val context: Context,
    private val onStatus: (ReceiverStatus) -> Unit,
    private val onLumaSample: (meanLuma: Float, threshold: Float, isOn: Boolean) -> Unit
) {
    data class CameraCapInfo(
        val cameraId: String,
        val supportsHighSpeed: Boolean,
        val bestHighSpeedRange: Range<Int>?,
        val bestHighSpeedSize: Size?,
        val bestStandardRange: Range<Int>,
        val analysisSize: Size
    )

    data class ReceiverStatus(
        val running: Boolean,
        val modeLabel: String,
        val captureFps: Double,
        val measuredHz: Double,
        val dutyPct: Double,
        val jitterMs: Double,
        val flashCount: Int,
        val frameCount: Long,
        val isFlashOn: Boolean,
        val mp4Path: String?
    )

    data class FlashEvent(
        val tMs: Double,
        val periodMs: Double,
        val instHz: Double,
        val dutyPct: Double,
        val peakLuma: Int,
        val contrast: Double
    )

    data class SecondBucket(
        val secIndex: Int,
        val frames: Int,
        val fps: Double,
        val flashes: Int,
        val measuredHz: Double,
        val avgPeriodMs: Double,
        val jitterMs: Double,
        val avgDutyPct: Double
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var camThread: HandlerThread? = null
    private var camHandler: Handler? = null

    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var imageReader: ImageReader? = null
    private var mediaRecorder: MediaRecorder? = null
    private var recorderPfd: ParcelFileDescriptor? = null
    private var currentMp4Label: String? = null

    @Volatile
    private var isRunning = false
    private var capInfo: CameraCapInfo? = null
    private var activeModeLabel = "Idle"
    private var activeTargetRange: Range<Int> = Range(30, 30)

    // Luma & edge detection state
    private var startSensorNs = 0L
    private var lastFrameNs = 0L
    private var frameCount = 0L
    private var envMin = 255.0
    private var envMax = 0.0
    private var flareStateOn = false
    private var lastRiseNs = 0L
    private var lastFallNs = 0L
    private var lastPeriodMs = 0.0
    private var lastDutyPct = 50.0
    private var flashCount = 0
    private var currentPeakLuma = 0

    // Per-second sliding bucket
    private var bucketSecIdx = 0
    private var bucketStartNs = 0L
    private var bucketFrames = 0
    private var bucketFlashes = 0
    private val bucketPeriods = ArrayList<Double>()
    private val bucketDuties = ArrayList<Double>()

    private val flashEvents = ArrayList<FlashEvent>()
    private val secondBuckets = ArrayList<SecondBucket>()
    private val dataLock = Any()

    fun queryCapabilities(): CameraCapInfo {
        capInfo?.let { return it }
        val camId = cameraManager.cameraIdList.firstOrNull { id ->
            cameraManager.getCameraCharacteristics(id)
                .get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK
        } ?: cameraManager.cameraIdList.first()

        val ch = cameraManager.getCameraCharacteristics(camId)
        val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val hasHighSpeed = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_CONSTRAINED_HIGH_SPEED_VIDEO)
        val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

        var bestHsRange: Range<Int>? = null
        var bestHsSize: Size? = null
        if (hasHighSpeed && map != null) {
            val hsRanges = map.highSpeedVideoFpsRanges ?: emptyArray()
            bestHsRange = hsRanges.maxByOrNull { it.upper * 1000 + it.lower }
            if (bestHsRange != null) {
                val sizes = map.getHighSpeedVideoSizesFor(bestHsRange) ?: emptyArray()
                // Prefer smaller high-speed resolution (640x480 or 1280x720) to avoid bandwidth drops
                bestHsSize = sizes.minByOrNull { abs(it.width * it.height - 640 * 480) }
            }
        }

        val aeRanges = ch.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
            ?: arrayOf(Range(30, 30))
        val bestStd = aeRanges.maxByOrNull { it.upper * 1000 + it.lower } ?: Range(30, 30)

        val yuvSizes = map?.getOutputSizes(ImageFormat.YUV_420_888) ?: arrayOf(Size(640, 480))
        val analysisSize = yuvSizes.minByOrNull { abs(it.width * it.height - 640 * 480) } ?: Size(640, 480)

        return CameraCapInfo(
            cameraId = camId,
            supportsHighSpeed = hasHighSpeed && bestHsRange != null && bestHsSize != null,
            bestHighSpeedRange = bestHsRange,
            bestHighSpeedSize = bestHsSize,
            bestStandardRange = bestStd,
            analysisSize = analysisSize
        ).also { capInfo = it }
    }

    @SuppressLint("MissingPermission")
    fun start(textureView: TextureView, recordMp4: Boolean, preferHighSpeed: Boolean) {
        stop()
        val info = queryCapabilities()
        resetMetrics()

        val thread = HandlerThread("StrobeReceiverCam", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
        camThread = thread
        val handler = Handler(thread.looper)
        camHandler = handler
        isRunning = true

        try {
            cameraManager.openCamera(info.cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(device: CameraDevice) {
                    if (!isRunning) {
                        device.close()
                        return
                    }
                    cameraDevice = device
                    configureSession(device, info, textureView, recordMp4, preferHighSpeed, handler)
                }

                override fun onDisconnected(device: CameraDevice) {
                    device.close()
                    stop()
                }

                override fun onError(device: CameraDevice, error: Int) {
                    device.close()
                    stop()
                }
            }, handler)
        } catch (e: Exception) {
            stop()
        }
    }

    private fun configureSession(
        device: CameraDevice,
        info: CameraCapInfo,
        textureView: TextureView,
        recordMp4: Boolean,
        preferHighSpeed: Boolean,
        handler: Handler,
        hsAllowPreview: Boolean = true,
        isFallback: Boolean = false
    ) {
        val tryHighSpeed = preferHighSpeed && info.supportsHighSpeed &&
            (info.bestHighSpeedRange?.upper ?: 0) >= 60 && !recordMp4

        val useSize = if (tryHighSpeed && info.bestHighSpeedSize != null) {
            info.bestHighSpeedSize
        } else {
            info.analysisSize
        }
        activeTargetRange = if (tryHighSpeed && info.bestHighSpeedRange != null) {
            info.bestHighSpeedRange
        } else {
            info.bestStandardRange
        }

        val st: SurfaceTexture? = textureView.surfaceTexture
        st?.setDefaultBufferSize(useSize.width, useSize.height)
        val previewSurface = if (!tryHighSpeed || hsAllowPreview) st?.let { Surface(it) } else null

        imageReader?.close()
        val reader = ImageReader.newInstance(
            useSize.width,
            useSize.height,
            ImageFormat.YUV_420_888,
            if (tryHighSpeed) 12 else 6
        )
        reader.setOnImageAvailableListener({ r ->
            val img = r.acquireLatestImage() ?: return@setOnImageAvailableListener
            try {
                if (isRunning) processYuvImage(img)
            } finally {
                img.close()
            }
        }, handler)
        imageReader = reader

        val surfaces = ArrayList<Surface>()
        if (previewSurface != null) surfaces.add(previewSurface)
        surfaces.add(reader.surface)

        if (recordMp4 && !tryHighSpeed) {
            val recSurface = prepareMediaRecorder(useSize)
            if (recSurface != null) surfaces.add(recSurface)
        }

        val modeTag = when {
            tryHighSpeed && hsAllowPreview -> " [HS]"
            tryHighSpeed -> " [HS-NOPREV]"
            isFallback -> " [STD-FALLBACK]"
            else -> " [STD]"
        }
        activeModeLabel = "${useSize.width}x${useSize.height} @ ${activeTargetRange.lower}-${activeTargetRange.upper} FPS$modeTag" +
            if (recordMp4 && !tryHighSpeed && currentMp4Label != null) " + MP4" else ""

        val sessionCallback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(session: CameraCaptureSession) {
                if (!isRunning) {
                    session.close()
                    return
                }
                captureSession = session
                try {
                    val template = if (tryHighSpeed || recordMp4) {
                        CameraDevice.TEMPLATE_RECORD
                    } else {
                        CameraDevice.TEMPLATE_PREVIEW
                    }
                    val req = device.createCaptureRequest(template).apply {
                        surfaces.forEach { addTarget(it) }
                        set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, activeTargetRange)
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_VIDEO)
                    }.build()

                    if (session is CameraConstrainedHighSpeedCaptureSession) {
                        val list = session.createHighSpeedRequestList(req)
                        session.setRepeatingBurst(list, null, handler)
                    } else {
                        session.setRepeatingRequest(req, null, handler)
                    }
                    if (recordMp4 && !tryHighSpeed) {
                        mediaRecorder?.start()
                    }
                } catch (_: Exception) {
                    if (tryHighSpeed) {
                        if (hsAllowPreview) {
                            configureSession(device, info, textureView, recordMp4, true, handler, hsAllowPreview = false, isFallback = false)
                        } else {
                            configureSession(device, info, textureView, recordMp4, false, handler, hsAllowPreview = true, isFallback = true)
                        }
                    } else {
                        stop()
                    }
                }
            }

            override fun onConfigureFailed(session: CameraCaptureSession) {
                if (tryHighSpeed) {
                    if (hsAllowPreview) {
                        configureSession(device, info, textureView, recordMp4, true, handler, hsAllowPreview = false, isFallback = false)
                    } else {
                        configureSession(device, info, textureView, recordMp4, false, handler, hsAllowPreview = true, isFallback = true)
                    }
                } else if (recordMp4) {
                    releaseRecorder()
                    configureSession(device, info, textureView, false, false, handler, hsAllowPreview = true, isFallback = true)
                } else {
                    stop()
                }
            }
        }

        try {
            @Suppress("DEPRECATION")
            if (tryHighSpeed) {
                device.createConstrainedHighSpeedCaptureSession(surfaces, sessionCallback, handler)
            } else {
                device.createCaptureSession(surfaces, sessionCallback, handler)
            }
        } catch (_: Exception) {
            if (tryHighSpeed) {
                if (hsAllowPreview) {
                    configureSession(device, info, textureView, recordMp4, true, handler, hsAllowPreview = false, isFallback = false)
                } else {
                    configureSession(device, info, textureView, recordMp4, false, handler, hsAllowPreview = true, isFallback = true)
                }
            } else {
                stop()
            }
        }
    }

    private fun prepareMediaRecorder(size: Size): Surface? {
        return try {
            val fileName = "strobe_video_${System.currentTimeMillis()}.mp4"
            val mr = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else @Suppress("DEPRECATION") MediaRecorder()
            mr.setVideoSource(MediaRecorder.VideoSource.SURFACE)
            mr.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
            mr.setVideoEncoder(MediaRecorder.VideoEncoder.H264)
            mr.setVideoEncodingBitRate(8_000_000)
            mr.setVideoFrameRate(activeTargetRange.upper.coerceAtLeast(30))
            mr.setVideoSize(size.width, size.height)

            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Video.Media.DISPLAY_NAME, fileName)
                    put(MediaStore.Video.Media.MIME_TYPE, "video/mp4")
                    put(MediaStore.Video.Media.RELATIVE_PATH, Environment.DIRECTORY_MOVIES + "/StrobeOpt")
                }
                val uri = context.contentResolver.insert(MediaStore.Video.Media.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    val pfd = context.contentResolver.openFileDescriptor(uri, "rw")
                    if (pfd != null) {
                        recorderPfd = pfd
                        mr.setOutputFile(pfd.fileDescriptor)
                        currentMp4Label = "Movies/StrobeOpt/$fileName"
                    }
                }
            } else {
                val dir = File(context.cacheDir, "exports").apply { mkdirs() }
                val outFile = File(dir, fileName)
                mr.setOutputFile(outFile.absolutePath)
                currentMp4Label = outFile.absolutePath
            }
            mr.prepare()
            mediaRecorder = mr
            mr.surface
        } catch (_: Exception) {
            releaseRecorder()
            null
        }
    }

    private fun releaseRecorder() {
        try {
            mediaRecorder?.stop()
        } catch (_: Exception) {}
        try {
            mediaRecorder?.reset()
            mediaRecorder?.release()
        } catch (_: Exception) {}
        mediaRecorder = null
        try {
            recorderPfd?.close()
        } catch (_: Exception) {}
        recorderPfd = null
    }

    private fun resetMetrics() {
        startSensorNs = 0L
        lastFrameNs = 0L
        frameCount = 0L
        envMin = 255.0
        envMax = 0.0
        flareStateOn = false
        lastRiseNs = 0L
        lastFallNs = 0L
        lastPeriodMs = 0.0
        lastDutyPct = 50.0
        flashCount = 0
        currentPeakLuma = 0
        bucketSecIdx = 0
        bucketStartNs = 0L
        bucketFrames = 0
        bucketFlashes = 0
        bucketPeriods.clear()
        bucketDuties.clear()
        synchronized(dataLock) {
            flashEvents.clear()
            secondBuckets.clear()
        }
    }

    private fun processYuvImage(image: Image) {
        val yPlane = image.planes[0]
        val buf = yPlane.buffer
        val w = image.width
        val h = image.height
        val rowStride = yPlane.rowStride
        val pixStride = yPlane.pixelStride

        // Center 25% ROI
        val x0 = (w * 3) / 8
        val x1 = (w * 5) / 8
        val y0 = (h * 3) / 8
        val y1 = (h * 5) / 8

        var sum = 0L
        var count = 0
        var peak = 0
        var y = y0
        while (y < y1) {
            val rowBase = y * rowStride
            var x = x0
            while (x < x1) {
                val idx = rowBase + x * pixStride
                if (idx < buf.limit()) {
                    val v = buf.get(idx).toInt() and 0xFF
                    sum += v
                    if (v > peak) peak = v
                    count++
                }
                x += 2
            }
            y += 2
        }
        if (count == 0) return

        val meanLuma = sum.toDouble() / count.toDouble()
        val tsNs = if (image.timestamp > 0L) image.timestamp else SystemClock.elapsedRealtimeNanos()
        if (startSensorNs == 0L) {
            startSensorNs = tsNs
            bucketStartNs = tsNs
        }
        frameCount++
        bucketFrames++

        val dtFrameNs = if (lastFrameNs > 0L) (tsNs - lastFrameNs) else 0L
        lastFrameNs = tsNs
        val instFps = if (dtFrameNs > 0L) 1_000_000_000.0 / dtFrameNs.toDouble() else 0.0

        // Slow decay envelope tracking so auto-exposure or ambient changes adapt smoothly
        envMin = min(envMin * 0.995 + meanLuma * 0.005, meanLuma)
        envMax = max(envMax * 0.995 + meanLuma * 0.005, meanLuma)
        val span = envMax - envMin
        val onThresh = envMin + span * 0.62
        val offThresh = envMin + span * 0.35

        if (span >= 16.0) {
            if (!flareStateOn && meanLuma >= onThresh) {
                flareStateOn = true
                currentPeakLuma = peak
                if (lastRiseNs > 0L && tsNs > lastRiseNs) {
                    val periodMs = (tsNs - lastRiseNs) / 1_000_000.0
                    if (periodMs in 15.0..2000.0) {
                        lastPeriodMs = periodMs
                        val instHz = 1000.0 / periodMs
                        if (lastFallNs > lastRiseNs) {
                            val onMs = (lastFallNs - lastRiseNs) / 1_000_000.0
                            lastDutyPct = ((onMs / periodMs) * 100.0).coerceIn(1.0, 99.0)
                        }
                        flashCount++
                        bucketFlashes++
                        bucketPeriods.add(periodMs)
                        bucketDuties.add(lastDutyPct)
                        val tMs = (tsNs - startSensorNs) / 1_000_000.0
                        synchronized(dataLock) {
                            if (flashEvents.size < 10000) {
                                flashEvents.add(
                                    FlashEvent(
                                        tMs = tMs,
                                        periodMs = periodMs,
                                        instHz = instHz,
                                        dutyPct = lastDutyPct,
                                        peakLuma = currentPeakLuma,
                                        contrast = span
                                    )
                                )
                            }
                        }
                    }
                } else {
                    flashCount++
                }
                lastRiseNs = tsNs
            } else if (flareStateOn) {
                if (peak > currentPeakLuma) currentPeakLuma = peak
                if (meanLuma <= offThresh) {
                    flareStateOn = false
                    lastFallNs = tsNs
                }
            }
        }

        // Flush 1-second bucket
        val bucketElapsedNs = tsNs - bucketStartNs
        if (bucketElapsedNs >= 1_000_000_000L) {
            val fps = bucketFrames * 1_000_000_000.0 / bucketElapsedNs.toDouble()
            val avgP = if (bucketPeriods.isNotEmpty()) bucketPeriods.average() else 0.0
            val hz = if (avgP > 0.0) 1000.0 / avgP else 0.0
            val jit = if (bucketPeriods.size >= 2) {
                var s2 = 0.0
                for (p in bucketPeriods) s2 += (p - avgP) * (p - avgP)
                sqrt(s2 / bucketPeriods.size)
            } else 0.0
            val avgDuty = if (bucketDuties.isNotEmpty()) bucketDuties.average() else 0.0

            synchronized(dataLock) {
                secondBuckets.add(
                    SecondBucket(
                        secIndex = bucketSecIdx++,
                        frames = bucketFrames,
                        fps = fps,
                        flashes = bucketFlashes,
                        measuredHz = hz,
                        avgPeriodMs = avgP,
                        jitterMs = jit,
                        avgDutyPct = avgDuty
                    )
                )
            }
            bucketStartNs = tsNs
            bucketFrames = 0
            bucketFlashes = 0
            bucketPeriods.clear()
            bucketDuties.clear()
        }

        onLumaSample(meanLuma.toFloat(), ((onThresh + offThresh) * 0.5).toFloat(), flareStateOn)

        if (frameCount % 3L == 0L) {
            val curHz = if (lastPeriodMs > 0.0) 1000.0 / lastPeriodMs else 0.0
            val lastJit = synchronized(dataLock) { secondBuckets.lastOrNull()?.jitterMs ?: 0.0 }
            onStatus(
                ReceiverStatus(
                    running = isRunning,
                    modeLabel = activeModeLabel,
                    captureFps = instFps,
                    measuredHz = curHz,
                    dutyPct = lastDutyPct,
                    jitterMs = lastJit,
                    flashCount = flashCount,
                    frameCount = frameCount,
                    isFlashOn = flareStateOn,
                    mp4Path = currentMp4Label
                )
            )
        }
    }

    fun stop() {
        isRunning = false
        try {
            captureSession?.stopRepeating()
        } catch (_: Exception) {}
        try {
            captureSession?.close()
        } catch (_: Exception) {}
        captureSession = null
        try {
            cameraDevice?.close()
        } catch (_: Exception) {}
        cameraDevice = null
        try {
            imageReader?.close()
        } catch (_: Exception) {}
        imageReader = null
        releaseRecorder()
        camThread?.quitSafely()
        camThread = null
        camHandler = null
        onStatus(
            ReceiverStatus(
                running = false,
                modeLabel = activeModeLabel,
                captureFps = 0.0,
                measuredHz = if (lastPeriodMs > 0.0) 1000.0 / lastPeriodMs else 0.0,
                dutyPct = lastDutyPct,
                jitterMs = synchronized(dataLock) { secondBuckets.lastOrNull()?.jitterMs ?: 0.0 },
                flashCount = flashCount,
                frameCount = frameCount,
                isFlashOn = false,
                mp4Path = currentMp4Label
            )
        )
    }

    private fun r2(v: Double) = (v * 100.0).roundToLong() / 100.0
    private fun r3(v: Double) = (v * 1000.0).roundToLong() / 1000.0

    fun exportJson(): JSONObject {
        val info = queryCapabilities()
        val root = JSONObject()
        root.put("role", "RECEIVER")
        root.put("device_model", Build.MODEL)
        root.put("device_hardware", Build.HARDWARE)
        root.put("sdk_int", Build.VERSION.SDK_INT)
        root.put("active_mode", activeModeLabel)
        root.put("target_fps_range", "${activeTargetRange.lower}-${activeTargetRange.upper}")
        root.put("supports_constrained_high_speed", info.supportsHighSpeed)
        root.put("best_high_speed_range", info.bestHighSpeedRange?.toString() ?: "none")
        root.put("total_frames", frameCount)
        root.put("detected_flashes", flashCount)
        root.put("mp4_path", currentMp4Label ?: JSONObject.NULL)

        val bucketsArr = JSONArray()
        val eventsArr = JSONArray()
        synchronized(dataLock) {
            for (b in secondBuckets) {
                bucketsArr.put(JSONObject().apply {
                    put("sec", b.secIndex)
                    put("frames", b.frames)
                    put("fps", r2(b.fps))
                    put("flashes", b.flashes)
                    put("measured_hz", r3(b.measuredHz))
                    put("avg_period_ms", r3(b.avgPeriodMs))
                    put("jitter_ms", r3(b.jitterMs))
                    put("avg_duty_pct", r2(b.avgDutyPct))
                })
            }
            for (e in flashEvents) {
                eventsArr.put(JSONObject().apply {
                    put("t_ms", r2(e.tMs))
                    put("period_ms", r3(e.periodMs))
                    put("inst_hz", r3(e.instHz))
                    put("duty_pct", r2(e.dutyPct))
                    put("peak_luma", e.peakLuma)
                    put("contrast", r2(e.contrast))
                })
            }
        }
        root.put("per_second_summary", bucketsArr)
        root.put("flash_events", eventsArr)
        return root
    }

    fun shutdown() {
        stop()
    }
}
