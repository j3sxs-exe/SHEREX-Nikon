package com.fototrigger.nikon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class ToneSourceTest {

    private fun left(b: ShortArray) = b.filterIndexed { i, _ -> i % 2 == 0 }.map { it.toInt() }

    @Test fun soltoEhSilencioTotal() {
        val b = ShortArray(480) { 99 }
        ToneSource(48000).fill(b, pressed = false)
        assertTrue(b.all { it.toInt() == 0 })
    }

    @Test fun apertadoTocaForteEIgualNosDoisLados() {
        val b = ShortArray(960)
        ToneSource(48000).fill(b, pressed = true)
        assertTrue(b.maxOf { it.toInt() } > 30000)
        for (i in b.indices step 2) assertEquals(b[i], b[i + 1])
    }

    @Test fun tomTem2000CiclosPorSegundo() {
        for (rate in listOf(44100, 48000)) {
            val b = ShortArray(rate * 2)
            ToneSource(rate).fill(b, pressed = true)
            val cycles = left(b).zipWithNext().count { (a, c) -> a < 0 && c >= 0 }
            assertTrue("$rate: $cycles", cycles in 1998..2001)
        }
    }

    @Test fun naoFalhaEntreUmPedacoEOutro() {
        val whole = ShortArray(4410 * 2)
        ToneSource(44100).fill(whole, pressed = true)
        val source = ToneSource(44100)
        val parts = ArrayList<Short>()
        repeat(20) { parts.addAll(ShortArray(442).also { source.fill(it, true) }.toList()) }
        assertEquals(whole.toList().take(parts.size), parts.take(whole.size))
    }

    @Test fun soltarNoMeioCalaNoPedacoSeguinte() {
        val source = ToneSource(48000)
        val b = ShortArray(480)
        source.fill(b, pressed = true)
        source.fill(b, pressed = false)
        assertTrue(b.all { it.toInt() == 0 })
    }

    @Test fun escolhaGuardada() {
        assertEquals(TriggerMode.USB, TriggerMode.fromSaved("USB"))
        assertEquals(TriggerMode.P2, TriggerMode.fromSaved("P2"))
        assertNull(TriggerMode.fromSaved("WIFI"))
        assertNull(TriggerMode.fromSaved(null))
    }
}
