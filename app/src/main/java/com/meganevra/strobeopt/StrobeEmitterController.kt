package com.meganevra.strobeopt

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.os.SystemClock
import androidx.camera.core.Camera
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.core.content.ContextCompat
import androidx.lifecycle.LifecycleOwner
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.roundToLong

class StrobeEmitterController(
    private val context: Context,
    private val lifecycleOwner: LifecycleOwner,
    private val onStatus: (EmitterStatus) -> Unit
) {
    enum class Backend { CAMERA_MANAGER_DIRECT, CAMERAX_SESSION }

    data class EmitterStatus(
        val running: Boolean,
        val targetHz: Double,
        val measuredHz: Double,
        val stepIndex: Int,
        val totalSteps: Int,
        val flashCount: Int,
        val avgCmdLatencyMs: Double,
        val avgJitterMs: Double,
        val skippedCount: Int,
        val note: String
    )

    data class StepSummary(
        val stepIndex: Int,
        val targetHz: Double,
        val dutyPct: Int,
        val dwellMs: Long,
        val toggles: Int,
        val flashes: Int,
        val measuredHz: Double,
        val avgCmdLatencyMs: Double,
        val maxCmdLatencyMs: Double,
        val avgJitterMs: Double,
        val maxJitterMs: Double,
        val skippedInFlight: Int
    )

    data class ToggleEvent(
        val tMs: Double,
        val stepIndex: Int,
        val targetHz: Double,
        val stateOn: Boolean,
        val jitterMs: Double,
        val cmdLatencyMs: Double
    )

    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val strobeThread = HandlerThread("StrobeEmitterThread", Process.THREAD_PRIORITY_URGENT_DISPLAY).apply { start() }
    private val strobeHandler = Handler(strobeThread.looper)
    private val cxExecutor = Executors.newSingleThreadExecutor()
    private val torchInFlight = AtomicBoolean(false)

    private var rearFlashCameraId: String? = null
    private var cxProvider: ProcessCameraProvider? = null
    private var boundCamera: Camera? = null

    @Volatile
    private var isRunning = false
    private var backend = Backend.CAMERA_MANAGER_DIRECT
    private var startHz = 5.0
    private var endHz = 25.0
    private var stepHz = 1.0
    private var dwellMs = 1500L
    private var dutyPct = 50

    private var sweepStartNs = 0L
    private var stepStartNs = 0L
    private var nextTickUptimeMs = 0L
    private var currentStepIdx = 0
    private var totalSteps = 1
    private var currentTargetHz = 5.0
    private var stateOn = false
    private var totalFlashes = 0

    // Per-step accumulators
    private var stepToggles = 0
    private var stepFlashes = 0
    private var stepFirstFlashNs = 0L
    private var stepLastFlashNs = 0L
    private var stepCmdLatSumMs = 0.0
    private var stepCmdLatMaxMs = 0.0
    private var stepJitterSumMs = 0.0
    private var stepJitterMaxMs = 0.0
    private var stepSkipped = 0

    private val stepSummaries = ArrayList<StepSummary>()
    private val toggleEvents = ArrayList<ToggleEvent>()
    private val dataLock = Any()

    init {
        rearFlashCameraId = findRearFlashCameraId()
    }

    private fun findRearFlashCameraId(): String? {
        return try {
            cameraManager.cameraIdList.firstOrNull { id ->
                val ch = cameraManager.getCameraCharacteristics(id)
                val facing = ch.get(CameraCharacteristics.LENS_FACING)
                val hasFlash = ch.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                facing == CameraCharacteristics.LENS_FACING_BACK && hasFlash
            } ?: cameraManager.cameraIdList.firstOrNull { id ->
                cameraManager.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
            }
        } catch (_: Exception) {
            null
        }
    }

    fun startSweep(
        selectedBackend: Backend,
        sHz: Double,
        eHz: Double,
        stHz: Double,
        dwMs: Long,
        dPct: Int
    ) {
        stop()
        backend = selectedBackend
        startHz = sHz.coerceIn(1.0, 35.0)
        endHz = eHz.coerceIn(startHz, 35.0)
        stepHz = stHz.coerceIn(0.25, 10.0)
        dwellMs = dwMs.coerceIn(400L, 10000L)
        dutyPct = dPct.coerceIn(15, 85)

        val steps = (((endHz - startHz) / stepHz) + 1.0001).toInt().coerceAtLeast(1)
        synchronized(dataLock) {
            stepSummaries.clear()
            toggleEvents.clear()
        }

        totalSteps = steps
        currentStepIdx = 0
        currentTargetHz = startHz
        totalFlashes = 0
        stateOn = false
        torchInFlight.set(false)
        resetStepAccumulators()

        if (backend == Backend.CAMERAX_SESSION) {
            bindCameraXForTorch {
                beginSweepLoop()
            }
        } else {
            unbindCameraX()
            beginSweepLoop()
        }
    }

    private fun bindCameraXForTorch(onReady: () -> Unit) {
        val fut = ProcessCameraProvider.getInstance(context)
        fut.addListener({
            try {
                val provider = fut.get()
                cxProvider = provider
                provider.unbindAll()
                val analysis = ImageAnalysis.Builder()
                    .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                    .build()
                analysis.setAnalyzer(cxExecutor) { it.close() }
                boundCamera = provider.bindToLifecycle(lifecycleOwner, CameraSelector.DEFAULT_BACK_CAMERA, analysis)
                onReady()
            } catch (e: Exception) {
                onStatus(
                    EmitterStatus(
                        false, startHz, 0.0, 0, totalSteps, 0, 0.0, 0.0, 0,
                        "CameraX bind error: ${e.message}"
                    )
                )
            }
        }, ContextCompat.getMainExecutor(context))
    }

    private fun unbindCameraX() {
        ContextCompat.getMainExecutor(context).execute {
            try {
                cxProvider?.unbindAll()
            } catch (_: Exception) {}
            boundCamera = null
        }
    }

    private fun beginSweepLoop() {
        isRunning = true
        sweepStartNs = SystemClock.elapsedRealtimeNanos()
        stepStartNs = sweepStartNs
        nextTickUptimeMs = SystemClock.uptimeMillis()
        strobeHandler.post(sweepRunnable)
    }

    private fun resetStepAccumulators() {
        stepToggles = 0
        stepFlashes = 0
        stepFirstFlashNs = 0L
        stepLastFlashNs = 0L
        stepCmdLatSumMs = 0.0
        stepCmdLatMaxMs = 0.0
        stepJitterSumMs = 0.0
        stepJitterMaxMs = 0.0
        stepSkipped = 0
    }

    private fun finalizeCurrentStep() {
        if (stepToggles == 0 && stepSkipped == 0) return
        val measuredHz = if (stepFlashes >= 2 && stepLastFlashNs > stepFirstFlashNs) {
            (stepFlashes - 1) * 1_000_000_000.0 / (stepLastFlashNs - stepFirstFlashNs).toDouble()
        } else 0.0
        val avgLat = if (stepToggles > 0) stepCmdLatSumMs / stepToggles else 0.0
        val avgJit = if (stepToggles > 0) stepJitterSumMs / stepToggles else 0.0
        synchronized(dataLock) {
            stepSummaries.add(
                StepSummary(
                    stepIndex = currentStepIdx,
                    targetHz = currentTargetHz,
                    dutyPct = dutyPct,
                    dwellMs = dwellMs,
                    toggles = stepToggles,
                    flashes = stepFlashes,
                    measuredHz = measuredHz,
                    avgCmdLatencyMs = avgLat,
                    maxCmdLatencyMs = stepCmdLatMaxMs,
                    avgJitterMs = avgJit,
                    maxJitterMs = stepJitterMaxMs,
                    skippedInFlight = stepSkipped
                )
            )
        }
    }

    private val sweepRunnable = object : Runnable {
        override fun run() {
            if (!isRunning) return
            val nowMs = SystemClock.uptimeMillis()
            val nowNs = SystemClock.elapsedRealtimeNanos()

            // Check if current dwell step finished
            val stepElapsedMs = (nowNs - stepStartNs) / 1_000_000L
            if (stepElapsedMs >= dwellMs) {
                finalizeCurrentStep()
                currentStepIdx++
                if (currentStepIdx >= totalSteps) {
                    stopInternal("Sweep complete ($totalSteps steps)")
                    return
                }
                currentTargetHz = (startHz + currentStepIdx * stepHz).coerceAtMost(endHz)
                stepStartNs = nowNs
                resetStepAccumulators()
            }

            val periodMs = 1000.0 / currentTargetHz
            val nextIsOn = !stateOn
            val phaseMs = if (nextIsOn) {
                (periodMs * (dutyPct / 100.0)).roundToLong().coerceAtLeast(10L)
            } else {
                (periodMs * ((100 - dutyPct) / 100.0)).roundToLong().coerceAtLeast(10L)
            }

            val jitterMs = abs(nowMs - nextTickUptimeMs).toDouble()
            nextTickUptimeMs = if (nowMs - nextTickUptimeMs > phaseMs * 2L) {
                nowMs + phaseMs
            } else {
                nextTickUptimeMs + phaseMs
            }
            strobeHandler.postAtTime(this, nextTickUptimeMs)

            if (backend == Backend.CAMERA_MANAGER_DIRECT) {
                val camId = rearFlashCameraId
                if (camId != null) {
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    try {
                        cameraManager.setTorchMode(camId, nextIsOn)
                    } catch (_: Exception) {}
                    val t1 = SystemClock.elapsedRealtimeNanos()
                    val latMs = (t1 - t0) / 1_000_000.0
                    recordToggle(nowNs, nextIsOn, jitterMs, latMs)
                }
            } else {
                if (torchInFlight.compareAndSet(false, true)) {
                    val t0 = SystemClock.elapsedRealtimeNanos()
                    try {
                        val fut = boundCamera?.cameraControl?.enableTorch(nextIsOn)
                        if (fut != null) {
                            fut.addListener({
                                val t1 = SystemClock.elapsedRealtimeNanos()
                                torchInFlight.set(false)
                                val latMs = (t1 - t0) / 1_000_000.0
                                recordToggle(nowNs, nextIsOn, jitterMs, latMs)
                            }, cxExecutor)
                        } else {
                            torchInFlight.set(false)
                        }
                    } catch (_: Exception) {
                        torchInFlight.set(false)
                    }
                } else {
                    stepSkipped++
                }
            }
            stateOn = nextIsOn
        }
    }

    private fun recordToggle(nowNs: Long, isOn: Boolean, jitterMs: Double, latMs: Double) {
        stepToggles++
        stepCmdLatSumMs += latMs
        if (latMs > stepCmdLatMaxMs) stepCmdLatMaxMs = latMs
        stepJitterSumMs += jitterMs
        if (jitterMs > stepJitterMaxMs) stepJitterMaxMs = jitterMs

        if (isOn) {
            totalFlashes++
            stepFlashes++
            if (stepFirstFlashNs == 0L) stepFirstFlashNs = nowNs
            stepLastFlashNs = nowNs
        }

        val tMs = (nowNs - sweepStartNs) / 1_000_000.0
        synchronized(dataLock) {
            if (toggleEvents.size < 15000) {
                toggleEvents.add(ToggleEvent(tMs, currentStepIdx, currentTargetHz, isOn, jitterMs, latMs))
            }
        }

        val measuredHz = if (stepFlashes >= 2 && stepLastFlashNs > stepFirstFlashNs) {
            (stepFlashes - 1) * 1_000_000_000.0 / (stepLastFlashNs - stepFirstFlashNs).toDouble()
        } else 0.0

        onStatus(
            EmitterStatus(
                running = isRunning,
                targetHz = currentTargetHz,
                measuredHz = measuredHz,
                stepIndex = currentStepIdx + 1,
                totalSteps = totalSteps,
                flashCount = totalFlashes,
                avgCmdLatencyMs = stepCmdLatSumMs / stepToggles.coerceAtLeast(1),
                avgJitterMs = stepJitterSumMs / stepToggles.coerceAtLeast(1),
                skippedCount = stepSkipped,
                note = "Active (${backend.name})"
            )
        )
    }

    fun stop() {
        if (isRunning) {
            finalizeCurrentStep()
        }
        stopInternal("Stopped")
    }

    private fun stopInternal(note: String) {
        isRunning = false
        strobeHandler.removeCallbacks(sweepRunnable)
        stateOn = false
        torchInFlight.set(false)
        try {
            rearFlashCameraId?.let { cameraManager.setTorchMode(it, false) }
        } catch (_: Exception) {}
        try {
            boundCamera?.cameraControl?.enableTorch(false)
        } catch (_: Exception) {}
        unbindCameraX()
        onStatus(
            EmitterStatus(
                running = false,
                targetHz = currentTargetHz,
                measuredHz = 0.0,
                stepIndex = (currentStepIdx + 1).coerceAtMost(totalSteps),
                totalSteps = totalSteps,
                flashCount = totalFlashes,
                avgCmdLatencyMs = 0.0,
                avgJitterMs = 0.0,
                skippedCount = stepSkipped,
                note = note
            )
        )
    }

    fun exportJson(): JSONObject {
        val root = JSONObject()
        root.put("role", "EMITTER")
        root.put("device_model", Build.MODEL)
        root.put("device_hardware", Build.HARDWARE)
        root.put("sdk_int", Build.VERSION.SDK_INT)
        root.put("backend", backend.name)
        root.put("start_hz", startHz)
        root.put("end_hz", endHz)
        root.put("step_hz", stepHz)
        root.put("dwell_ms", dwellMs)
        root.put("duty_pct", dutyPct)
        root.put("total_flashes", totalFlashes)

        val stepsArr = JSONArray()
        val eventsArr = JSONArray()
        synchronized(dataLock) {
            for (s in stepSummaries) {
                stepsArr.put(JSONObject().apply {
                    put("step_index", s.stepIndex)
                    put("target_hz", s.targetHz)
                    put("measured_hz", ((s.measuredHz * 1000.0).roundToLong() / 1000.0))
                    put("duty_pct", s.dutyPct)
                    put("dwell_ms", s.dwellMs)
                    put("toggles", s.toggles)
                    put("flashes", s.flashes)
                    put("avg_cmd_latency_ms", ((s.avgCmdLatencyMs * 1000.0).roundToLong() / 1000.0))
                    put("max_cmd_latency_ms", ((s.maxCmdLatencyMs * 1000.0).roundToLong() / 1000.0))
                    put("avg_jitter_ms", ((s.avgJitterMs * 1000.0).roundToLong() / 1000.0))
                    put("max_jitter_ms", ((s.maxJitterMs * 1000.0).roundToLong() / 1000.0))
                    put("skipped_in_flight", s.skippedInFlight)
                })
            }
            for (e in toggleEvents) {
                eventsArr.put(JSONObject().apply {
                    put("t_ms", ((e.tMs * 100.0).roundToLong() / 100.0))
                    put("step", e.stepIndex)
                    put("target_hz", e.targetHz)
                    put("on", e.stateOn)
                    put("jitter_ms", ((e.jitterMs * 1000.0).roundToLong() / 1000.0))
                    put("cmd_latency_ms", ((e.cmdLatencyMs * 1000.0).roundToLong() / 1000.0))
                })
            }
        }
        root.put("step_summaries", stepsArr)
        root.put("toggle_events", eventsArr)
        return root
    }

    fun shutdown() {
        stop()
        strobeThread.quitSafely()
        cxExecutor.shutdown()
    }
}
