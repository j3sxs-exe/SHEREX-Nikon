package com.fototrigger.nikon

import kotlin.math.roundToInt

/** Problema que exige desarmar: sem cartão, cartão cheio, foto fora do cartão... */
class CameraFatal(message: String) : Exception(message)

/**
 * Fala com a Nikon. Para o app só existem duas ações: segurar o botão ([hold]) e soltar
 * (quando isHeld passa a ser falso). As fotos ficam no cartão; nenhuma imagem é pedida.
 *
 * Todos os métodos bloqueiam e devem rodar em uma única thread.
 */
class NikonCamera(
    private val link: PtpTransport,
    private val clock: () -> Long,
    private val sleep: (Long) -> Unit,
    private val log: (String) -> Unit = {},
    /** Avisa quando descobre se a câmera para (ou não) a rajada contínua ao soltar. */
    private val onStopProof: (stops: Boolean, needsControl: Boolean) -> Unit = { _, _ -> }
) {
    companion object {
        const val OK = 0x2001
        const val OP_NOT_SUPPORTED = 0x2005
        const val PARAM_NOT_SUPPORTED = 0x2006
        const val INVALID_PARAM = 0x201D
        const val BUSY = 0x2019
        const val ACCESS_DENIED = 0x200F
        const val SESSION_ALREADY_OPEN = 0x201E
        const val OUT_OF_FOCUS = 0xA002
        const val MODE_CHANGE_FAILED = 0xA003

        const val OC_DEVICE_INFO = 0x1001
        const val OC_OPEN = 0x1002
        const val OC_CLOSE = 0x1003
        const val OC_OBJECT_INFO = 0x1008
        const val OC_CAPTURE = 0x100E
        const val OC_PROP_DESC = 0x1014
        const val OC_PROP_SET = 0x1016
        const val OC_CAMERA_MODE = 0x90C2
        const val OC_EVENTS = 0x90C7
        const val OC_READY = 0x90C8
        const val OC_CAPTURE_MEDIA = 0x9207
        const val OC_TERMINATE = 0x920C

        const val DP_DRIVE_MODE = 0x5013
        const val DP_BURST = 0x5018
        const val DP_MEDIA = 0xD10B

        const val EV_ADDED_CARD = 0x4002
        const val EV_CAPTURE_DONE = 0x400D
        const val EV_ADDED_SDRAM = 0xC101

        const val AF_OFF = -1          // 0xFFFFFFFF
        const val AF_ON = -2           // 0xFFFFFFFE
        const val TARGET_CARD = 0

        const val CHUNK = 5
        const val LONG_TEST = 30
        const val LONG_MAX = 100
        const val LONG_LIMIT = 200
        private const val PROOF_MS = 800L
        // Medido na D610: pedir 0,25 s depois da rajada é recusado e custa mais 1 s; 0,45 s é aceito na hora.
        private const val SETTLE_MIN_MS = 500L
        private const val SETTLE_MS = 950L
        private const val BUSY_BACKOFF_MS = 250L
        private const val NO_CARD = 0x2013
        private const val NO_CARD_GRACE_MS = 3000L

        private val BUSY_CODES = setOf(BUSY, 0xA200, 0xA201, 0xA202, 0xA207)
        private val CONTINUOUS = setOf(0x0002, 0x8010, 0x8018)
        private val STORE_ERRORS = mapOf(
            0x200C to "Cartão cheio",
            0x200E to "Cartão protegido contra gravação",
            0x2013 to "Câmera sem cartão",
            0xA021 to "Erro no cartão",
            0xA022 to "Cartão sem formatar"
        )

        fun hex(v: Int) = "0x" + (v and 0xFFFF).toString(16).uppercase().padStart(4, '0')
    }

    enum class BurstMode(val label: String) {
        LONG("rajada contínua"),
        CHAINED("rajadas curtas"),
        SINGLE("foto a foto")
    }

    data class ShotResult(val fired: Boolean, val onCard: Boolean?, val message: String)
    data class BurstResult(val mode: BurstMode, val photosPerSecond: Float, val extraAfterRelease: Int, val message: String)

    var info: PtpDeviceInfo? = null
        private set
    var burstMode = BurstMode.SINGLE
        private set
    var continuousDrive: Boolean? = null
        private set

    /** Resultado do último teste de parada, para o relatório. */
    var stopProofText = ""

    private var burstProp: PtpProperty? = null
    private var burstNow = -1
    private var cardConfirmed = false
    private var oneArgCapture = false
    private var pcMode = false
    private var pcModeTried = false
    private var filesPerPhoto = 1
    private var fileCarry = 0
    private var lastRefusal = 0
    /** Null: ainda não se sabe se esta câmera para a rajada ao soltar. */
    private var stopsOnRelease: Boolean? = null
    /** A câmera só aceita o "soltar" no modo de controle (D610 responde 0x200F fora dele). */
    private var needsControl = false
    private var filesInBurst = 0
    private var unclearProofs = 0
    private var refusals = 0

    val isListedModel: Boolean
        get() {
            val m = info?.model.orEmpty().uppercase().replace(" ", "")
            return listOf("D3S", "D610", "D4S", "Z6_3", "Z6III").any { m.endsWith(it) }
        }

    fun connect() {
        val open = link.transact(OC_OPEN, 1)
        if (open.code != OK && open.code != SESSION_ALREADY_OPEN) {
            throw CameraFatal("Câmera recusou a conexão (${hex(open.code)})")
        }
        val di = PtpCodec.parseDeviceInfo(link.transact(OC_DEVICE_INFO).data)
            ?: throw CameraFatal("Não consegui identificar a câmera")
        info = di
        log("Câmera ${di.model}, firmware ${di.firmware}")
        log("Comandos: " + di.operations.joinToString(" ") { hex(it) })
        log("Propriedades: " + di.properties.joinToString(" ") { hex(it) })
        if (!has(OC_CAPTURE_MEDIA) && !has(OC_CAPTURE)) {
            throw CameraFatal("Este modelo não aceita disparo por USB")
        }

        readMediaProperty()
        refreshDrive()
        log("Modo de rajada: ${burstMode.label}, máximo aceito: ${burstProp?.max}")
        readEvents()
    }

    /** O que já se descobriu desta câmera em outra conexão. */
    fun recallStopProof(stops: Boolean, control: Boolean) {
        needsControl = control
        // Recusou fora do modo de controle: ainda falta testar dentro dele.
        stopsOnRelease = if (!stops && !control && stopProofText.contains(hex(ACCESS_DENIED))) null else stops
        if (stopsOnRelease == null) needsControl = true
        refreshDrive()
    }

    /** Aperta o botão e fica apertado enquanto [isHeld] for verdadeiro. */
    fun hold(isHeld: () -> Boolean, af: () -> Boolean, onPhotos: (Int) -> Unit) {
        if (!isHeld()) return
        refreshDrive()
        try {
            while (isHeld()) {
                if (burstMode == BurstMode.LONG && stopsOnRelease == null) {
                    if (proveStop(af(), isHeld, onPhotos) == null) break
                    refreshDrive()
                    continue
                }
                // Sem o modo de controle não haveria como parar: melhor rajadas curtas.
                if (burstMode == BurstMode.LONG && needsControl && !enterControl()) burstMode = BurstMode.CHAINED
                setBurst(burstSize())
                val asked = clock()
                refusals = 0
                if (!fire(af(), isHeld)) break
                filesInBurst = 0
                val firedAt = clock()
                val released = followBurst(isHeld, onPhotos)
                log("Rajada: ${burstMode.label}, aceita em ${firedAt - asked} ms ($refusals recusas), durou ${clock() - firedAt} ms")
                if (!released && burstMode == BurstMode.CHAINED) settle(isHeld, onPhotos)
            }
            // Apertou de novo no meio: continua no modo de controle para a próxima rajada.
            if (drain(1500, onPhotos) { isHeld() }) leaveControl()
        } catch (e: CameraFatal) {
            if (burstMode == BurstMode.LONG) terminate()
            leaveControl()
            throw e
        }
    }

    fun testShot(af: Boolean): ShotResult {
        refreshDrive()
        setBurst(1)
        readEvents()
        val limit = clock() + 10_000
        if (!fire(af) { clock() < limit }) {
            val why = if (lastRefusal == OUT_OF_FOCUS) "sem foco" else hex(lastRefusal)
            return ShotResult(false, null, "A câmera não disparou ($why)")
        }
        waitReady(8000)
        if (!has(OC_EVENTS)) return ShotResult(true, null, "Disparou. Confira a foto no cartão")

        var files = 0
        var sdram = false
        var lastNews = clock()
        val end = clock() + 8000
        while (clock() < end && !sdram) {
            for (e in readEvents()) {
                when (e.code) {
                    EV_ADDED_CARD -> if (isPhotoOnCard(e.param)) { files++; lastNews = clock() }
                    EV_ADDED_SDRAM -> sdram = true
                }
            }
            if (files > 0 && clock() - lastNews > 800) break
            sleep(60)
        }
        return when {
            sdram -> ShotResult(true, false, "ATENÇÃO: a foto não foi para o cartão")
            files > 0 -> {
                filesPerPhoto = files
                ShotResult(true, true, "Gravou no cartão")
            }
            else -> ShotResult(true, null, "Disparou, mas a câmera não confirmou. Confira o cartão")
        }.also { log("Teste: ${it.message}; arquivos por foto: $files") }
    }

    /** Aperta por cerca de 1 s, solta e mede se a câmera realmente para. */
    fun burstTest(af: Boolean): BurstResult {
        refreshDrive()
        if (burstMode == BurstMode.SINGLE) {
            val why = if (continuousDrive == false) "Coloque a câmera em disparo contínuo e repita"
            else "Esta câmera não aceita rajada por USB"
            return BurstResult(BurstMode.SINGLE, 0f, 0, why)
        }
        if (canProveStop()) {
            stopsOnRelease = null
            unclearProofs = 0
            val limit = clock() + 10_000
            needsControl = false
            var photos = proveStop(af, { clock() < limit }) {}
            if (photos != null && stopsOnRelease == null && needsControl) {
                val again = clock() + 10_000
                photos = proveStop(af, { clock() < again }) {}
            }
            leaveControl()
            if (photos == null) return BurstResult(burstMode, 0f, 0, "A câmera não disparou (${hex(lastRefusal)})")
            refreshDrive()
            if (stopsOnRelease == true) {
                return BurstResult(burstMode, photos * 1000f / PROOF_MS, 0, "Rajada contínua: $photos fotos, e parou ao soltar")
            }
            if (stopsOnRelease == null) return BurstResult(burstMode, 0f, 0, "Não deu para ter certeza. Repita o teste")
        }
        burstMode = BurstMode.CHAINED
        var photos = 0
        val start = clock()
        hold({ clock() - start < 2000 }, { af }) { photos += it }
        val secs = (clock() - start).coerceAtLeast(1) / 1000f
        val fps = photos / secs
        return BurstResult(BurstMode.CHAINED, fps, 0, "Rajadas curtas: %.1f fotos/s".format(fps))
            .also { log("Teste de rajada: ${it.message} ($photos fotos em ${secs}s)") }
    }

    fun close() {
        try {
            burstProp?.let { if (burstNow != -1 && burstNow != it.current) setBurst(it.current) }
            if (pcMode) link.transact(OC_CAMERA_MODE, 0, timeoutMs = 800)
            link.transact(OC_CLOSE, timeoutMs = 800)
        } catch (_: Exception) {
        } finally {
            link.close()
        }
    }

    // ---- interno ----

    private fun has(op: Int) = info?.operations?.contains(op) == true

    private fun readProperty(code: Int): PtpProperty? {
        val r = link.transact(OC_PROP_DESC, code)
        return if (r.code == OK) PtpCodec.parseProperty(r.data) else null
    }

    private fun readMediaProperty() {
        var p = readProperty(DP_MEDIA)
        if (p != null && p.current != TARGET_CARD && p.writable) {
            link.transact(OC_PROP_SET, DP_MEDIA, dataOut = PtpCodec.encodeValue(p.dataType, TARGET_CARD))
            p = readProperty(DP_MEDIA)
        }
        cardConfirmed = p?.current == TARGET_CARD
        log("Destino das fotos: " + if (cardConfirmed) "cartão" else "definido a cada disparo")
    }

    /** O fotógrafo pode girar o seletor da câmera a qualquer momento. */
    private fun refreshDrive() {
        val drive = readProperty(DP_DRIVE_MODE)?.current
        continuousDrive = drive?.let { it in CONTINUOUS }
        if (burstProp == null) burstProp = readProperty(DP_BURST)?.takeIf { it.writable }
        val canBurst = burstProp != null && continuousDrive != false
        burstMode = when {
            !canBurst -> BurstMode.SINGLE
            stopsOnRelease == true && has(OC_TERMINATE) -> BurstMode.LONG
            // Primeira vez: já usa a contínua, limitada a LONG_TEST fotos, e confere se ela para.
            stopsOnRelease == null && canProveStop() -> BurstMode.LONG
            else -> BurstMode.CHAINED
        }
    }

    private fun canProveStop() = has(OC_TERMINATE) && has(OC_EVENTS) && maxBurst() >= LONG_TEST

    private fun learnStop(stops: Boolean) {
        stopsOnRelease = stops
        log(if (stops) "Rajada contínua aprovada: a câmera para ao soltar" else "Rajada contínua reprovada: usando rajadas curtas")
        onStopProof(stops, needsControl)
    }

    /** Liga o modo de controle pelo telefone, que trava os botões da câmera: só durante a rajada. */
    private fun enterControl(): Boolean = pcMode || setControl(1).also { pcMode = it }

    private fun leaveControl() {
        if (needsControl && pcMode && setControl(0)) pcMode = false
    }

    private fun setControl(mode: Int): Boolean {
        val end = clock() + 3000
        var code = link.transact(OC_CAMERA_MODE, mode).code
        while (code in BUSY_CODES && clock() < end) {
            sleep(50)
            code = link.transact(OC_CAMERA_MODE, mode).code
        }
        if (code != OK) log("Modo de controle $mode: ${hex(code)}")
        return code == OK
    }

    /**
     * Só na primeira vez com cada câmera: aperta, solta em menos de 1 s e conta as fotos pelo nome.
     * Devolve quantas fotos saíram, ou null se não disparou.
     */
    private fun proveStop(af: Boolean, keepTrying: () -> Boolean, onPhotos: (Int) -> Unit): Int? {
        readEvents()
        val control = needsControl && enterControl()
        setBurst(LONG_TEST)
        if (!fire(af, keepTrying)) return null
        val handles = mutableListOf<Int>()
        val firedAt = clock()
        while (clock() - firedAt < PROOF_MS && keepTrying()) sleep(20)
        val stop = terminate()
        waitReady(20_000)
        var lastNews = clock()
        val end = clock() + 20_000
        while (clock() < end && clock() - lastNews < 1500) {
            val added = newFiles()
            if (added.isNotEmpty()) lastNews = clock()
            handles += added
            sleep(60)
        }
        val photos = handles.mapNotNull { photoName(it) }.distinct().size
        if (photos > 0) {
            filesPerPhoto = (handles.size.toFloat() / photos).roundToInt().coerceAtLeast(1)
            fileCarry = 0
            onPhotos(photos)
        }
        stopProofText = "resposta ${hex(stop)}, $photos fotos de $LONG_TEST pedidas, arquivos por foto: $filesPerPhoto, modo de controle: ${if (control) "sim" else "não"}"
        log("Teste de parada: $stopProofText")
        when {
            stop == ACCESS_DENIED && !needsControl && has(OC_CAMERA_MODE) -> {
                needsControl = true
                log("Vou repetir o teste no modo de controle")
            }
            stop != OK || photos >= LONG_TEST -> learnStop(false)
            photos > 0 && isReady() -> learnStop(true)
            // Sem certeza: tenta de novo na próxima, mas não para sempre.
            ++unclearProofs >= 3 -> stopsOnRelease = false
        }
        return photos
    }

    /**
     * A câmera ainda está gravando a rajada. Pedir outra agora só a prende mais;
     * espera os avisos de "gravado" ou o tempo que ela costuma levar.
     */
    private fun settle(isHeld: () -> Boolean, onPhotos: (Int) -> Unit) {
        val start = clock()
        while (isHeld() && clock() - start < SETTLE_MS &&
            (clock() - start < SETTLE_MIN_MS || filesInBurst < burstNow * filesPerPhoto)
        ) {
            countPhotos(onPhotos)
            sleep(50)
        }
    }

    private fun maxBurst() = burstProp?.max?.takeIf { it > 0 } ?: LONG_MAX

    private fun burstSize() = when (burstMode) {
        BurstMode.LONG -> minOf(if (stopsOnRelease == true) LONG_LIMIT else LONG_TEST, maxBurst())
        BurstMode.CHAINED -> minOf(CHUNK, maxBurst())
        BurstMode.SINGLE -> 1
    }

    private fun setBurst(n: Int) {
        val p = burstProp ?: return
        if (burstNow == n) return
        val r = link.transact(OC_PROP_SET, DP_BURST, dataOut = PtpCodec.encodeValue(p.dataType, n))
        if (r.code == OK) burstNow = n else log("Rajada de $n recusada: ${hex(r.code)}")
    }

    /** Tenta disparar até a câmera aceitar ou [keepTrying] ficar falso. */
    private fun fire(af: Boolean, keepTrying: () -> Boolean): Boolean {
        var refusedSince = -1L
        var noCardSince = -1L
        while (keepTrying()) {
            val code = sendCapture(af)
            if (code == OK) return true
            refusals++
            if (code != lastRefusal) log("Disparo recusado: ${hex(code)}")
            lastRefusal = code
            // Logo depois de ligar ou gravar, a câmera diz "sem cartão" por um instante.
            if (code == NO_CARD) {
                if (noCardSince < 0) noCardSince = clock()
                if (clock() - noCardSince < NO_CARD_GRACE_MS) {
                    sleep(100)
                    continue
                }
            }
            STORE_ERRORS[code]?.let { throw CameraFatal(it) }
            if (code in BUSY_CODES) {
                refusedSince = -1L
                sleep(if (burstMode == BurstMode.CHAINED) BUSY_BACKOFF_MS else 15)
                continue
            }
            if (code != OUT_OF_FOCUS) {
                if (refusedSince < 0) refusedSince = clock()
                if (clock() - refusedSince > 1000) tryPcMode()
            }
            sleep(40)
        }
        return false
    }

    private fun sendCapture(af: Boolean): Int {
        if (!has(OC_CAPTURE_MEDIA)) return link.transact(OC_CAPTURE, 0, 0, timeoutMs = 10_000).code
        val focus = if (af) AF_ON else AF_OFF
        if (!oneArgCapture) {
            val code = link.transact(OC_CAPTURE_MEDIA, focus, TARGET_CARD, timeoutMs = 10_000).code
            if (code != PARAM_NOT_SUPPORTED && code != INVALID_PARAM) return code
            if (!cardConfirmed) throw CameraFatal("A câmera não garante gravação no cartão")
            oneArgCapture = true
        }
        return link.transact(OC_CAPTURE_MEDIA, AF_OFF, timeoutMs = 10_000).code
    }

    private fun tryPcMode() {
        if (pcModeTried || !has(OC_CAMERA_MODE)) return
        pcModeTried = true
        val code = link.transact(OC_CAMERA_MODE, 1).code
        pcMode = code == OK
        log("Modo de controle pelo telefone: ${hex(code)}")
    }

    private fun isReady(): Boolean =
        !has(OC_READY) || link.transact(OC_READY).code !in BUSY_CODES

    private fun waitReady(timeoutMs: Long) {
        val end = clock() + timeoutMs
        while (clock() < end && !isReady()) sleep(20)
    }

    /** Verdadeiro se o app soltou o botão; falso se a rajada acabou sozinha. */
    private fun followBurst(isHeld: () -> Boolean, onPhotos: (Int) -> Unit): Boolean {
        val long = burstMode == BurstMode.LONG
        val end = clock() + 30_000
        // Durante a contínua, quanto menos perguntas, menos a câmera se ocupa.
        val eventsEvery = if (long) 500L else 250L
        val readyEvery = if (long) 100L else 20L
        var nextEvents = clock() + eventsEvery
        var nextReady = clock() + readyEvery
        while (clock() < end) {
            sleep(15)
            if (long && !isHeld()) {
                terminate()
                waitReady(3000)
                return true
            }
            if (clock() >= nextEvents) {
                countPhotos(onPhotos)
                nextEvents = clock() + eventsEvery
            }
            if (clock() >= nextReady) {
                if (isReady()) return false
                nextReady = clock() + readyEvery
            }
        }
        return false
    }

    private fun terminate(): Int {
        var code: Int
        val end = clock() + 1000
        do {
            code = try { link.transact(OC_TERMINATE, 0, 0).code } catch (_: Exception) { 0 }
            if (code in BUSY_CODES) sleep(20)
        } while (code in BUSY_CODES && clock() < end)
        log("Soltar: ${hex(code)}")
        return code
    }

    private fun readEvents(): List<PtpEvent> {
        if (!has(OC_EVENTS)) return emptyList()
        val r = link.transact(OC_EVENTS)
        return if (r.code == OK) PtpCodec.parseNikonEvents(r.data) else emptyList()
    }

    private fun newFiles(): List<Int> {
        val events = readEvents()
        if (events.any { it.code == EV_ADDED_SDRAM }) {
            throw CameraFatal("A foto não foi para o cartão")
        }
        return events.filter { it.code == EV_ADDED_CARD }.map { it.param }
    }

    private fun countPhotos(onPhotos: (Int) -> Unit): Boolean {
        val files = newFiles().size
        if (files == 0) return false
        filesInBurst += files
        fileCarry += files
        val photos = fileCarry / filesPerPhoto
        fileCarry %= filesPerPhoto
        if (photos > 0) onPhotos(photos)
        return true
    }

    /** Conta o que ainda está sendo gravado; larga tudo (falso) se o botão for apertado de novo. */
    private fun drain(quietMs: Long, onPhotos: (Int) -> Unit, interrupted: () -> Boolean): Boolean {
        if (!has(OC_EVENTS)) return false
        var lastNews = clock()
        val end = clock() + 15_000
        while (clock() < end && clock() - lastNews < quietMs) {
            if (interrupted()) return false
            if (countPhotos(onPhotos)) lastNews = clock()
            sleep(60)
        }
        return true
    }

    /** Nome sem extensão: RAW, JPEG e cópia no segundo cartão da mesma foto têm o mesmo nome. */
    private fun photoName(handle: Int): String? {
        val r = link.transact(OC_OBJECT_INFO, handle)
        if (r.code != OK) return "#$handle"
        val (folder, name) = PtpCodec.parseObjectName(r.data) ?: return "#$handle"
        return if (folder) null else name.substringBeforeLast('.')
    }

    /** Só metadados: serve para não contar a criação de uma pasta como foto. */
    private fun isPhotoOnCard(handle: Int): Boolean {
        val r = link.transact(OC_OBJECT_INFO, handle)
        if (r.code != OK || r.data.size < 6) return true
        val format = (r.data[4].toInt() and 0xFF) or ((r.data[5].toInt() and 0xFF) shl 8)
        return format != 0x3001
    }
}
