package com.fototrigger.nikon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import java.io.ByteArrayOutputStream

class NikonCameraTest {

    /** Nikon simulada a 10 fotos/s, com relógio próprio. */
    private class FakeNikon(
        val ops: Set<Int> = setOf(0x100E, 0x90C2, 0x90C7, 0x90C8, 0x9207, 0x920C),
        val stopsOnTerminate: Boolean = true,
        val drive: Int = 2,
        val filesPerPhoto: Int = 1,
        val toSdram: Boolean = false,
        val rejectSecondParam: Boolean = false,
        var media: Int? = 0,
        val mediaWritable: Boolean = true,
        /** Depois da rajada, recusa novos pedidos por este tempo. */
        val flushMs: Long = 0,
        /** Como a D610: recusa o "soltar" fora do modo de controle. */
        val stopNeedsControl: Boolean = false,
        val controlReply: Int = 0x2001
    ) : PtpTransport {
        var now = 0L
        val sent = mutableListOf<Pair<Int, List<Int>>>()
        var burst = 3
        var photosTaken = 0
        var closed = false
        var captureReply: () -> Int = { 0x2001 }
        var control = 0
        private var busyUntil = 0L
        private var pending = 0
        private var nextPhotoAt = 0L
        private val events = mutableListOf<Pair<Int, Int>>()

        fun captures() = sent.filter { it.first == 0x9207 }

        fun advance(ms: Long) {
            now += ms
            while (pending > 0 && now >= nextPhotoAt) {
                pending--
                photosTaken++
                if (pending == 0) busyUntil = nextPhotoAt + flushMs
                nextPhotoAt += 100
                repeat(filesPerPhoto) { events += (if (toSdram) 0xC101 else 0x4002) to photosTaken * 10 + it }
            }
        }

        override fun transact(opcode: Int, vararg params: Int, dataOut: ByteArray?, timeoutMs: Int): PtpReply {
            sent += opcode to params.toList()
            advance(2)
            return when (opcode) {
                0x1001 -> PtpReply(0x2001, deviceInfo("D610", ops))
                0x1014 -> when (params[0]) {
                    0x5013 -> PtpReply(0x2001, prop(0x5013, 4, true, drive))
                    0x5018 -> PtpReply(0x2001, prop(0x5018, 4, true, burst, max = 200))
                    0xD10B -> media?.let { PtpReply(0x2001, prop(0xD10B, 2, mediaWritable, it)) } ?: PtpReply(0x200A)
                    else -> PtpReply(0x200A)
                }
                0x1016 -> {
                    if (params[0] == 0x5018) burst = dataOut!![0].toInt() and 0xFF
                    if (params[0] == 0xD10B) media = dataOut!![0].toInt()
                    PtpReply(0x2001)
                }
                0x1008 -> PtpReply(0x2001, objectInfo(params[0]))
                0x9207 -> {
                    if (rejectSecondParam && params.size > 1) return PtpReply(0x2006)
                    if (pending > 0 || now < busyUntil) return PtpReply(0x2019)
                    val code = captureReply()
                    if (code == 0x2001) {
                        pending = if (drive == 1) 1 else burst
                        nextPhotoAt = now + 50
                    }
                    PtpReply(code)
                }
                0x90C2 -> {
                    if (controlReply == 0x2001) control = params[0]
                    PtpReply(controlReply)
                }
                0x920C -> {
                    if (stopNeedsControl && control != 1) return PtpReply(0x200F)
                    if (stopsOnTerminate) pending = 0
                    PtpReply(0x2001)
                }
                0x90C8 -> PtpReply(if (pending > 0) 0x2019 else 0x2001)
                0x90C7 -> {
                    val out = ByteArrayOutputStream()
                    out.u16(events.size)
                    events.forEach { out.u16(it.first); out.u32(it.second) }
                    events.clear()
                    PtpReply(0x2001, out.toByteArray())
                }
                else -> PtpReply(0x2001)
            }
        }

        override fun close() { closed = true }
    }

    private val proofs = mutableListOf<Boolean>()
    private fun camera(f: FakeNikon) = NikonCamera(f, { f.now }, { f.advance(it) }, onStopProof = { stops, _ -> proofs += stops })

    @Test fun `primeira rajada descobre que a camera para e segue continua`() {
        val f = FakeNikon()
        val c = camera(f)
        c.connect()
        val n = c.holdFor(f, 8000)
        assertEquals(listOf(true), proofs)
        assertEquals(200, f.burst)
        assertEquals(2, f.captures().size)
        assertEquals(f.photosTaken, n)
        assertTrue("$n", n > 50)
    }

    @Test fun `D4S com tres arquivos por foto aprova e conta certo`() {
        val f = FakeNikon(filesPerPhoto = 3)
        val c = camera(f)
        c.connect()
        val n = c.holdFor(f, 6000)
        assertEquals(listOf(true), proofs)
        assertEquals(f.photosTaken, n)
    }

    @Test fun `camera que nao para ao soltar passa para rajadas curtas sozinha`() {
        val f = FakeNikon(stopsOnTerminate = false)
        val c = camera(f)
        c.connect()
        c.holdFor(f, 500)
        assertEquals(listOf(false), proofs)
        assertEquals(30, f.photosTaken)
        c.holdFor(f, 500)
        assertEquals(NikonCamera.BurstMode.CHAINED, c.burstMode)
        assertTrue("${f.photosTaken}", f.photosTaken <= 40)
    }

    @Test fun `D3S sem comando de soltar dispara em sequencia sem travar`() {
        val f = FakeNikon(ops = setOf(0x100E, 0x90C2, 0x90C7, 0x90C8, 0x9207))
        val c = camera(f)
        c.connect()
        val n = c.holdFor(f, 5000)
        assertEquals(NikonCamera.BurstMode.CHAINED, c.burstMode)
        assertTrue("$n", n >= 22)
        assertTrue(proofs.isEmpty())
    }
    @Test fun `D610 aprova no modo de controle e devolve os botoes ao soltar`() {
        val f = FakeNikon(stopNeedsControl = true)
        val c = camera(f)
        c.connect()
        c.holdFor(f, 500)
        c.holdFor(f, 500)
        assertEquals(listOf(true), proofs)
        assertEquals(0, f.control)
        val before = f.photosTaken
        val n = c.holdFor(f, 3000)
        assertTrue("$n", n in 27..31)
        assertEquals(n, f.photosTaken - before)
        assertEquals(0, f.control)
    }

    @Test fun `recusa guardada da versao anterior vai direto para o modo de controle`() {
        val f = FakeNikon(stopNeedsControl = true)
        val c = camera(f)
        c.connect()
        c.stopProofText = "resposta 0x200F, 30 fotos de 30 pedidas"
        c.recallStopProof(false, false)
        c.holdFor(f, 500)
        assertEquals(listOf(true), proofs)
        assertTrue(f.photosTaken < 30)
    }

    @Test fun `sem modo de controle fica nas rajadas curtas`() {
        val f = FakeNikon(stopNeedsControl = true, controlReply = 0xA003)
        val c = camera(f)
        c.connect()
        c.burstTest(false)
        assertEquals(listOf(false), proofs)
        assertEquals(NikonCamera.BurstMode.CHAINED, c.burstMode)
    }

    @Test fun `teste de rajada na D610 aprova de uma vez`() {
        val f = FakeNikon(stopNeedsControl = true)
        val c = camera(f)
        c.connect()
        assertEquals(NikonCamera.BurstMode.LONG, c.burstTest(false).mode)
        assertEquals(0, f.control)
    }

    @Test fun `espera a gravacao e nao pede a proxima rajada cedo demais`() {
        val f = FakeNikon(ops = setOf(0x100E, 0x90C2, 0x90C7, 0x90C8, 0x9207), flushMs = 430)
        val c = camera(f)
        c.connect()
        val n = c.holdFor(f, 6000)
        assertEquals("pedidos recusados", f.captures().size, (f.photosTaken + 4) / 5)
        assertTrue("$n", n >= 25)
    }

    @Test fun `sem cartao por um instante nao desarma`() {
        val f = FakeNikon()
        f.captureReply = { if (f.now < 1500) 0x2013 else 0x2001 }
        val c = camera(f)
        c.connect()
        assertTrue(c.holdFor(f, 3000) > 0)
    }

    private fun NikonCamera.holdFor(f: FakeNikon, ms: Long): Int {
        var n = 0
        val end = f.now + ms
        hold({ f.now < end }, { false }) { n += it }
        return n
    }

    @Test fun `dispara sempre com destino cartao e nunca pede imagem`() {
        val f = FakeNikon()
        val c = camera(f)
        c.connect()
        c.testShot(false)
        c.burstTest(false)
        c.holdFor(f, 2000)
        c.close()
        assertTrue(f.captures().isNotEmpty())
        assertTrue(f.captures().all { it.second == listOf(-1, 0) })
        val proibidos = setOf(0x90C0, 0x90CB, 0x1009, 0x100A, 0x101B, 0x90C4, 0x9400, 0x920F)
        assertTrue(f.sent.none { it.first in proibidos })
    }

    @Test fun `segura no ritmo da camera e para ao soltar`() {
        val f = FakeNikon()
        val c = camera(f)
        c.connect()
        c.burstTest(false)
        assertEquals(NikonCamera.BurstMode.LONG, c.burstMode)
        val before = f.photosTaken
        val counted = c.holdFor(f, 3000)
        assertTrue("$counted", counted in 27..31)
        assertEquals(f.photosTaken - before, counted)
        val stopped = f.photosTaken
        f.advance(3000)
        assertEquals(stopped, f.photosTaken)
    }

    @Test fun `sem parada comprovada usa rajadas curtas`() {
        val f = FakeNikon(stopsOnTerminate = false)
        val c = camera(f)
        c.connect()
        c.burstTest(false)
        assertEquals(NikonCamera.BurstMode.CHAINED, c.burstMode)
        val n = c.holdFor(f, 3000)
        assertTrue("$n", n in 14..20)
    }

    @Test fun `aprovacao salva religa a rajada continua`() {
        val f = FakeNikon()
        val c = camera(f)
        c.connect()
        c.recallStopProof(true, false)
        assertEquals(NikonCamera.BurstMode.LONG, c.burstMode)
        c.holdFor(f, 500)
        assertTrue(f.sent.any { it.first == 0x920C })
    }

    @Test fun `botao ja solto nao dispara`() {
        val f = FakeNikon()
        val c = camera(f)
        c.connect()
        c.hold({ false }, { false }) {}
        assertTrue(f.captures().isEmpty())
    }

    @Test fun `camera ocupada ou sem foco tenta de novo`() {
        val f = FakeNikon()
        val replies = ArrayDeque(listOf(0x2019, 0xA002, 0x2019))
        f.captureReply = { replies.removeFirstOrNull() ?: 0x2001 }
        val c = camera(f)
        c.connect()
        assertTrue(c.holdFor(f, 1000) > 0)
    }

    @Test fun `cartao cheio ou ausente desarma`() {
        for (code in listOf(0x200C, 0x200E, 0x2013)) {
            val f = FakeNikon()
            f.captureReply = { code }
            val c = camera(f)
            c.connect()
            assertThrows(CameraFatal::class.java) { c.holdFor(f, 5000) }
        }
    }

    @Test fun `foto na memoria temporaria desarma e reprova o teste`() {
        val f = FakeNikon(toSdram = true)
        val c = camera(f)
        c.connect()
        assertEquals(false, c.testShot(false).onCard)
        assertThrows(CameraFatal::class.java) { c.holdFor(f, 1000) }
    }

    @Test fun `destino errado na camera e trocado para cartao`() {
        val f = FakeNikon(media = 1)
        camera(f).connect()
        assertEquals(0, f.media)
    }

    @Test fun `modelo sem escolha de destino so dispara com cartao confirmado`() {
        val ok = FakeNikon(rejectSecondParam = true, media = 0)
        camera(ok).also { it.connect(); assertTrue(it.holdFor(ok, 1000) > 0) }
        val semGarantia = FakeNikon(rejectSecondParam = true, media = null)
        val c = camera(semGarantia).also { it.connect() }
        assertThrows(CameraFatal::class.java) { c.holdFor(semGarantia, 1000) }
        assertEquals(0, semGarantia.photosTaken)
    }

    @Test fun `RAW mais JPEG conta uma foto`() {
        val f = FakeNikon(filesPerPhoto = 2)
        val c = camera(f)
        c.connect()
        assertEquals(true, c.testShot(false).onCard)
        val before = f.photosTaken
        assertEquals(c.holdFor(f, 2000), f.photosTaken - before)
    }

    @Test fun `modo simples dispara foto a foto e avisa`() {
        val f = FakeNikon(drive = 1)
        val c = camera(f)
        c.connect()
        assertEquals(false, c.continuousDrive)
        assertEquals(NikonCamera.BurstMode.SINGLE, c.burstMode)
        assertTrue(c.burstTest(false).message.contains("contínuo"))
        assertTrue(c.holdFor(f, 1000) > 1)
    }

    @Test fun `recusa persistente tenta o modo de controle uma vez`() {
        val f = FakeNikon()
        f.captureReply = { if (f.sent.any { it.first == 0x90C2 }) 0x2001 else 0xA004 }
        val c = camera(f)
        c.connect()
        assertTrue(c.holdFor(f, 3000) > 0)
        c.close()
        assertEquals(listOf(listOf(1), listOf(0)), f.sent.filter { it.first == 0x90C2 }.map { it.second })
    }

    @Test fun `ao fechar devolve a rajada original`() {
        val f = FakeNikon()
        val c = camera(f)
        c.connect()
        c.holdFor(f, 500)
        assertEquals(30, f.burst)
        c.close()
        assertEquals(3, f.burst)
        assertTrue(f.closed)
    }

    @Test fun `camera sem disparo por USB e recusada`() {
        val f = FakeNikon(ops = setOf(0x90C7))
        assertThrows(CameraFatal::class.java) { camera(f).connect() }
    }

    @Test fun `dados cortados nao derrubam a leitura`() {
        val full = deviceInfo("D4S", setOf(0x9207))
        assertEquals("D4S", PtpCodec.parseDeviceInfo(full)?.model)
        for (n in 0 until full.size / 2) assertNull(PtpCodec.parseDeviceInfo(full.copyOf(n)))
        assertTrue(PtpCodec.parseNikonEvents(byteArrayOf(9, 0, 1)).isEmpty())
        assertNull(PtpCodec.parseProperty(byteArrayOf(1, 2, 4, 0, 1)))
    }

    @Test fun `comando tem o formato PTP`() {
        val b = PtpCodec.command(0x9207, 7, intArrayOf(-1, 0))
        assertEquals("14000000" + "0100" + "0792" + "07000000" + "ffffffff" + "00000000", b.joinToString("") { "%02x".format(it) })
    }

    private companion object {
        fun ByteArrayOutputStream.u16(v: Int) { write(v and 0xFF); write((v shr 8) and 0xFF) }
        fun ByteArrayOutputStream.u32(v: Int) { u16(v and 0xFFFF); u16((v ushr 16) and 0xFFFF) }
        fun ByteArrayOutputStream.str(s: String) {
            if (s.isEmpty()) { write(0); return }
            write(s.length + 1); s.forEach { u16(it.code) }; u16(0)
        }

        fun deviceInfo(model: String, ops: Set<Int>): ByteArray = ByteArrayOutputStream().apply {
            u16(100); u32(10); u16(100); str(""); u16(0)
            u32(ops.size); ops.forEach { u16(it) }
            u32(0); u32(1); u16(0x5018); u32(0); u32(0)
            str("Nikon"); str(model); str("1.0"); str("SERIAL")
        }.toByteArray()

        fun objectInfo(handle: Int): ByteArray = ByteArrayOutputStream().apply {
            u32(1); u16(0x3801); repeat(46) { write(0) }
            str("DSC_${handle / 10}." + listOf("NEF", "JPG", "TIF")[handle % 10])
        }.toByteArray()

        fun prop(code: Int, type: Int, writable: Boolean, cur: Int, max: Int? = null): ByteArray =
            ByteArrayOutputStream().apply {
                val put: (Int) -> Unit = { if (type == 2) write(it) else u16(it) }
                u16(code); u16(type); write(if (writable) 1 else 0); put(cur); put(cur)
                if (max != null) { write(1); put(1); put(max); put(1) } else write(0)
            }.toByteArray()
    }
}
