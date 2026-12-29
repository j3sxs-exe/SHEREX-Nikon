package com.fototrigger.nikon

import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbDeviceConnection
import android.hardware.usb.UsbEndpoint
import android.hardware.usb.UsbInterface
import android.hardware.usb.UsbManager
import android.os.SystemClock
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Comandos PTP pelo cabo USB. Qualquer falha de leitura ou escrita vira IOException. */
class UsbPtpTransport private constructor(
    private val conn: UsbDeviceConnection,
    private val iface: UsbInterface,
    private val epOut: UsbEndpoint,
    private val epIn: UsbEndpoint
) : PtpTransport {

    private var txId = 0
    private val buf = ByteArray(16384)

    override fun transact(opcode: Int, vararg params: Int, dataOut: ByteArray?, timeoutMs: Int): PtpReply {
        // OpenSession usa a transação 0; as seguintes contam a partir de 1.
        val tx = if (opcode == NikonCamera.OC_OPEN) 0 else ++txId
        val deadline = SystemClock.elapsedRealtime() + timeoutMs
        write(PtpCodec.command(opcode, tx, params), deadline)
        if (dataOut != null) write(PtpCodec.data(opcode, tx, dataOut), deadline)

        var payload = ByteArray(0)
        while (true) {
            var n = read(deadline)
            val first = ByteArrayOutputStream()
            first.write(buf, 0, n)
            while (first.size() < 12) {
                n = read(deadline)
                first.write(buf, 0, n)
            }
            val head = ByteBuffer.wrap(first.toByteArray()).order(ByteOrder.LITTLE_ENDIAN)
            val length = head.getInt(0)
            val type = head.getShort(4).toInt() and 0xFFFF
            val code = head.getShort(6).toInt() and 0xFFFF
            if (length < 12 || length > MAX_REPLY) throw IOException("Resposta USB inválida")
            while (first.size() < length) {
                n = read(deadline)
                first.write(buf, 0, n)
            }
            when (type) {
                PtpCodec.TYPE_DATA -> payload = first.toByteArray().copyOfRange(12, length)
                PtpCodec.TYPE_RESPONSE -> return PtpReply(code, payload)
                else -> throw IOException("Resposta USB inesperada")
            }
        }
    }

    override fun close() {
        try { conn.releaseInterface(iface) } catch (_: Exception) {}
        try { conn.close() } catch (_: Exception) {}
    }

    private fun write(data: ByteArray, deadline: Long) {
        var off = 0
        while (off < data.size) {
            val sent = conn.bulkTransfer(epOut, data, off, data.size - off, remaining(deadline))
            if (sent < 0) throw IOException("A câmera não respondeu")
            off += sent
        }
    }

    private fun read(deadline: Long): Int {
        while (true) {
            val n = conn.bulkTransfer(epIn, buf, buf.size, remaining(deadline))
            if (n > 0) return n
            if (n < 0) throw IOException("A câmera não respondeu")
        }
    }

    private fun remaining(deadline: Long): Int {
        val left = (deadline - SystemClock.elapsedRealtime()).toInt()
        if (left <= 0) throw IOException("A câmera demorou a responder")
        return left
    }

    companion object {
        /** Só trafegam comandos e avisos curtos; nada deste tamanho deveria chegar. */
        private const val MAX_REPLY = 1 shl 20

        fun ptpInterface(device: UsbDevice): UsbInterface? =
            (0 until device.interfaceCount).map { device.getInterface(it) }
                .firstOrNull { it.interfaceClass == UsbConstants.USB_CLASS_STILL_IMAGE }

        fun open(manager: UsbManager, device: UsbDevice): UsbPtpTransport {
            val iface = ptpInterface(device) ?: throw IOException("Ponha o USB da câmera em MTP/PTP")
            var out: UsbEndpoint? = null
            var inp: UsbEndpoint? = null
            for (i in 0 until iface.endpointCount) {
                val ep = iface.getEndpoint(i)
                if (ep.type != UsbConstants.USB_ENDPOINT_XFER_BULK) continue
                if (ep.direction == UsbConstants.USB_DIR_OUT) out = ep else inp = ep
            }
            if (out == null || inp == null) throw IOException("Conexão USB incompleta")
            val conn = manager.openDevice(device) ?: throw IOException("Sem permissão USB")
            if (!conn.claimInterface(iface, true)) {
                conn.close()
                throw IOException("Outro app está usando a câmera")
            }
            return UsbPtpTransport(conn, iface, out, inp)
        }
    }
}
