package com.meganevra.strobeopt

import android.Manifest
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.SurfaceTexture
import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Bundle
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.content.FileProvider
import org.json.JSONObject
import java.io.File
import java.util.Locale
import kotlin.math.roundToInt

class MainActivity : AppCompatActivity() {

    enum class AppRole { EMITTER, RECEIVER }

    private var currentRole = AppRole.EMITTER

    private lateinit var emitter: StrobeEmitterController
    private lateinit var receiver: FlareReceiverController

    private lateinit var btnRoleEmitter: Button
    private lateinit var btnRoleReceiver: Button
    private lateinit var emitterPanel: LinearLayout
    private lateinit var receiverPanel: LinearLayout

    // Emitter UI
    private lateinit var tvEmitterStats: TextView
    private lateinit var tvStartHz: TextView
    private lateinit var tvEndHz: TextView
    private lateinit var tvStepHz: TextView
    private lateinit var tvDwellMs: TextView
    private lateinit var tvDutyPct: TextView
    private lateinit var btnBackend: Button
    private lateinit var btnStartSweep: Button
    private lateinit var btnExportEmitter: Button

    private var startHz = 5.0
    private var endHz = 25.0
    private var stepHz = 1.0
    private var dwellMs = 1500L
    private var dutyPct = 50
    private var emitterBackend = StrobeEmitterController.Backend.CAMERA_MANAGER_DIRECT
    private var emitterRunning = false

    // Receiver UI
    private lateinit var tvReceiverCaps: TextView
    private lateinit var tvReceiverStats: TextView
    private lateinit var textureView: TextureView
    private lateinit var sparkView: LumaSparkView
    private lateinit var chkRecordMp4: CheckBox
    private lateinit var chkHighSpeed: CheckBox
    private lateinit var btnStartReceiver: Button
    private lateinit var btnExportReceiver: Button
    private var receiverRunning = false

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (!granted) {
            Toast.makeText(this, "Camera permission required", Toast.LENGTH_LONG).show()
        } else {
            refreshReceiverCapabilities()
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        emitter = StrobeEmitterController(this, this) { st ->
            runOnUiThread {
                emitterRunning = st.running
                btnStartSweep.text = if (st.running) "STOP SWEEP" else "START SWEEP"
                btnStartSweep.background = roundedBg(if (st.running) "#dc2626" else "#10b981")
                tvEmitterStats.text = String.format(
                    Locale.US,
                    "STATUS: %s\nStep %d/%d • Target: %.1f Hz • Measured: %.2f Hz\nFlashes: %d • Avg HAL Lat: %.2f ms • Jitter: %.2f ms • Skipped: %d",
                    st.note, st.stepIndex, st.totalSteps, st.targetHz, st.measuredHz,
                    st.flashCount, st.avgCmdLatencyMs, st.avgJitterMs, st.skippedCount
                )
            }
        }

        receiver = FlareReceiverController(
            context = this,
            onStatus = { st ->
                runOnUiThread {
                    receiverRunning = st.running
                    btnStartReceiver.text = if (st.running) "STOP RECEIVER" else "START RECEIVER"
                    btnStartReceiver.background = roundedBg(if (st.running) "#dc2626" else "#0284c7")
                    val flashInd = if (st.isFlashOn) "FLASH:ON" else "FLASH:OFF"
                    tvReceiverStats.text = String.format(
                        Locale.US,
                        "MODE: %s | %s\nCapture FPS: %.1f • Measured: %.2f Hz • Duty: %.1f%%\nFlashes: %d • Frames: %d • Jitter: %.2f ms%s",
                        st.modeLabel, flashInd, st.captureFps, st.measuredHz, st.dutyPct,
                        st.flashCount, st.frameCount, st.jitterMs,
                        if (st.mp4Path != null) "\nMP4: ${st.mp4Path}" else ""
                    )
                }
            },
            onLumaSample = { mean, thresh, isOn ->
                sparkView.pushSample(mean, thresh, isOn)
            }
        )

        val dp = resources.displayMetrics.density
        fun px(v: Int) = (v * dp).roundToInt()

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#020617"))
            setPadding(px(12), px(10), px(12), px(10))
        }

        val title = TextView(this).apply {
            text = "StrobeOpt v1.0.1 • ${Build.MODEL} (SDK ${Build.VERSION.SDK_INT})"
            setTextColor(Color.parseColor("#38bdf8"))
            textSize = 14f
            typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
            setPadding(0, 0, 0, px(8))
        }
        root.addView(title)

        // Role Switcher
        val roleRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setPadding(0, 0, 0, px(10))
        }
        btnRoleEmitter = makeButton("EMITTER (A33 Strobe)", "#0284c7", "#ffffff").apply {
            layoutParams = LinearLayout.LayoutParams(0, px(42), 1f).apply { marginEnd = px(6) }
            setOnClickListener { switchRole(AppRole.EMITTER) }
        }
        btnRoleReceiver = makeButton("RECEIVER (A7 Video)", "#1e293b", "#cbd5e1").apply {
            layoutParams = LinearLayout.LayoutParams(0, px(42), 1f)
            setOnClickListener { switchRole(AppRole.RECEIVER) }
        }
        roleRow.addView(btnRoleEmitter)
        roleRow.addView(btnRoleReceiver)
        root.addView(roleRow)

        val scroll = ScrollView(this).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f
            )
        }
        val body = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(body)
        root.addView(scroll)

        // ================= EMITTER PANEL =================
        emitterPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
        }

        tvEmitterStats = TextView(this).apply {
            text = "Ready for frequency sweep (A33 Emitter)"
            setTextColor(Color.parseColor("#e2e8f0"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(px(10), px(10), px(10), px(10))
            background = roundedBg("#0f172a")
        }
        emitterPanel.addView(tvEmitterStats, marginBottom(px(10)))

        tvStartHz = makeLabel("Start Freq: 5.0 Hz")
        emitterPanel.addView(tvStartHz)
        emitterPanel.addView(makeSeekBar(29, 4) { p ->
            startHz = (p + 1).toDouble()
            if (endHz < startHz) endHz = startHz
            tvStartHz.text = String.format(Locale.US, "Start Freq: %.1f Hz", startHz)
            tvEndHz.text = String.format(Locale.US, "End Freq: %.1f Hz", endHz)
        })

        tvEndHz = makeLabel("End Freq: 25.0 Hz")
        emitterPanel.addView(tvEndHz)
        emitterPanel.addView(makeSeekBar(29, 24) { p ->
            endHz = (p + 1).toDouble().coerceAtLeast(startHz)
            tvEndHz.text = String.format(Locale.US, "End Freq: %.1f Hz", endHz)
        })

        tvStepHz = makeLabel("Step Size: 1.0 Hz")
        emitterPanel.addView(tvStepHz)
        emitterPanel.addView(makeSeekBar(3, 1) { p ->
            stepHz = when (p) {
                0 -> 0.5
                1 -> 1.0
                2 -> 2.0
                else -> 5.0
            }
            tvStepHz.text = String.format(Locale.US, "Step Size: %.1f Hz", stepHz)
        })

        tvDwellMs = makeLabel("Dwell / Step: 1500 ms")
        emitterPanel.addView(tvDwellMs)
        emitterPanel.addView(makeSeekBar(9, 2) { p ->
            dwellMs = (p + 1) * 500L
            tvDwellMs.text = "Dwell / Step: $dwellMs ms"
        })

        tvDutyPct = makeLabel("Duty Cycle: 50%")
        emitterPanel.addView(tvDutyPct)
        emitterPanel.addView(makeSeekBar(60, 30) { p ->
            dutyPct = p + 20
            tvDutyPct.text = "Duty Cycle: $dutyPct%"
        })

        btnBackend = makeButton("Backend: CameraManager (Direct)", "#334155", "#f8fafc").apply {
            setOnClickListener {
                emitterBackend = if (emitterBackend == StrobeEmitterController.Backend.CAMERA_MANAGER_DIRECT) {
                    StrobeEmitterController.Backend.CAMERAX_SESSION
                } else {
                    StrobeEmitterController.Backend.CAMERA_MANAGER_DIRECT
                }
                text = if (emitterBackend == StrobeEmitterController.Backend.CAMERA_MANAGER_DIRECT) {
                    "Backend: CameraManager (Direct)"
                } else {
                    "Backend: CameraX (Session)"
                }
            }
        }
        emitterPanel.addView(btnBackend, marginBottom(px(8)))

        val emBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnStartSweep = makeButton("START SWEEP", "#10b981", "#020617").apply {
            layoutParams = LinearLayout.LayoutParams(0, px(48), 1f).apply { marginEnd = px(6) }
            setOnClickListener {
                if (!ensureCameraPermission()) return@setOnClickListener
                if (emitterRunning) {
                    emitter.stop()
                } else {
                    emitter.startSweep(emitterBackend, startHz, endHz, stepHz, dwellMs, dutyPct)
                }
            }
        }
        btnExportEmitter = makeButton("EXPORT JSON", "#f59e0b", "#020617").apply {
            layoutParams = LinearLayout.LayoutParams(0, px(48), 1f)
            setOnClickListener {
                exportAndShareJson("strobe_emitter_${System.currentTimeMillis()}.json", emitter.exportJson())
            }
        }
        emBtnRow.addView(btnStartSweep)
        emBtnRow.addView(btnExportEmitter)
        emitterPanel.addView(emBtnRow)

        // ================= RECEIVER PANEL =================
        receiverPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            visibility = View.GONE
        }

        tvReceiverCaps = TextView(this).apply {
            text = "Querying camera capabilities..."
            setTextColor(Color.parseColor("#94a3b8"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setPadding(px(8), px(6), px(8), px(6))
            background = roundedBg("#0f172a")
        }
        receiverPanel.addView(tvReceiverCaps, marginBottom(px(6)))

        tvReceiverStats = TextView(this).apply {
            text = "Ready to record & analyze flares (A7 Receiver)"
            setTextColor(Color.parseColor("#e2e8f0"))
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setPadding(px(10), px(8), px(10), px(8))
            background = roundedBg("#0f172a")
        }
        receiverPanel.addView(tvReceiverStats, marginBottom(px(8)))

        val previewBox = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
        }
        textureView = TextureView(this)
        val roiOverlay = RoiBoxView(this)
        previewBox.addView(textureView, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        previewBox.addView(roiOverlay, FrameLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT
        ))
        receiverPanel.addView(previewBox, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, px(200)
        ).apply { bottomMargin = px(8) })

        sparkView = LumaSparkView(this)
        receiverPanel.addView(sparkView, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, px(90)
        ).apply { bottomMargin = px(8) })

        val optRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        chkHighSpeed = CheckBox(this).apply {
            text = "Max FPS / High-Speed"
            isChecked = true
            setTextColor(Color.WHITE)
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        chkRecordMp4 = CheckBox(this).apply {
            text = "Record MP4 (uses 30 FPS std)"
            isChecked = false
            setTextColor(Color.parseColor("#fbbf24"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        optRow.addView(chkHighSpeed)
        optRow.addView(chkRecordMp4)
        receiverPanel.addView(optRow, marginBottom(px(8)))

        val recBtnRow = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        btnStartReceiver = makeButton("START RECEIVER", "#0284c7", "#ffffff").apply {
            layoutParams = LinearLayout.LayoutParams(0, px(48), 1f).apply { marginEnd = px(6) }
            setOnClickListener {
                if (!ensureCameraPermission()) return@setOnClickListener
                if (receiverRunning) {
                    receiver.stop()
                } else {
                    if (textureView.isAvailable) {
                        receiver.start(textureView, chkRecordMp4.isChecked, chkHighSpeed.isChecked)
                    } else {
                        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
                            override fun onSurfaceTextureAvailable(st: SurfaceTexture, w: Int, h: Int) {
                                receiver.start(textureView, chkRecordMp4.isChecked, chkHighSpeed.isChecked)
                            }
                            override fun onSurfaceTextureSizeChanged(st: SurfaceTexture, w: Int, h: Int) {}
                            override fun onSurfaceTextureDestroyed(st: SurfaceTexture) = true
                            override fun onSurfaceTextureUpdated(st: SurfaceTexture) {}
                        }
                    }
                }
            }
        }
        btnExportReceiver = makeButton("EXPORT JSON", "#f59e0b", "#020617").apply {
            layoutParams = LinearLayout.LayoutParams(0, px(48), 1f)
            setOnClickListener {
                exportAndShareJson("strobe_receiver_${System.currentTimeMillis()}.json", receiver.exportJson())
            }
        }
        recBtnRow.addView(btnStartReceiver)
        recBtnRow.addView(btnExportReceiver)
        receiverPanel.addView(recBtnRow)

        body.addView(emitterPanel)
        body.addView(receiverPanel)
        setContentView(root)

        if (ensureCameraPermission()) {
            refreshReceiverCapabilities()
        }
    }

    private fun switchRole(role: AppRole) {
        currentRole = role
        if (role == AppRole.EMITTER) {
            receiver.stop()
            emitterPanel.visibility = View.VISIBLE
            receiverPanel.visibility = View.GONE
            btnRoleEmitter.background = roundedBg("#0284c7")
            btnRoleEmitter.setTextColor(Color.WHITE)
            btnRoleReceiver.background = roundedBg("#1e293b")
            btnRoleReceiver.setTextColor(Color.parseColor("#cbd5e1"))
        } else {
            emitter.stop()
            emitterPanel.visibility = View.GONE
            receiverPanel.visibility = View.VISIBLE
            btnRoleReceiver.background = roundedBg("#0284c7")
            btnRoleReceiver.setTextColor(Color.WHITE)
            btnRoleEmitter.background = roundedBg("#1e293b")
            btnRoleEmitter.setTextColor(Color.parseColor("#cbd5e1"))
            refreshReceiverCapabilities()
        }
    }

    private fun refreshReceiverCapabilities() {
        try {
            val caps = receiver.queryCapabilities()
            tvReceiverCaps.text = "Cam ${caps.cameraId} • MaxStdFps: ${caps.bestStandardRange} • " +
                "HighSpeed(${caps.supportsHighSpeed}): ${caps.bestHighSpeedRange ?: "none"} ${caps.bestHighSpeedSize ?: ""}"
        } catch (e: Exception) {
            tvReceiverCaps.text = "Camera query error: ${e.message}"
        }
    }

    private fun ensureCameraPermission(): Boolean {
        return if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            true
        } else {
            camPermLauncher.launch(Manifest.permission.CAMERA)
            false
        }
    }

    private fun exportAndShareJson(filename: String, json: JSONObject) {
        val text = json.toString(2)
        try {
            if (Build.VERSION.SDK_INT >= 29) {
                val cv = ContentValues().apply {
                    put(MediaStore.Downloads.DISPLAY_NAME, filename)
                    put(MediaStore.Downloads.MIME_TYPE, "application/json")
                    put(MediaStore.Downloads.RELATIVE_PATH, Environment.DIRECTORY_DOWNLOADS + "/StrobeOpt")
                }
                val uri = contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, cv)
                if (uri != null) {
                    contentResolver.openOutputStream(uri)?.use { it.write(text.toByteArray()) }
                }
            }
            val dir = File(cacheDir, "exports").apply { mkdirs() }
            val file = File(dir, filename).apply { writeText(text) }
            val shareUri = FileProvider.getUriForFile(this, "${packageName}.fileprovider", file)
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "application/json"
                putExtra(Intent.EXTRA_STREAM, shareUri)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            Toast.makeText(this, "Saved $filename (${text.length} bytes)", Toast.LENGTH_SHORT).show()
            startActivity(Intent.createChooser(intent, "Export StrobeOpt JSON"))
        } catch (e: Exception) {
            Toast.makeText(this, "Export error: ${e.message}", Toast.LENGTH_LONG).show()
        }
    }

    private fun roundedBg(hex: String) = GradientDrawable().apply {
        setColor(Color.parseColor(hex))
        cornerRadius = 18f
    }

    private fun makeButton(label: String, bgHex: String, fgHex: String) = Button(this).apply {
        text = label
        isAllCaps = false
        textSize = 12f
        typeface = Typeface.create(Typeface.MONOSPACE, Typeface.BOLD)
        setTextColor(Color.parseColor(fgHex))
        background = roundedBg(bgHex)
    }

    private fun makeLabel(label: String) = TextView(this).apply {
        text = label
        setTextColor(Color.parseColor("#cbd5e1"))
        textSize = 12f
        typeface = Typeface.MONOSPACE
    }

    private fun makeSeekBar(maxVal: Int, initVal: Int, onChange: (Int) -> Unit) = SeekBar(this).apply {
        max = maxVal
        progress = initVal
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                onChange(p)
            }
            override fun onStartTrackingTouch(sb: SeekBar?) {}
            override fun onStopTrackingTouch(sb: SeekBar?) {}
        })
    }

    private fun marginBottom(pxVal: Int) = LinearLayout.LayoutParams(
        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT
    ).apply { bottomMargin = pxVal }

    override fun onPause() {
        super.onPause()
        emitter.stop()
        receiver.stop()
    }

    override fun onDestroy() {
        emitter.shutdown()
        receiver.shutdown()
        super.onDestroy()
    }

    private class RoiBoxView(ctx: Context) : View(ctx) {
        private val p = Paint().apply {
            color = Color.parseColor("#fbbf24")
            style = Paint.Style.STROKE
            strokeWidth = 3f
        }
        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val l = width * 0.375f
            val t = height * 0.375f
            val r = width * 0.625f
            val b = height * 0.625f
            canvas.drawRect(l, t, r, b, p)
        }
    }

    private class LumaSparkView(ctx: Context) : View(ctx) {
        private val maxPts = 180
        private val lumaRing = FloatArray(maxPts)
        private val onRing = BooleanArray(maxPts)
        private var head = 0
        private var count = 0
        @Volatile
        private var lastThresh = 128f

        private val bgPaint = Paint().apply { color = Color.parseColor("#0f172a") }
        private val linePaint = Paint().apply {
            color = Color.parseColor("#38bdf8")
            strokeWidth = 3f
            isAntiAlias = true
        }
        private val flashPaint = Paint().apply {
            color = Color.parseColor("#fbbf24")
            strokeWidth = 4f
            isAntiAlias = true
        }
        private val threshPaint = Paint().apply {
            color = Color.parseColor("#f43f5e")
            strokeWidth = 2f
        }

        fun pushSample(luma: Float, thresh: Float, isOn: Boolean) {
            synchronized(this) {
                lumaRing[head] = luma.coerceIn(0f, 255f)
                onRing[head] = isOn
                head = (head + 1) % maxPts
                if (count < maxPts) count++
                lastThresh = thresh.coerceIn(0f, 255f)
            }
            postInvalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            canvas.drawRect(0f, 0f, width.toFloat(), height.toFloat(), bgPaint)
            val ty = height - (lastThresh / 255f) * height
            canvas.drawLine(0f, ty, width.toFloat(), ty, threshPaint)

            synchronized(this) {
                if (count < 2) return
                val stepX = width.toFloat() / (maxPts - 1)
                val startIdx = (head - count + maxPts) % maxPts
                var prevX = 0f
                var prevY = height - (lumaRing[startIdx] / 255f) * height
                for (i in 1 until count) {
                    val idx = (startIdx + i) % maxPts
                    val x = i * stepX
                    val y = height - (lumaRing[idx] / 255f) * height
                    canvas.drawLine(prevX, prevY, x, y, if (onRing[idx]) flashPaint else linePaint)
                    prevX = x
                    prevY = y
                }
            }
        }
    }
}
