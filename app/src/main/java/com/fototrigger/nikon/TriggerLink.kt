package com.fototrigger.nikon

/** Por onde o app aperta o botão da câmera. */
enum class TriggerMode(val shortName: String, val title: String, val explanation: String) {
    USB(
        "USB", "CABO USB",
        "Celular ligado na Nikon pelo cabo USB. O app conversa direto com a câmera."
    ),
    P2(
        "P2", "CABO P2",
        "Celular ligado na caixinha SHEREX pelo P2, e a caixinha na Nikon pelo cabo de 10 pinos."
    ),
    WIFI(
        "Wi-Fi", "WI-FI (EM BREVE)",
        "Sem cabo, para a Z6III. Ainda não está pronto."
    );

    val available get() = this != WIFI

    companion object {
        /** Null: a pessoa ainda não escolheu (ou a escolha guardada não funciona mais). */
        fun fromSaved(name: String?): TriggerMode? = entries.firstOrNull { it.name == name && it.available }
    }
}

/** O que todo caminho de disparo sabe fazer. */
interface TriggerLink {
    fun isConnected(): Boolean

    /** Liga este caminho. [manual]: a pessoa tocou no botão. */
    fun connect(manual: Boolean = false)
    fun disconnect()

    /** Aperta o botão da câmera e mantém apertado até [release]. */
    fun press()
    fun release()
    fun shutdown()
}
