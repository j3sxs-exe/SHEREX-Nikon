package com.fototrigger.nikon

import kotlin.math.abs

/** Acha o assunto: quem está mais no meio da área, tirando quem é claramente fundo. */
object SubjectPicker {
    /** Quem tem menos que esta fração da altura da pessoa da frente é fundo. */
    const val BACKGROUND_RATIO = 0.45f

    private const val SIZE_WEIGHT = 0.25f
    private const val CENTER_WEIGHT = 0.75f
    private const val KEEP_BONUS = 0.05f
    private const val EDGE = 0.01f

    /** [subjects] em ordem de importância; [background] nunca dispara. */
    class Pick(val subjects: List<MultiBoxSmoother.PredictedBox>, val background: List<MultiBoxSmoother.PredictedBox>)

    fun pick(people: List<MultiBoxSmoother.PredictedBox>, zoneLeft: Float, zoneRight: Float, currentId: Int): Pick {
        if (people.isEmpty()) return Pick(emptyList(), emptyList())
        val center = (zoneLeft + zoneRight) * 0.5f
        val halfWidth = ((zoneRight - zoneLeft) * 0.5f).coerceAtLeast(0.01f)
        // Quem está fora da área, cortado na lateral ou surgiu agora não serve de régua.
        val front = people
            .filter { it.hitCount >= 2 && it.box.anchorX in zoneLeft..zoneRight && it.box.left > EDGE && it.box.right < 1f - EDGE }
            .maxOfOrNull { height(it) } ?: 0f
        val (subjects, background) = people.partition { height(it) >= front * BACKGROUND_RATIO }
        val tallest = people.maxOf { height(it) }.coerceAtLeast(0.01f)
        fun score(p: MultiBoxSmoother.PredictedBox): Float {
            val centrality = 1f - (abs(p.box.anchorX - center) / halfWidth).coerceAtMost(1f)
            val keep = if (p.trackId == currentId) KEEP_BONUS else 0f
            return height(p) / tallest * SIZE_WEIGHT + centrality * CENTER_WEIGHT + keep
        }
        return Pick(subjects.sortedByDescending(::score), background.sortedByDescending(::score))
    }

    private fun height(p: MultiBoxSmoother.PredictedBox) = p.box.bottom - p.box.top
}