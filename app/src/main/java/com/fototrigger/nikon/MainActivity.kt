package com.fototrigger.nikon

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.drawable.GradientDrawable
import android.media.AudioManager
import android.media.ToneGenerator
import android.os.Bundle
import android.os.SystemClock
import android.util.Size
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.camera.core.AspectRatio
import androidx.camera.core.CameraSelector
import androidx.camera.core.ImageAnalysis
import androidx.camera.core.ImageProxy
import androidx.camera.core.Preview
import androidx.camera.lifecycle.ProcessCameraProvider
import androidx.camera.view.PreviewView
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import com.google.mlkit.vision.common.InputImage
import com.google.mlkit.vision.face.FaceDetection
import com.google.mlkit.vision.face.FaceDetectorOptions
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

class MainActivity : AppCompatActivity() {

    companion object {
        private const val PREFS = "nikon_trigger_prefs"
        private const val KEY_LEFT_X = "left_x"
        private const val KEY_RIGHT_X = "right_x"
        private const val KEY_TOP_Y = "top_y"
        private const val KEY_BOTTOM_Y = "bottom_y"
        private const val KEY_MULTI_BODY_MODE = "pose_mode"
        private const val KEY_FOCUS_FIRST = "focus_first"
        private const val KEY_TRIGGER_MODE = "trigger_mode"
        private const val KEY_REVERSE_LANDSCAPE = "reverse_landscape"
        private const val MAX_SUBJECTS = 5
        private const val ZONE_EXIT_MS = 300L
        private const val STALL_MS = 1500L
        private const val P2_TEST_MS = 1000L
        private const val P2_LONG_TEST_MS = 5000L
    }

    private lateinit var rootContainer: ViewGroup
    private lateinit var previewView: PreviewView
    private lateinit var overlayView: TripwireOverlayView
    private lateinit var hudCounters: LinearLayout
    private lateinit var btnToggleMenu: LinearLayout
    private lateinit var viewStatusDot: View
    private lateinit var menuPanel: ScrollView
    private lateinit var btnCloseMenu: Button
    private lateinit var tvTelemetry: TextView
    private lateinit var tvUsbStatus: TextView
    private lateinit var tvPeopleCount: TextView
    private lateinit var tvShotCount: TextView
    private lateinit var tvErrorCount: TextView
    private lateinit var btnArm: Button
    private lateinit var btnDetectMode: Button
    private lateinit var btnRotate: Button
    private lateinit var cbHalfPress: CheckBox
    private lateinit var cbBeep: CheckBox
    private lateinit var btnTestShot: Button
    private lateinit var btnPause: Button
    private lateinit var btnReset: Button
    private lateinit var btnDim: Button
    private lateinit var btnResetZone: Button
    private lateinit var btnBurstTest: Button
    private lateinit var btnReport: Button

    private lateinit var tvMenuLabel: TextView
    private lateinit var tvShotLabel: TextView
    private lateinit var tvModeHelp: TextView
    private lateinit var modeButtons: Map<TriggerMode, Button>

    private lateinit var usbLink: NikonUsbController
    private lateinit var p2Link: P2AudioController

    /** Null até a pessoa escolher por onde vai disparar. */
    private var mode: TriggerMode? = null
    private val link: TriggerLink?
        get() = when (mode) {
            TriggerMode.USB -> usbLink
            TriggerMode.P2 -> p2Link
            else -> null
        }

    private lateinit var multiPersonDetector: MultiPersonDetector
    private val boxSmoother = MultiBoxSmoother()
    private val analysisExecutor = Executors.newSingleThreadExecutor()
    private val analyzerBusy = AtomicBoolean(false)

    private var toneGenerator: ToneGenerator? = null

    private val faceDetector by lazy {
        val opts = FaceDetectorOptions.Builder()
            .setPerformanceMode(FaceDetectorOptions.PERFORMANCE_MODE_FAST)
            .setMinFaceSize(0.03f)
            .build()
        FaceDetection.getClient(opts)
    }

    private var menuExpanded = false
    private var cameraConnected = false
    private var armed = false
    private var paused = false
    private var dimmed = false
    private var reverseLandscape = false
    private var useMultiBodyMode = true

    private var lastFrameMs = 0L
    private var lastInsideMs = 0L
    private var lastDetectionMs = 0L
    private var peopleCount = 0
    private var shotCount = 0
    private var errorCount = 0
    private var lastHoldState = false

    private var consecutiveInside = 0
    private var stableInsideZone = false
    private var activeInsideCount = 0
    private var primaryTrackId = -1
    private var lastAspect = 16f / 9f
    private var smoothLoopRunning = false

    @Volatile private var fpsWindowStartMs = 0L
    @Volatile private var fpsWindowFrames = 0
    @Volatile private var currentFps = 0
    @Volatile private var lastInferenceMs = 0L
    @Volatile private var lastShadowBoost = false
    @Volatile private var lastModelTag = "LITE"
    @Volatile private var missingModelToastShown = false

    private val smoothRenderRunnable = object : Runnable {
        override fun run() {
            if (paused || isFinishing || isDestroyed) {
                smoothLoopRunning = false
                return
            }
            val now = SystemClock.elapsedRealtime()
            val predicted = boxSmoother.predict(now)
            if (predicted.isEmpty()) {
                overlayView.updateFrame(lastAspect, emptyList(), shaking = false)
                smoothLoopRunning = false
                return
            }
            overlayView.updateFrame(lastAspect, buildVisualBoxes(predicted), shaking = false)
            overlayView.postOnAnimation(this)
        }
    }

    /** Se o reconhecimento travar com o botão apertado, solta sozinho. */
    private val stallGuard = object : Runnable {
        override fun run() {
            if (!lastHoldState) return
            if (SystemClock.elapsedRealtime() - lastDetectionMs > STALL_MS) {
                syncShutterHold(false)
                resetTrackingState(clearOverlay = true)
            } else {
                overlayView.postDelayed(this, 300L)
            }
        }
    }

    private val cameraPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCamera()
        else Toast.makeText(this, "Permissão de câmera necessária", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_main)

        multiPersonDetector = MultiPersonDetector(applicationContext)

        bindViews()
        applyWindowInsets()
        styleChrome()
        restorePrefs()
        applyLandscapeOrientation()

        usbLink = NikonUsbController(
            context = this,
            onState = { connected, status -> showLinkState(TriggerMode.USB, connected, status) },
            onPhotos = ::countShots,
            onError = { message ->
                if (mode == TriggerMode.USB) {
                    errorCount++
                    tvErrorCount.text = errorCount.toString()
                    disarm()
                    toast(message)
                }
            }
        )
        p2Link = P2AudioController(
            context = this,
            onState = { connected, status -> showLinkState(TriggerMode.P2, connected, status) },
            onPress = { countShots(1) }
        )
        toneGenerator = try { ToneGenerator(AudioManager.STREAM_MUSIC, 50) } catch (_: Exception) { null }

        setupListeners()
        setMenuExpanded(false, animate = false)
        updateStatusDot()
        muteTouchSounds(rootContainer)
        selectMode(TriggerMode.fromSaved(getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY_TRIGGER_MODE, null)))
        if (mode == null) askMode()
        if (Runtime.getRuntime().availableProcessors() < 6) {
            toast("Celular com menos de 6 núcleos: o reconhecimento pode ficar lento")
        }
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED) {
            startCamera()
        } else {
            cameraPermLauncher.launch(Manifest.permission.CAMERA)
        }
    }

    override fun onResume() {
        super.onResume()
        link?.connect()
        startSmoothLoopIfNeeded()
    }

    override fun onPause() {
        super.onPause()
        stopSmoothLoop()
        syncShutterHold(false)
        // Fora do app, outro som não pode sair no volume máximo pela caixinha.
        if (mode == TriggerMode.P2) p2Link.disconnect()
    }

    private fun startSmoothLoopIfNeeded() {
        if (!smoothLoopRunning && !paused && boxSmoother.hasTracks()) {
            smoothLoopRunning = true
            overlayView.postOnAnimation(smoothRenderRunnable)
        }
    }

    private fun stopSmoothLoop() {
        smoothLoopRunning = false
        overlayView.removeCallbacks(smoothRenderRunnable)
    }

    private fun resetTrackingState(clearOverlay: Boolean) {
        stopSmoothLoop()
        boxSmoother.clear()
        consecutiveInside = 0
        stableInsideZone = false
        activeInsideCount = 0
        primaryTrackId = -1
        if (clearOverlay) {
            overlayView.updateFrame(0f, emptyList(), shaking = false)
        }
    }

    private fun applyLandscapeOrientation() {
        requestedOrientation = if (reverseLandscape) {
            ActivityInfo.SCREEN_ORIENTATION_REVERSE_LANDSCAPE
        } else {
            ActivityInfo.SCREEN_ORIENTATION_LANDSCAPE
        }
    }

    private fun bindViews() {
        rootContainer = findViewById(R.id.rootContainer)
        previewView = findViewById(R.id.previewView)
        overlayView = findViewById(R.id.overlayView)
        hudCounters = findViewById(R.id.hudCounters)
        btnToggleMenu = findViewById(R.id.btnToggleMenu)
        viewStatusDot = findViewById(R.id.viewStatusDot)
        menuPanel = findViewById(R.id.menuPanel)
        btnCloseMenu = findViewById(R.id.btnCloseMenu)
        tvTelemetry = findViewById(R.id.tvTelemetry)
        tvUsbStatus = findViewById(R.id.tvUsbStatus)
        tvPeopleCount = findViewById(R.id.tvPeopleCount)
        tvShotCount = findViewById(R.id.tvShotCount)
        tvErrorCount = findViewById(R.id.tvErrorCount)
        btnArm = findViewById(R.id.btnArm)
        btnDetectMode = findViewById(R.id.btnDetectMode)
        btnRotate = findViewById(R.id.btnRotate)
        cbHalfPress = findViewById(R.id.cbHalfPress)
        cbBeep = findViewById(R.id.cbBeep)
        btnTestShot = findViewById(R.id.btnTestShot)
        btnPause = findViewById(R.id.btnPause)
        btnReset = findViewById(R.id.btnReset)
        btnDim = findViewById(R.id.btnDim)
        btnResetZone = findViewById(R.id.btnResetZone)
        btnBurstTest = findViewById(R.id.btnBurstTest)
        btnReport = findViewById(R.id.btnReport)
        tvMenuLabel = findViewById(R.id.tvMenuLabel)
        tvShotLabel = findViewById(R.id.tvShotLabel)
        tvModeHelp = findViewById(R.id.tvModeHelp)
        modeButtons = mapOf(
            TriggerMode.USB to findViewById(R.id.btnModeUsb),
            TriggerMode.P2 to findViewById(R.id.btnModeP2),
            TriggerMode.WIFI to findViewById(R.id.btnModeWifi)
        )
    }

    private fun applyWindowInsets() {
        val pad = (4 * resources.displayMetrics.density).toInt()
        ViewCompat.setOnApplyWindowInsetsListener(rootContainer) { v, insets ->
            val bars = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            v.setPadding(bars.left + pad, bars.top + pad, bars.right + pad, bars.bottom + pad)
            insets
        }
    }

    private fun styleChrome() {
        val d = resources.displayMetrics.density
        hudCounters.background = GradientDrawable().apply {
            cornerRadius = 14f * d
            setColor(0xBC0F172A.toInt())
            setStroke((1f * d).toInt(), 0x55475569)
        }
        btnToggleMenu.background = GradientDrawable().apply {
            cornerRadius = 20f * d
            setColor(0xD60F172A.toInt())
            setStroke((1f * d).toInt(), 0x8064748B.toInt())
        }
    }

    private fun updateStatusDot() {
        val color = when {
            armed && cameraConnected -> 0xFFF97316.toInt()
            cameraConnected -> 0xFF22C55E.toInt()
            else -> 0xFF94A3B8.toInt()
        }
        viewStatusDot.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(color)
        }
    }

    private fun restorePrefs() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        overlayView.setZone(
            prefs.getFloat(KEY_LEFT_X, 0.28f),
            prefs.getFloat(KEY_RIGHT_X, 0.72f),
            prefs.getFloat(KEY_TOP_Y, 0.08f),
            prefs.getFloat(KEY_BOTTOM_Y, 0.92f)
        )
        overlayView.onZoneChangeFinished = { lx, rx, ty, by ->
            prefs.edit().putFloat(KEY_LEFT_X, lx).putFloat(KEY_RIGHT_X, rx)
                .putFloat(KEY_TOP_Y, ty).putFloat(KEY_BOTTOM_Y, by).apply()
        }
        useMultiBodyMode = prefs.getBoolean(KEY_MULTI_BODY_MODE, true)
        btnDetectMode.text = if (useMultiBodyMode) "Det: 5 Corpos" else "Det: Rosto"
        reverseLandscape = prefs.getBoolean(KEY_REVERSE_LANDSCAPE, false)
    }

    private fun buildTelemetryLabel(): String {
        val mode = if (armed) "REAL" else "SIM"
        val boost = if (lastShadowBoost) " • LUZ+" else ""
        return "$mode • $lastModelTag • ${currentFps} fps • ${lastInferenceMs} ms$boost"
    }

    private fun setMenuExpanded(expand: Boolean, animate: Boolean = true) {
        menuExpanded = expand
        menuPanel.animate().cancel()
        if (!animate) {
            menuPanel.visibility = if (expand) View.VISIBLE else View.GONE
            btnToggleMenu.visibility = if (expand) View.GONE else View.VISIBLE
            return
        }
        if (expand) {
            tvTelemetry.text = buildTelemetryLabel()
            btnToggleMenu.visibility = View.GONE
            menuPanel.visibility = View.VISIBLE
            menuPanel.post {
                val w = menuPanel.width.takeIf { it > 0 }?.toFloat() ?: 340f
                menuPanel.translationX = w
                menuPanel.alpha = 0f
                menuPanel.animate().translationX(0f).alpha(1f).setDuration(180L).start()
            }
        } else {
            val w = menuPanel.width.takeIf { it > 0 }?.toFloat() ?: 340f
            menuPanel.animate().translationX(w).alpha(0f).setDuration(160L).withEndAction {
                menuPanel.visibility = View.GONE
                btnToggleMenu.visibility = View.VISIBLE
            }.start()
        }
    }

    private fun setupListeners() {
        val prefs = getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        btnToggleMenu.setOnClickListener { setMenuExpanded(true) }
        btnCloseMenu.setOnClickListener { setMenuExpanded(false) }

        modeButtons.forEach { (choice, button) ->
            button.setOnClickListener {
                if (choice.available) selectMode(choice)
                else toast("${choice.shortName}: ainda não está pronto. Use o cabo USB ou o cabo P2")
            }
        }

        tvUsbStatus.setOnClickListener {
            val current = link
            when {
                current == null -> askMode()
                current.isConnected() -> {
                    syncShutterHold(false)
                    current.disconnect()
                }
                else -> current.connect(manual = true)
            }
        }

        cbHalfPress.setOnCheckedChangeListener { _, checked ->
            usbLink.focusFirst = checked
            prefs.edit().putBoolean(KEY_FOCUS_FIRST, checked).apply()
        }
        cbHalfPress.isChecked = prefs.getBoolean(KEY_FOCUS_FIRST, false)

        btnBurstTest.setOnClickListener {
            if (link?.isConnected() != true) {
                toast(connectFirstMessage())
                return@setOnClickListener
            }
            if (mode == TriggerMode.P2) {
                testP2(P2_LONG_TEST_MS)
                return@setOnClickListener
            }
            setTestsEnabled(false)
            btnBurstTest.text = "TESTANDO..."
            usbLink.burstTest { r ->
                setTestsEnabled(true)
                btnBurstTest.text = "TESTE DE RAJADA"
                if (r != null) toast(r.message)
            }
        }

        btnReport.setOnClickListener {
            val text = usbLink.report(
                "Disparo escolhido: ${mode?.shortName ?: "nenhum"}\nSaída P2: ${p2Link.describe()}\n" +
                    "Reconhecimento: ${buildTelemetryLabel()}"
            )
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            startActivity(Intent.createChooser(send, "Enviar relatório"))
        }

        btnArm.setOnClickListener {
            val current = link
            if (current == null) {
                askMode()
                return@setOnClickListener
            }
            if (!armed && !current.isConnected()) {
                current.connect(manual = true)
                if (!current.isConnected()) toast(connectFirstMessage())
                return@setOnClickListener
            }
            armed = !armed
            if (!armed) syncShutterHold(false)
            updateArmButton()
            updateStatusDot()
        }

        btnDetectMode.setOnClickListener {
            useMultiBodyMode = !useMultiBodyMode
            btnDetectMode.text = if (useMultiBodyMode) "Det: 5 Corpos" else "Det: Rosto"
            prefs.edit().putBoolean(KEY_MULTI_BODY_MODE, useMultiBodyMode).apply()
            syncShutterHold(false)
            resetTrackingState(clearOverlay = true)
        }

        btnRotate.setOnClickListener {
            reverseLandscape = !reverseLandscape
            prefs.edit().putBoolean(KEY_REVERSE_LANDSCAPE, reverseLandscape).apply()
            applyLandscapeOrientation()
        }

        btnTestShot.setOnClickListener {
            if (mode == TriggerMode.P2) {
                if (p2Link.isConnected()) testP2(P2_TEST_MS) else toast(connectFirstMessage())
            } else if (usbLink.isConnected()) {
                setTestsEnabled(false)
                usbLink.testShot { r ->
                    setTestsEnabled(true)
                    if (r == null) return@testShot
                    toast(r.message)
                    if (r.fired) {
                        shotCount++
                        tvShotCount.text = shotCount.toString()
                        overlayView.triggerFlash()
                        beep()
                    }
                }
            } else {
                shotCount++
                tvShotCount.text = shotCount.toString()
                overlayView.triggerFlash()
            }
        }
        btnPause.setOnClickListener {
            paused = !paused
            btnPause.text = if (paused) "RETOMAR" else "PAUSAR"
            if (paused) {
                syncShutterHold(false)
                resetTrackingState(clearOverlay = true)
            }
        }

        btnReset.setOnClickListener {
            syncShutterHold(false)
            resetTrackingState(clearOverlay = true)
            peopleCount = 0
            shotCount = 0
            errorCount = 0
            tvPeopleCount.text = "0"
            tvShotCount.text = "0"
            tvErrorCount.text = "0"
        }

        btnDim.setOnClickListener {
            dimmed = !dimmed
            val lp = window.attributes
            lp.screenBrightness = if (dimmed) 0.08f else WindowManager.LayoutParams.BRIGHTNESS_OVERRIDE_NONE
            window.attributes = lp
            btnDim.text = if (dimmed) "TELA NORMAL" else "TELA BAIXA"
        }

        btnResetZone.setOnClickListener { overlayView.resetZone() }
    }

    private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

    /** No P2 o bipe sairia pelo cabo e apertaria o botão da câmera. */
    private fun beep() {
        if (mode != TriggerMode.P2 && cbBeep.isChecked) toneGenerator?.startTone(ToneGenerator.TONE_PROP_BEEP, 40)
    }

    /** Os testes usam a câmera; armar no meio deles misturaria os disparos. */
    private fun setTestsEnabled(enabled: Boolean) {
        if (!enabled) disarm()
        btnTestShot.isEnabled = enabled
        btnBurstTest.isEnabled = enabled
        btnArm.isEnabled = enabled
        modeButtons.values.forEach { it.isEnabled = enabled }
    }

    private fun countShots(n: Int) {
        shotCount += n
        tvShotCount.text = shotCount.toString()
        overlayView.triggerFlash()
    }

    /** Só o caminho escolhido mexe na tela. */
    private fun showLinkState(from: TriggerMode, connected: Boolean, status: String) {
        if (from != mode) return
        cameraConnected = connected
        tvUsbStatus.text = status
        tvUsbStatus.setBackgroundColor(if (connected) 0xFF15803D.toInt() else 0xFF334155.toInt())
        if (!connected) disarm()
        updateStatusDot()
    }

    private fun connectFirstMessage() =
        if (mode == TriggerMode.P2) "Ligue o cabo da caixinha no P2 do celular"
        else "Conecte a Nikon pelo cabo USB"

    private fun askMode() {
        val choices = TriggerMode.entries
        AlertDialog.Builder(this)
            .setTitle("Por onde vai disparar a câmera?")
            .setItems(choices.map { "${it.title}\n${it.explanation}\n" }.toTypedArray()) { _, i ->
                if (choices[i].available) selectMode(choices[i])
                else {
                    toast("${choices[i].shortName}: ainda não está pronto")
                    askMode()
                }
            }
            .show()
    }

    /** Troca o caminho do disparo: solta o botão, desarma, desliga o antigo e liga o novo. */
    private fun selectMode(choice: TriggerMode?) {
        if (choice != mode) {
            disarm()
            val old = link
            mode = choice
            old?.disconnect()
            cameraConnected = false
            getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY_TRIGGER_MODE, choice?.name).apply()
        }
        modeButtons.forEach { (m, button) ->
            button.text = if (m == choice) "✓ ${m.title}" else m.title
            button.setBackgroundColor(if (m == choice) 0xFF16A34A.toInt() else 0xFF1E293B.toInt())
            button.alpha = if (m.available) 1f else 0.55f
        }
        val p2 = choice == TriggerMode.P2
        tvModeHelp.text = choice?.explanation ?: "Escolha por onde o celular vai disparar a câmera."
        tvMenuLabel.text = if (choice == null) "Menu" else "Menu • ${choice.shortName}"
        tvShotLabel.text = if (p2) "Acionamentos" else "Disparos"
        cbHalfPress.visibility = if (p2) View.GONE else View.VISIBLE
        cbBeep.visibility = if (p2) View.GONE else View.VISIBLE
        btnTestShot.text = if (p2) "TESTAR 1 SEG" else "TESTAR"
        btnBurstTest.text = if (p2) "SEGURAR POR 5 SEGUNDOS" else "TESTE DE RAJADA"
        updateArmButton()
        updateStatusDot()
        if (choice == null) tvUsbStatus.text = "Toque aqui para escolher" else link?.connect()
        if (choice == TriggerMode.USB && !packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)) {
            tvUsbStatus.text = "Este celular não aceita câmera por USB (OTG). Use o cabo P2"
        }
    }

    /** Aperta por um tempo fixo: a luz da caixinha deve ficar acesa e a câmera disparar. */
    private fun testP2(durationMs: Long) {
        setTestsEnabled(false)
        p2Link.press()
        overlayView.postDelayed({
            p2Link.release()
            setTestsEnabled(true)
        }, durationMs)
    }

    /** O clique dos botões também sairia pelo P2. */
    private fun muteTouchSounds(view: View) {
        view.isSoundEffectsEnabled = false
        if (view is ViewGroup) for (i in 0 until view.childCount) muteTouchSounds(view.getChildAt(i))
    }

    private fun disarm() {
        syncShutterHold(false)
        if (!armed) return
        armed = false
        updateArmButton()
        updateStatusDot()
    }
    private fun updateArmButton() {
        if (armed) {
            btnArm.text = "ARMADO (${mode?.shortName})"
            btnArm.setBackgroundColor(0xFFEA580C.toInt())
        } else {
            btnArm.text = "MODO: SIMULAÇÃO"
            btnArm.setBackgroundColor(0xFF2563EB.toInt())
        }
    }

    private fun startCamera() {
        val future = ProcessCameraProvider.getInstance(this)
        future.addListener({
            val provider = future.get()
            // Mesmo recorte do reconhecimento (4:3) e imagem inteira na tela: as caixas caem em cima das pessoas.
            previewView.scaleType = PreviewView.ScaleType.FIT_CENTER
            @Suppress("DEPRECATION")
            val preview = Preview.Builder().setTargetAspectRatio(AspectRatio.RATIO_4_3).build()
                .also { it.setSurfaceProvider(previewView.surfaceProvider) }
            @Suppress("DEPRECATION")
            val analysis = ImageAnalysis.Builder()
                .setTargetResolution(Size(640, 480))
                .setOutputImageFormat(ImageAnalysis.OUTPUT_IMAGE_FORMAT_RGBA_8888)
                .setBackpressureStrategy(ImageAnalysis.STRATEGY_KEEP_ONLY_LATEST)
                .build()
                .also { it.setAnalyzer(analysisExecutor) { proxy -> analyzeFrame(proxy) } }
            provider.unbindAll()
            provider.bindToLifecycle(this, CameraSelector.DEFAULT_BACK_CAMERA, preview, analysis)
        }, ContextCompat.getMainExecutor(this))
    }

    private fun updateFpsTelemetry() {
        val now = SystemClock.elapsedRealtime()
        if (fpsWindowStartMs == 0L) fpsWindowStartMs = now
        fpsWindowFrames++
        val elapsed = now - fpsWindowStartMs
        if (elapsed >= 1000L) {
            currentFps = ((fpsWindowFrames * 1000L) / elapsed).toInt()
            fpsWindowFrames = 0
            fpsWindowStartMs = now
        }
    }

    private fun analyzeFrame(proxy: ImageProxy) {
        val now = SystemClock.elapsedRealtime()
        if (paused || (now - lastFrameMs) < 20L || !analyzerBusy.compareAndSet(false, true)) {
            proxy.close()
            return
        }
        lastFrameMs = now

        if (useMultiBodyMode) {
            try {
                val out = multiPersonDetector.detect(proxy)
                lastInferenceMs = out.inferenceMs
                lastShadowBoost = out.shadowBoosted
                lastModelTag = out.modelTag
                if (out.error != null) {
                    val err = out.error
                    if (!missingModelToastShown) {
                        missingModelToastShown = true
                        runOnUiThread {
                            Toast.makeText(this, err, Toast.LENGTH_LONG).show()
                        }
                    }
                    runOnUiThread {
                        if (menuExpanded) tvTelemetry.text = err
                    }
                } else {
                    missingModelToastShown = false
                    updateFpsTelemetry()
                    handleDetections(out.boxes, out.aspect)
                }
            } finally {
                analyzerBusy.set(false)
                proxy.close()
            }
        } else {
            val prepared = multiPersonDetector.prepareUprightBitmap(proxy)
            if (prepared == null) {
                analyzerBusy.set(false)
                proxy.close()
                return
            }
            val bmp = prepared.bitmap
            val frameW = bmp.width.toFloat()
            val frameH = bmp.height.toFloat()
            val aspect = if (frameH > 0f) frameW / frameH else 16f / 9f
            val startMs = SystemClock.elapsedRealtime()
            val inputImage = InputImage.fromBitmap(bmp, 0)

            faceDetector.process(inputImage)
                .addOnSuccessListener { faces ->
                    lastInferenceMs = SystemClock.elapsedRealtime() - startMs
                    lastShadowBoost = prepared.shadowBoosted
                    lastModelTag = "ROSTO"
                    updateFpsTelemetry()
                    val boxes = faces.mapNotNull { f ->
                        val b = f.boundingBox
                        val w = b.width().toFloat() / frameW
                        val h = b.height().toFloat() / frameH
                        if (h < 0.03f || w < 0.025f) null
                        else {
                            val left = (b.left.toFloat() / frameW).coerceIn(0f, 1f)
                            val top = (b.top.toFloat() / frameH).coerceIn(0f, 1f)
                            val right = (b.right.toFloat() / frameW).coerceIn(0f, 1f)
                            val bottom = (b.bottom.toFloat() / frameH).coerceIn(0f, 1f)
                            NormalizedBox(
                                left = left,
                                top = top,
                                right = right,
                                bottom = bottom,
                                anchorX = (left + right) * 0.5f,
                                anchorY = (top + bottom) * 0.5f
                            )
                        }
                    }
                    handleDetections(boxes, aspect)
                }
                .addOnCompleteListener {
                    analyzerBusy.set(false)
                    proxy.close()
                }
        }
    }

    private fun pickSubjects(people: List<MultiBoxSmoother.PredictedBox>): SubjectPicker.Pick =
        SubjectPicker.pick(people, overlayView.leftLineX, overlayView.rightLineX, primaryTrackId)

    /** Verde: o assunto. Laranja: outras pessoas da frente. Cinza: fundo, não dispara. */
    private fun buildVisualBoxes(items: List<MultiBoxSmoother.PredictedBox>): List<VisualBox> {
        val pick = pickSubjects(items)
        val front = pick.subjects.take(MAX_SUBJECTS).map { item ->
            val state = if (stableInsideZone && item.trackId == primaryTrackId) {
                TrackVisualState.TRIGGERED
            } else {
                TrackVisualState.TRACKED
            }
            VisualBox(item.box, state)
        }
        return pick.background.take(MAX_SUBJECTS).map { VisualBox(it.box, TrackVisualState.PENDING) } + front
    }

    private fun handleDetections(rawBoxes: List<NormalizedBox>, aspect: Float) {
        runOnUiThread {
            if (paused || isFinishing || isDestroyed) return@runOnUiThread

            val nowMs = SystemClock.elapsedRealtime()
            lastAspect = aspect
            val tracked = boxSmoother.update(rawBoxes, nowMs)

            val confirmedRanked = pickSubjects(tracked.filter { it.isFresh }).subjects.take(MAX_SUBJECTS)

            val insideBoxes = confirmedRanked.filter { item ->
                item.box.anchorX in overlayView.leftLineX..overlayView.rightLineX &&
                        item.box.anchorY in overlayView.topLineY..overlayView.bottomLineY
            }

            val insideNow = insideBoxes.isNotEmpty()
            lastDetectionMs = nowMs
            if (insideNow) {
                consecutiveInside++
                lastInsideMs = nowMs
            } else {
                consecutiveInside = 0
            }
            val minFramesToTrigger = if (currentFps >= 5) 2 else 1

            if (!stableInsideZone && consecutiveInside >= minFramesToTrigger) {
                stableInsideZone = true
                peopleCount += insideBoxes.size.coerceAtMost(MAX_SUBJECTS)
                activeInsideCount = insideBoxes.size
            } else if (stableInsideZone && insideNow) {
                if (insideBoxes.size > activeInsideCount) {
                    peopleCount += (insideBoxes.size - activeInsideCount)
                }
                activeInsideCount = insideBoxes.size
            } else if (stableInsideZone && nowMs - lastInsideMs >= ZONE_EXIT_MS) {
                stableInsideZone = false
                activeInsideCount = 0
            }

            primaryTrackId = if (stableInsideZone) insideBoxes.firstOrNull()?.trackId ?: -1 else -1

            overlayView.updateFrame(lastAspect, buildVisualBoxes(tracked), shaking = false)
            startSmoothLoopIfNeeded()

            tvPeopleCount.text = peopleCount.toString()
            if (menuExpanded) tvTelemetry.text = buildTelemetryLabel()
            syncShutterHold(stableInsideZone)
        }
    }

    /** Única ligação com a câmera: apertar ou soltar o botão. */
    private fun syncShutterHold(shouldHold: Boolean) {
        val hold = shouldHold && !paused && armed && cameraConnected
        if (hold == lastHoldState) return
        lastHoldState = hold
        if (hold) {
            link?.press()
            beep()
            overlayView.removeCallbacks(stallGuard)
            overlayView.postDelayed(stallGuard, 300L)
        } else {
            link?.release()
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        if (mode == TriggerMode.USB) usbLink.connect()
    }
    override fun onDestroy() {
        super.onDestroy()
        stopSmoothLoop()
        syncShutterHold(false)
        usbLink.shutdown()
        p2Link.shutdown()
        analysisExecutor.execute { multiPersonDetector.close() }
        analysisExecutor.shutdown()
        try { faceDetector.close() } catch (_: Exception) {}
        toneGenerator?.release()
    }
}