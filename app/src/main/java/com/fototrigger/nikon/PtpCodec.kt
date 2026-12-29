package com.fototrigger.nikon

import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Resposta de um comando enviado à câmera. */
class PtpReply(val code: Int, val data: ByteArray = ByteArray(0))

/** Canal de comandos com a câmera (USB hoje, Wi-Fi na fase 2). */
interface PtpTransport {
    fun transact(
        opcode: Int,
        vararg params: Int,
        dataOut: ByteArray? = null,
        timeoutMs: Int = 10_000   // gravando, a câmera pode demorar a responder
    ): PtpReply

    fun close()
}

data class PtpDeviceInfo(
    val model: String,
    val firmware: String,
    val operations: Set<Int>,
    val properties: Set<Int>
)

data class PtpEvent(val code: Int, val param: Int)

/** Propriedade numérica simples (8, 16 ou 32 bits). */
data class PtpProperty(
    val dataType: Int,
    val writable: Boolean,
    val current: Int,
    val max: Int?
)

object PtpCodec {
    const val TYPE_COMMAND = 1
    const val TYPE_DATA = 2
    const val TYPE_RESPONSE = 3

    fun command(opcode: Int, txId: Int, params: IntArray): ByteArray {
        val len = 12 + params.size * 4
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(len).putShort(TYPE_COMMAND.toShort()).putShort(opcode.toShort()).putInt(txId)
        params.forEach { b.putInt(it) }
        return b.array()
    }

    fun data(opcode: Int, txId: Int, payload: ByteArray): ByteArray {
        val len = 12 + payload.size
        val b = ByteBuffer.allocate(len).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(len).putShort(TYPE_DATA.toShort()).putShort(opcode.toShort()).putInt(txId).put(payload)
        return b.array()
    }

    fun encodeValue(dataType: Int, value: Int): ByteArray {
        val b = ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(value).array()
        return b.copyOf(sizeOf(dataType) ?: 4)
    }

    /** O número de série vem no fim do bloco e é ignorado de propósito. */
    fun parseDeviceInfo(raw: ByteArray): PtpDeviceInfo? = try {
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        b.position(8)
        readString(b)
        b.short
        val ops = readU16Array(b)
        readU16Array(b)
        val props = readU16Array(b)
        readU16Array(b)
        readU16Array(b)
        readString(b)
        val model = readString(b)
        val firmware = readString(b)
        PtpDeviceInfo(model.trim(), firmware.trim(), ops, props)
    } catch (_: RuntimeException) {
        null
    }

    /** É pasta? e o nome do arquivo, a partir da ficha do objeto (sem a imagem). */
    fun parseObjectName(raw: ByteArray): Pair<Boolean, String>? = try {
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val folder = b.getShort(4).toInt() and 0xFFFF == 0x3001
        b.position(52)
        readString(b).takeIf { it.isNotEmpty() }?.let { folder to it }
    } catch (_: RuntimeException) {
        null
    }

    fun parseNikonEvents(raw: ByteArray): List<PtpEvent> {
        if (raw.size < 2) return emptyList()
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        val count = b.short.toInt() and 0xFFFF
        if (count > (raw.size - 2) / 6) return emptyList()
        return List(count) { PtpEvent(b.short.toInt() and 0xFFFF, b.int) }
    }

    fun parseProperty(raw: ByteArray): PtpProperty? = try {
        val b = ByteBuffer.wrap(raw).order(ByteOrder.LITTLE_ENDIAN)
        b.short
        val type = b.short.toInt() and 0xFFFF
        if (sizeOf(type) == null) null
        else {
            val writable = b.get().toInt() == 1
            readValue(b, type)
            val current = readValue(b, type)
            var max: Int? = null
            if (b.remaining() > 0 && b.get().toInt() == 1) {
                readValue(b, type)
                max = readValue(b, type)
            }
            PtpProperty(type, writable, current, max)
        }
    } catch (_: RuntimeException) {
        null
    }

    private fun sizeOf(type: Int): Int? = when (type) {
        1, 2 -> 1
        3, 4 -> 2
        5, 6 -> 4
        else -> null
    }

    private fun readValue(b: ByteBuffer, type: Int): Int = when (sizeOf(type)) {
        1 -> b.get().toInt() and 0xFF
        2 -> b.short.toInt() and 0xFFFF
        else -> b.int
    }

    private fun readU16Array(b: ByteBuffer): Set<Int> {
        val n = b.int
        require(n in 0..b.remaining() / 2)
        return (0 until n).mapTo(LinkedHashSet()) { b.short.toInt() and 0xFFFF }
    }

    private fun readString(b: ByteBuffer): String {
        val n = b.get().toInt() and 0xFF
        val sb = StringBuilder()
        repeat(n) {
            val c = b.short.toInt() and 0xFFFF
            if (c != 0) sb.append(c.toChar())
        }
        return sb.toString()
    }
}
