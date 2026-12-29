package com.fototrigger.nikon

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.Process
import androidx.core.content.ContextCompat

/**
 * Disparo pela saída P2 (ou adaptador USB-C para P2): toca um tom enquanto o botão está apertado.
 * O som fica sempre aberto, em silêncio, para o tom sair rápido.
 * Usar só na thread da tela; os retornos também chegam nela.
 */
class P2AudioController(
    private val context: Context,
    private val onState: (connected: Boolean, status: String) -> Unit,
    private val onPress: () -> Unit
) : TriggerLink {

    private companion object {
        val OUTPUTS = listOf(
            AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_WIRED_HEADSET,
            AudioDeviceInfo.TYPE_LINE_ANALOG,
            AudioDeviceInfo.TYPE_USB_HEADSET,
            AudioDeviceInfo.TYPE_USB_DEVICE
        )
        const val STREAM = AudioManager.STREAM_MUSIC
    }

    private val audio = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val main = Handler(Looper.getMainLooper())

    private val attributes = AudioAttributes.Builder()
        .setUsage(AudioAttributes.USAGE_MEDIA)
        .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
        .build()

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(attributes)
        .setOnAudioFocusChangeListener({ change ->
            if (change < 0) lost("P2: outro app usou o som. Toque aqui para religar")
        }, main)
        .build()

    private var active = false
    private var session: Session? = null
    private var savedVolume: Int? = null

    private val devices = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            if (active && session == null && added.any { it.isSink && it.type in OUTPUTS }) connect()
        }

        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any { it.id == session?.deviceId }) lost("P2: cabo desconectado do celular")
        }
    }

    /** Avisa antes de o som ir para o alto-falante. */
    private val unplugged = object : BroadcastReceiver() {
        override fun onReceive(c: Context, intent: Intent) = lost("P2: cabo desconectado do celular")
    }

    init {
        audio.registerAudioDeviceCallback(devices, main)
        ContextCompat.registerReceiver(
            context, unplugged, IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY),
            ContextCompat.RECEIVER_NOT_EXPORTED
        )
    }

    override fun isConnected() = session != null

    override fun connect(manual: Boolean) {
        active = true
        if (session != null) return
        val output = findOutput()
        if (output == null) {
            onState(false, "P2: nada encaixado. Ligue o cabo da caixinha no celular")
            return
        }
        if (audio.requestAudioFocus(focus) != AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            onState(false, "P2: o som está ocupado (ligação?). Toque aqui para tentar")
            return
        }
        try {
            session = Session(output).also { it.start() }
        } catch (e: Exception) {
            audio.abandonAudioFocusRequest(focus)
            onState(false, "P2: o celular não abriu o som. Toque aqui para tentar")
            return
        }
        val loud = maxVolume()
        onState(true, if (loud) "P2 OK: ${kind(output)}, volume no máximo" else "P2 ligado, mas o volume está baixo. Aumente tudo")
    }

    override fun press() {
        val s = session ?: return
        if (s.pressed) return
        maxVolume()
        s.pressed = true
        onPress()
    }

    override fun release() {
        session?.pressed = false
    }

    override fun disconnect() {
        active = false
        close()
        onState(false, "P2: desligado. Toque aqui para ligar")
    }

    override fun shutdown() {
        active = false
        close()
        audio.unregisterAudioDeviceCallback(devices)
        try { context.unregisterReceiver(unplugged) } catch (_: IllegalArgumentException) {}
    }

    /** Para o relatório: o que o celular enxerga de saída de som. */
    fun describe(): String {
        val list = audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in OUTPUTS }.joinToString { kind(it) }.ifEmpty { "nada" }
        return "$list, volume ${audio.getStreamVolume(STREAM)}/${audio.getStreamMaxVolume(STREAM)}, ligado=${isConnected()}"
    }

    // ---- interno ----

    private fun findOutput(): AudioDeviceInfo? =
        audio.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .filter { it.type in OUTPUTS }
            .minByOrNull { OUTPUTS.indexOf(it.type) }

    private fun kind(d: AudioDeviceInfo) = when (d.type) {
        AudioDeviceInfo.TYPE_USB_HEADSET, AudioDeviceInfo.TYPE_USB_DEVICE -> "adaptador USB-C"
        else -> "cabo no P2"
    }

    private fun maxVolume(): Boolean {
        val max = audio.getStreamMaxVolume(STREAM)
        val now = audio.getStreamVolume(STREAM)
        if (now < max) {
            if (savedVolume == null) savedVolume = now
            try { audio.setStreamVolume(STREAM, max, 0) } catch (_: SecurityException) {}
        }
        return audio.getStreamVolume(STREAM) >= max
    }

    private fun lost(status: String) {
        if (session == null) return
        close()
        onState(false, status)
    }

    private fun close() {
        val s = session ?: return
        session = null
        s.finish()
        audio.abandonAudioFocusRequest(focus)
        savedVolume?.let { try { audio.setStreamVolume(STREAM, it, 0) } catch (_: SecurityException) {} }
        savedVolume = null
    }

    /** Uma saída de som aberta, com a própria thread. */
    private inner class Session(output: AudioDeviceInfo) : Thread("p2-tone") {
        val deviceId = output.id
        @Volatile var pressed = false
        @Volatile private var running = true

        private val rate = AudioTrack.getNativeOutputSampleRate(STREAM).coerceIn(44100, 48000)
        private val track: AudioTrack

        init {
            val min = AudioTrack.getMinBufferSize(rate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            check(min > 0) { "formato de som recusado" }
            track = AudioTrack.Builder()
                .setAudioAttributes(attributes)
                .setAudioFormat(
                    AudioFormat.Builder().setSampleRate(rate)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT).build()
                )
                .setPerformanceMode(AudioTrack.PERFORMANCE_MODE_LOW_LATENCY)
                .setTransferMode(AudioTrack.MODE_STREAM)
                .setBufferSizeInBytes(min)
                .build()
            if (track.state != AudioTrack.STATE_INITIALIZED || !track.setPreferredDevice(output)) {
                track.release()
                error("saída de som recusada")
            }
        }

        override fun run() {
            Process.setThreadPriority(Process.THREAD_PRIORITY_URGENT_AUDIO)
            val tone = ToneSource(rate)
            val chunk = ShortArray(rate / 200 * 2)   // 5 ms
            var failed = false
            try {
                track.play()
                while (running) {
                    tone.fill(chunk, pressed)
                    if (track.write(chunk, 0, chunk.size) < 0) {
                        failed = running
                        break
                    }
                }
            } catch (_: IllegalStateException) {
                failed = running
            } finally {
                try { track.pause(); track.flush() } catch (_: IllegalStateException) {}
                track.release()
            }
            if (failed) main.post { if (session === this) lost("P2: o som parou. Toque aqui para religar") }
        }

        fun finish() {
            pressed = false
            running = false
        }
    }
}
