package com.fototrigger.nikon

import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.content.IntentCompat
import java.util.concurrent.Executors
import java.util.concurrent.atomic.AtomicBoolean

/**
 * Lado do app: conectar, [press] e [release]. Todos os retornos chegam na thread da tela.
 */
class NikonUsbController(
    private val context: Context,
    private val onState: (connected: Boolean, status: String) -> Unit,
    private val onPhotos: (Int) -> Unit,
    private val onError: (String) -> Unit
) : TriggerLink {
    companion object {
        const val NIKON_VENDOR = 0x04B0
        private const val ACTION_PERMISSION = "com.fototrigger.nikon.USB_PERMISSION"
        private const val PREFS = "nikon_camera_prefs"
        private const val MAX_LOG = 400
    }

    private val usb = context.getSystemService(Context.USB_SERVICE) as UsbManager
    private val main = Handler(Looper.getMainLooper())
    private val worker = Executors.newSingleThreadExecutor()
    private val held = AtomicBoolean(false)
    private val connecting = AtomicBoolean(false)
    private val logLines = ArrayDeque<String>()

    @Volatile var focusFirst = false
    @Volatile private var connected = false

    /** Falso quando a pessoa escolheu outro caminho: o USB fica quieto. */
    @Volatile private var active = false
    @Volatile private var deviceName: String? = null
    private var camera: NikonCamera? = null   // só na thread worker
    private var askedFor: String? = null

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) {
            val dev = IntentCompat.getParcelableExtra(intent, UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
            when (intent.action) {
                ACTION_PERMISSION -> {
                    if (!active) return
                    val target = dev ?: findNikon() ?: return
                    if (usb.hasPermission(target)) open(target)
                    else onState(false, "USB: permissão negada. Toque para tentar")
                }
                UsbManager.ACTION_USB_DEVICE_ATTACHED -> if (active) connect()
                UsbManager.ACTION_USB_DEVICE_DETACHED -> {
                    askedFor = null
                    if (dev == null || dev.deviceName == deviceName) lost("USB desconectado")
                }
            }
        }
    }

    init {
        val filter = IntentFilter(ACTION_PERMISSION).apply {
            addAction(UsbManager.ACTION_USB_DEVICE_ATTACHED)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(context, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
    }

    override fun isConnected() = connected

    /** Procura a Nikon e pede permissão se preciso. [manual]: a pessoa tocou no botão. */
    override fun connect(manual: Boolean) {
        active = true
        if (connected) return
        val dev = findNikon()
        if (dev == null) {
            val status = when {
                usb.deviceList.isEmpty() -> "USB: o celular não vê nada no cabo. Ligue a câmera e o OTG do celular"
                else -> "USB: o aparelho no cabo não é uma Nikon"
            }
            if (manual) note("$status ${describeUsb()}")
            onState(false, status)
            return
        }
        if (usb.hasPermission(dev)) {
            open(dev)
        } else if (manual || askedFor != dev.deviceName) {
            askedFor = dev.deviceName
            onState(false, "USB: autorize o acesso à câmera")
            val flags = if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                context, 0, Intent(ACTION_PERMISSION).setPackage(context.packageName), flags
            )
            usb.requestPermission(dev, pi)
        }
    }

    /** Aperta o botão da câmera. */
    override fun press() {
        if (!connected || held.getAndSet(true)) return
        worker.execute {
            val cam = camera ?: return@execute
            guarded { cam.hold({ held.get() }, { focusFirst }, { n -> main.post { onPhotos(n) } }) }
        }
    }

    /** Solta o botão da câmera. */
    override fun release() {
        held.set(false)
    }

    fun testShot(done: (NikonCamera.ShotResult?) -> Unit) = background(done) { it.testShot(focusFirst) }

    fun burstTest(done: (NikonCamera.BurstResult?) -> Unit) = background(done) { cam ->
        cam.burstTest(focusFirst)
    }

    override fun disconnect() {
        active = false
        release()
        connected = false
        worker.execute {
            closeCamera()
            postState(false, "USB: desligado. Toque para ligar")
        }
    }

    override fun shutdown() {
        active = false
        release()
        connected = false
        try { context.unregisterReceiver(receiver) } catch (_: IllegalArgumentException) {}
        worker.execute { closeCamera() }
        worker.shutdown()
    }

    /** Texto para a pessoa enviar. Sem fotos e sem número de série. */
    fun report(extra: String): String {
        val lines = synchronized(logLines) { logLines.joinToString("\n") }
        return buildString {
            appendLine("Relatório SHEREX Nikon")
            appendLine("Celular: ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")
            appendLine("Núcleos: ${Runtime.getRuntime().availableProcessors()}")
            appendLine("Aceita USB (OTG): ${context.packageManager.hasSystemFeature(PackageManager.FEATURE_USB_HOST)}")
            appendLine("No cabo agora: ${describeUsb()}")
            appendLine(extra)
            appendLine("---")
            append(lines)
        }
    }

    // ---- interno ----

    /** O que o celular enxerga no cabo: fabricante, produto e tipo de conexão. */
    private fun describeUsb(): String =
        usb.deviceList.values.joinToString("; ") { d ->
            val types = (0 until d.interfaceCount).joinToString(",") { i ->
                when (val c = d.getInterface(i).interfaceClass) {
                    UsbConstants.USB_CLASS_STILL_IMAGE -> "PTP"
                    UsbConstants.USB_CLASS_MASS_STORAGE -> "disco"
                    else -> "tipo $c"
                }
            }
            "%04X:%04X (%s) autorizado=%s".format(d.vendorId, d.productId, types, usb.hasPermission(d))
        }.ifEmpty { "nada" }

    private fun findNikon(): UsbDevice? = usb.deviceList.values.firstOrNull { it.vendorId == NIKON_VENDOR }

    private fun open(dev: UsbDevice) {
        if (connected || !connecting.compareAndSet(false, true)) return
        onState(false, "USB: conectando...")
        worker.execute {
            var link: UsbPtpTransport? = null
            try {
                closeCamera()
                note("USB produto 0x%04X".format(dev.productId))
                link = UsbPtpTransport.open(usb, dev)
                var key: String? = null
                var tested: NikonCamera? = null
                val cam = NikonCamera(link, SystemClock::elapsedRealtime, SystemClock::sleep, ::note) { stops, control ->
                    key?.let { prefs().edit().putBoolean(it, stops).putString(it + "_texto", tested?.stopProofText)
                        .putBoolean(it + "_controle", control).apply() }
                }
                cam.connect()
                tested = cam
                key = modelKey(cam)
                if (!active) {   // trocou de caminho enquanto conectava
                    cam.close()
                    return@execute
                }
                if (prefs().contains(key)) {
                    val stops = prefs().getBoolean(key, false)
                    cam.stopProofText = prefs().getString(key + "_texto", "").orEmpty()
                    cam.recallStopProof(stops, prefs().getBoolean(key + "_controle", false))
                    note("Teste de parada já feito: ${if (stops) "para" else "não para"} ao soltar; ${cam.stopProofText}")
                }
                camera = cam
                deviceName = dev.deviceName
                connected = true
                val model = cam.info?.model.orEmpty()
                val hint = when {
                    cam.continuousDrive == false -> " • ponha em disparo contínuo"
                    !cam.isListedModel -> " • modelo não testado"
                    else -> " • cartão"
                }
                postState(true, "USB OK: $model$hint")
            } catch (e: Exception) {
                link?.close()
                note("Falha ao conectar: ${e.message}")
                postState(false, "USB: ${e.message}")
                main.post { onError(e.message ?: "Falha USB") }
            } finally {
                connecting.set(false)
            }
        }
    }

    private fun <T> background(done: (T?) -> Unit, work: (NikonCamera) -> T) {
        if (!connected) {
            done(null)
            return
        }
        worker.execute {
            var result: T? = null
            camera?.let { cam -> guarded { result = work(cam) } }
            main.post { done(result) }
        }
    }

    /** Problema no cartão desarma mas mantém a conexão; falha de USB derruba a conexão. */
    private fun guarded(work: () -> Unit) {
        try {
            work()
        } catch (e: CameraFatal) {
            held.set(false)
            note("Parou: ${e.message}")
            main.post { onError(e.message ?: "Erro na câmera") }
        } catch (e: Exception) {
            note("Falha USB: ${e.message}. No cabo: ${describeUsb()}")
            lost("USB desconectado: ${e.message}")
        }
    }

    private fun lost(status: String) {
        held.set(false)
        if (!connected) return
        connected = false
        note(status)
        postState(false, status)
        if (!worker.isShutdown) worker.execute { closeCamera() }
    }

    private fun closeCamera() {
        camera?.close()
        camera = null
        deviceName = null
    }

    private fun prefs() = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
    private fun modelKey(cam: NikonCamera) = "stops3_" + cam.info?.model.orEmpty() + "_" + cam.info?.firmware.orEmpty()

    private fun note(text: String) = synchronized(logLines) {
        logLines.addLast("${SystemClock.elapsedRealtime() % 10_000_000} $text")
        while (logLines.size > MAX_LOG) logLines.removeFirst()
    }

    private fun postState(ok: Boolean, text: String) {
        main.post { onState(ok, text) }
    }
}
