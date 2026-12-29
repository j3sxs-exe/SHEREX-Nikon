package com.fototrigger.nikon

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class SubjectPickerTest {
    private fun person(id: Int, x: Float, height: Float, hits: Int = 5) = MultiBoxSmoother.PredictedBox(
        id, NormalizedBox(x - height * 0.2f, 0.9f - height, x + height * 0.2f, 0.9f), true, hits
    )
    private fun pick(vararg p: MultiBoxSmoother.PredictedBox, current: Int = -1) = SubjectPicker.pick(p.toList(), 0.28f, 0.72f, current)

    @Test fun `quem esta na frente vence quem esta no centro ao fundo`() {
        val r = pick(person(1, 0.5f, 0.2f), person(2, 0.3f, 0.6f))
        assertEquals(listOf(2), r.subjects.map { it.trackId })
        assertEquals(listOf(1), r.background.map { it.trackId })
    }

    @Test fun `corredores do mesmo grupo continuam todos valendo`() {
        assertEquals(3, pick(person(1, 0.3f, 0.5f), person(2, 0.5f, 0.45f), person(3, 0.7f, 0.35f)).subjects.size)
    }

    @Test fun `entre os da frente vence o mais no meio da area, mesmo menor`() {
        assertEquals(1, pick(person(1, 0.52f, 0.4f), person(2, 0.68f, 0.52f)).subjects.first().trackId)
    }

    @Test fun `o assunto muda quando outro chega ao meio`() {
        assertEquals(1, pick(person(1, 0.50f, 0.4f), person(2, 0.62f, 0.45f), current = 2).subjects.first().trackId)
    }

    @Test fun `atleta grande fora da area nao apaga quem esta no meio`() {
        assertEquals(listOf(1), pick(person(1, 0.5f, 0.2f), person(2, 0.85f, 0.6f)).subjects.take(1).map { it.trackId })
    }

    @Test fun `na multidao o mais central entra em primeiro`() {
        val crowd = (1..8).map { person(it, 0.3f + it * 0.02f, 0.4f) } + person(99, 0.5f, 0.4f)
        assertEquals(99, SubjectPicker.pick(crowd, 0.28f, 0.72f, -1).subjects.first().trackId)
    }
    @Test fun `tamanhos parecidos mantem o assunto atual`() {
        assertEquals(2, pick(person(1, 0.5f, 0.51f), person(2, 0.51f, 0.5f), current = 2).subjects.first().trackId)
    }

    @Test fun `pessoa longe sozinha ainda dispara`() {
        assertEquals(1, pick(person(1, 0.5f, 0.08f)).subjects.size)
    }

    @Test fun `espectador cortado na lateral ou caixa que piscou nao bloqueiam o corredor`() {
        assertTrue(pick(person(1, 0.05f, 0.8f), person(2, 0.5f, 0.3f)).subjects.any { it.trackId == 2 })
        assertTrue(pick(person(1, 0.4f, 0.8f, hits = 1), person(2, 0.5f, 0.3f)).subjects.any { it.trackId == 2 })
    }
}