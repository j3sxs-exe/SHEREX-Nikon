package com.fototrigger.nikon

import kotlin.math.PI
import kotlin.math.sin

/** Som que a caixinha P2 entende: tom contínuo = botão apertado, silêncio = botão solto. */
class ToneSource(private val sampleRate: Int, private val frequency: Int = FREQUENCY) {
    companion object {
        const val FREQUENCY = 2000
        const val AMPLITUDE = 31000
    }

    private var position = 0L

    /** Preenche [out] em estéreo, igual nos dois lados. O tom continua de onde parou, sem falhas. */
    fun fill(out: ShortArray, pressed: Boolean) {
        if (!pressed) {
            position = 0
            out.fill(0)
            return
        }
        for (frame in 0 until out.size / 2) {
            val cycle = (position * frequency % sampleRate).toDouble() / sampleRate
            val value = (AMPLITUDE * sin(2 * PI * cycle)).toInt().toShort()
            out[frame * 2] = value
            out[frame * 2 + 1] = value
            position++
        }
    }
}
