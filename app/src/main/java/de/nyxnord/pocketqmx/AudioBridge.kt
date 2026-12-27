package de.nyxnord.pocketqmx

import android.annotation.SuppressLint
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioDeviceCallback
import android.media.AudioDeviceInfo
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Build
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.roundToInt

/**
 * Bridges audio between the QMX's USB sound card and the phone:
 *  - receive: QMX USB audio in  -> phone speaker / headphones
 *  - transmit: phone mic         -> QMX USB audio out (QMX SSB source "USB", CAT SS0;)
 *
 * Android normally routes everything to a USB sound card once one is attached,
 * so each stream is pinned to its device with setPreferredDevice().
 * Only one AudioRecord runs at a time: the radio while receiving, the mic while transmitting.
 */
class AudioBridge(context: Context) {

    data class Dev(val id: Int, val name: String)

    data class State(
        val running: Boolean = false,
        val radioFound: Boolean = false,
        val radioName: String = "",
        val outputs: List<Dev> = emptyList(),
        val mics: List<Dev> = emptyList(),
        val rxLevel: Float = 0f,
        val micLevel: Float = 0f,
        val transmitting: Boolean = false,
        val error: String? = null,
        val outputSel: Int = -1,
        val micSel: Int = -1,
    )

    private val am = context.getSystemService(AudioManager::class.java)
    private val _state = MutableStateFlow(State())
    val state: StateFlow<State> = _state.asStateFlow()

    @Volatile var outputId: Int = -1
    @Volatile var micId: Int = -1
    @Volatile var rxGain: Float = 1f
    @Volatile var micGain: Float = 1f

    /** One per audio thread: stop() flips [on] and moves on; the old thread winds itself down. */
    private class Run { @Volatile var on = true }

    @Volatile private var wantTx = false
    @Volatile private var run: Run? = null

    /** Bumped whenever a USB audio device goes away, so the audio thread drops its streams at once. */
    @Volatile private var usbRemovals = 0

    private val deviceCallback = object : AudioDeviceCallback() {
        override fun onAudioDevicesAdded(added: Array<out AudioDeviceInfo>) {
            // Like the rest of Android: when headphones or a Bluetooth headset connect, play the
            // radio there (and where music goes anyway, so the two don't fight over the route).
            added.firstOrNull { it.isSink && it.type in PERSONAL_OUTPUTS }?.let { outputId = it.id }
            refreshDevices()
        }
        override fun onAudioDevicesRemoved(removed: Array<out AudioDeviceInfo>) {
            if (removed.any(::isUsb)) usbRemovals++
            refreshDevices()
        }
    }

    init {
        am.registerAudioDeviceCallback(deviceCallback, null)
        refreshDevices()
    }

    fun release() {
        stop()
        am.unregisterAudioDeviceCallback(deviceCallback)
    }

    // ------------------------------------------------------------ devices

    private fun isUsb(d: AudioDeviceInfo) = d.type == AudioDeviceInfo.TYPE_USB_DEVICE ||
        d.type == AudioDeviceInfo.TYPE_USB_HEADSET || d.type == AudioDeviceInfo.TYPE_USB_ACCESSORY

    private fun radioIn() = am.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull(::isUsb)
    private fun radioOut() = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull(::isUsb)

    private fun label(d: AudioDeviceInfo): String = when (d.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Phone speaker"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "Phone earpiece"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "Phone microphone" + (if (Build.VERSION.SDK_INT >= 28) d.address.takeIf { it.isNotBlank() }?.let { " ($it)" } ?: "" else "")
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Wired headset"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "Wired headphones"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth: ${d.productName}"
        AudioDeviceInfo.TYPE_BLE_HEADSET, AudioDeviceInfo.TYPE_BLE_SPEAKER -> "Bluetooth LE: ${d.productName}"
        else -> d.productName.toString()
    }

    fun refreshDevices() {
        val outs = am.getDevices(AudioManager.GET_DEVICES_OUTPUTS).filter {
            it.type in listOf(
                AudioDeviceInfo.TYPE_BUILTIN_SPEAKER, AudioDeviceInfo.TYPE_BUILTIN_EARPIECE,
                AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
                AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
                AudioDeviceInfo.TYPE_BLE_SPEAKER,
            )
        }.map { Dev(it.id, label(it)) }
        val mics = am.getDevices(AudioManager.GET_DEVICES_INPUTS).filter {
            it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC || it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET
        }.map { Dev(it.id, label(it)) }.distinctBy { it.name }
        val radio = radioIn()
        _state.update {
            it.copy(
                outputs = outs, mics = mics,
                radioFound = radio != null && radioOut() != null,
                radioName = radio?.productName?.toString() ?: "",
            )
        }
        if (outs.none { it.id == outputId }) outputId = outs.firstOrNull()?.id ?: -1
        if (mics.none { it.id == micId }) micId = mics.firstOrNull()?.id ?: -1
        _state.update { it.copy(outputSel = outputId, micSel = micId) }
    }

    private fun device(id: Int, inputs: Boolean) =
        am.getDevices(if (inputs) AudioManager.GET_DEVICES_INPUTS else AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.id == id }

    // ------------------------------------------------------------ control

    // Audio focus: while radio audio is on, other media (e.g. Bluetooth music) pauses, so the two
    // don't fight over the media route. While transmitting, focus is exclusive so nothing else
    // can play into the audio that goes to the radio.
    private val focusListener = AudioManager.OnAudioFocusChangeListener { }
    private fun focusRequest(gain: Int) = AudioFocusRequest.Builder(gain)
        .setAudioAttributes(
            AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
        )
        .setOnAudioFocusChangeListener(focusListener)
        .build()
    private val rxFocus = focusRequest(AudioManager.AUDIOFOCUS_GAIN)
    private val txFocus = focusRequest(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_EXCLUSIVE)

    fun start() {
        if (run?.on == true) return
        am.requestAudioFocus(rxFocus)
        val r = Run().also { run = it }
        Thread({ loop(r) }, "qmx-audio").apply { priority = Thread.MAX_PRIORITY; start() }
    }

    /** Never blocks (called from the main thread); the audio thread releases its streams on its own. */
    fun stop() {
        run?.on = false
        run = null
        wantTx = false
        am.abandonAudioFocusRequest(txFocus)
        am.abandonAudioFocusRequest(rxFocus)
        _state.update { it.copy(running = false, transmitting = false, rxLevel = 0f, micLevel = 0f) }
    }

    /** Switch between listening to the radio and feeding the mic to the radio. */
    fun setTransmit(on: Boolean) {
        if (on && run?.on == true) am.requestAudioFocus(txFocus) else am.abandonAudioFocusRequest(txFocus)
        wantTx = on
    }

    // ------------------------------------------------------------ audio thread

    private fun track(dev: AudioDeviceInfo?, usage: Int): AudioTrack {
        val min = AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder().setUsage(usage)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH).build()
            )
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setBufferSizeInBytes(max(min, FRAME * 2 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            // No PERFORMANCE_MODE_LOW_LATENCY: the fast mixer path on USB/Bluetooth routes has been
            // seen to stall Android's audioserver (watchdog abort) while routes change. 10 ms is not needed.
            .build().also { t -> dev?.let { t.preferredDevice = it }; t.play() }
    }

    @SuppressLint("MissingPermission") // checked by the caller before start()
    private fun record(dev: AudioDeviceInfo?): AudioRecord {
        val min = AudioRecord.getMinBufferSize(RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
        return AudioRecord.Builder()
            .setAudioSource(MediaRecorder.AudioSource.MIC)
            .setAudioFormat(
                AudioFormat.Builder().setSampleRate(RATE).setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
            )
            .setBufferSizeInBytes(max(min, FRAME * 2 * 4))
            .build().also { r ->
                dev?.let { r.preferredDevice = it }
                r.startRecording()
            }
    }

    /**
     * When the QMX disappears, Android silently re-routes a stream whose preferred device is
     * gone to the default device: capture falls back to the phone mic and playback to the
     * speaker. Played back, that is a mic -> speaker feedback loop (howling). So streams are
     * only used while they are actually routed to a USB device, and are dropped otherwise.
     */
    private fun loop(r: Run) {
        var speaker: AudioTrack? = null
        var toRadio: AudioTrack? = null
        var rec: AudioRecord? = null
        var recIsMic = false
        var speakerId = -1
        var seenRemovals = usbRemovals
        var frames = 0
        var failStreak = 0
        var speakerPausedForTx = false
        val buf = ShortArray(FRAME)

        // After a failure, wait longer each time (0.5 s .. 5 s). Re-creating streams in a tight loop
        // while the audio system is busy or restarting only makes things worse.
        fun backoff() {
            Thread.sleep(minOf(5000L, 500L shl minOf(failStreak, 4)))
            failStreak++
        }

        fun closeRec() { runCatching { rec?.stop() }; rec?.release(); rec = null }
        fun closeToRadio() { runCatching { toRadio?.stop() }; toRadio?.release(); toRadio = null }
        fun silenceSpeaker() { runCatching { speaker?.pause(); speaker?.flush() } }
        fun radioLost() {
            closeToRadio()
            if (!recIsMic) closeRec()
            silenceSpeaker()
            _state.update {
                it.copy(error = "QMX sound card disconnected, waiting for it…", rxLevel = 0f, micLevel = 0f)
            }
        }
        // routedDevice is null until the stream is actually running; only a non-USB route is bad.
        fun routedAway(d: AudioDeviceInfo?) = d != null && !isUsb(d)

        // Drop every stream so the next iteration starts from scratch.
        fun resetStreams() {
            closeRec(); closeToRadio()
            runCatching { speaker?.stop() }; speaker?.release(); speaker = null
        }

        try {
            _state.update { it.copy(running = true, error = null) }
            while (r.on) {
                // One failure (device busy right after a replug, AudioTrack/AudioRecord init error)
                // must not end the bridge while the UI still says "on": reset and retry.
                try {
                    if (usbRemovals != seenRemovals) {
                        seenRemovals = usbRemovals
                        radioLost()
                    }
                    val tx = wantTx
                    // (Re)open the capture side when switching RX <-> TX or after the radio came back.
                    if (rec == null || recIsMic != tx) {
                        closeRec()
                        // Never open a stream without a concrete device: Android would fall back to the
                        // default route, which prefers an attached USB device (mic -> radio feedback loop).
                        val src = if (tx) device(micId, true) else radioIn()
                        if (src == null) {
                            _state.update {
                                if (tx) it.copy(error = "No microphone selected")
                                else it.copy(error = "QMX sound card not found", radioFound = false)
                            }
                            Thread.sleep(500); continue
                        }
                        rec = record(src)
                        recIsMic = tx
                        _state.update { it.copy(transmitting = tx, error = null) }
                    }
                    if (tx && toRadio == null) {
                        val out = radioOut()
                        if (out == null) {
                            _state.update { it.copy(error = "QMX sound card not found") }
                            Thread.sleep(200); continue
                        }
                        toRadio = track(out, AudioAttributes.USAGE_MEDIA)
                    }
                    // Don't keep a stream pinned to the QMX between overs: other media could follow
                    // that route to the radio and be transmitted on the next PTT.
                    if (!tx && toRadio != null) closeToRadio()
                    if (!tx && (speaker == null || speakerId != outputId)) {
                        val outDev = device(outputId, false)
                        if (outDev == null) {
                            _state.update { it.copy(error = "No audio output selected") }
                            Thread.sleep(500); continue
                        }
                        speaker?.run { stop(); release() }
                        speakerId = outputId
                        speaker = track(outDev, AudioAttributes.USAGE_MEDIA)
                    }

                    val n = rec!!.read(buf, 0, buf.size)
                    if (n <= 0) {
                        // Read error: the device most likely went away.
                        if (!tx) radioLost() else closeRec()
                        backoff(); continue
                    }

                    // Every 50 ms, make sure the streams still go where we think they go.
                    if (frames++ % 5 == 0) {
                        if (!tx && routedAway(rec!!.routedDevice)) { radioLost(); backoff(); continue }
                        if (tx && routedAway(toRadio?.routedDevice)) { radioLost(); backoff(); continue }
                    }

                    val gain = if (tx) micGain else rxGain
                    var peak = 0
                    for (i in 0 until n) {
                        val v = (buf[i] * gain).roundToInt().coerceIn(-32768, 32767)
                        buf[i] = v.toShort()
                        peak = max(peak, abs(v))
                    }
                    val level = peak / 32768f
                    if (tx) {
                        // Pause the speaker stream while transmitting rather than letting it starve.
                        if (!speakerPausedForTx) { silenceSpeaker(); speakerPausedForTx = true }
                        val w = toRadio?.write(buf, 0, n) ?: 0
                        if (w < 0) throw IllegalStateException("radio output stream failed ($w)")
                        _state.update { it.copy(micLevel = level, rxLevel = 0f) }
                    } else {
                        speakerPausedForTx = false
                        speaker?.let { sp ->
                            if (sp.playState != AudioTrack.PLAYSTATE_PLAYING) sp.play()
                            val w = sp.write(buf, 0, n)
                            // e.g. ERROR_DEAD_OBJECT after the audio system restarted: rebuild the streams.
                            if (w < 0) throw IllegalStateException("speaker stream failed ($w)")
                        }
                        _state.update { it.copy(rxLevel = level, micLevel = 0f) }
                    }
                    failStreak = 0
                } catch (e: Exception) {
                    resetStreams()
                    _state.update { it.copy(error = "Audio error: ${e.message ?: e}. Retrying…", rxLevel = 0f, micLevel = 0f) }
                    backoff()
                }
            }
        } catch (e: Exception) {
            _state.update { it.copy(error = e.message ?: e.toString()) }
        } finally {
            closeRec()
            runCatching { speaker?.stop() }; speaker?.release()
            closeToRadio()
            // A newer thread may already have started: do not overwrite its state.
            if (run == null || run === r) {
                _state.update { it.copy(running = false, transmitting = false, rxLevel = 0f, micLevel = 0f) }
            }
        }
    }

    companion object {
        private val PERSONAL_OUTPUTS = setOf(
            AudioDeviceInfo.TYPE_WIRED_HEADSET, AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            AudioDeviceInfo.TYPE_BLUETOOTH_A2DP, AudioDeviceInfo.TYPE_BLE_HEADSET,
            AudioDeviceInfo.TYPE_BLE_SPEAKER,
        )
        const val RATE = 48_000
        const val FRAME = 480 // 10 ms
    }
}
