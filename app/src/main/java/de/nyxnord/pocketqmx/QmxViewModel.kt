package de.nyxnord.pocketqmx

import android.app.Application
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.hardware.usb.UsbConstants
import android.hardware.usb.UsbDevice
import android.hardware.usb.UsbManager
import androidx.core.content.ContextCompat
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialDriver
import com.hoho.android.usbserial.driver.UsbSerialPort
import com.hoho.android.usbserial.driver.UsbSerialProber
import com.hoho.android.usbserial.util.SerialInputOutputManager
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.TimeZone

data class RadioState(
    val connected: Boolean = false,
    val status: String = "Plug in your QMX with a USB-C OTG cable",
    val deviceName: String = "",
    val firmware: String = "",
    val freqA: Long = 0,
    val freqB: Long = 0,
    val opFreq: Long = 0,
    val mode: Int = 0,
    val tx: Boolean = false,
    val rxVfo: Int = 0,
    val split: Boolean = false,
    val ritOn: Boolean = false,
    val ritHz: Int = 0,
    val sMeterDb: Int? = null,
    val powerW: Double? = null,
    val swr: Double? = null,
    val afGainQdb: Int? = null,
    val rfGainDb: Int? = null,
    val wpm: Int? = null,
    val swrLocked: Boolean = false,
    val lcd: String = "",
    val cwDecoded: String = "",
    val tuning: Boolean = false,
    val ptt: Boolean = false,
) {
    /** Parsed from the VN reply; null until it arrives or if the format is unknown. */
    val firmwareVersion get() = Cat.parseFirmware(firmware)
    val firmwareTooOld get() = firmwareVersion?.let { it < Cat.MIN_FIRMWARE } == true
    val vfoB get() = rxVfo == 1 && !split
    val activeFreq get() = if (vfoB) freqB else freqA
}

/** [id] is unique and increasing, so the UI can follow the log even when it is capped. */
data class LogLine(val id: Long, val out: Boolean, val text: String)

data class SweepState(
    val running: Boolean = false,
    val band: BandPlan.Range? = null,
    val targetHz: Long = 0,
    val total: Int = 0,
    val points: List<Antenna.Point> = emptyList(),
    val message: String? = null,
    val verdict: Antenna.Verdict? = null,
)

class QmxViewModel(app: Application) : AndroidViewModel(app) {

    private val usb = app.getSystemService(UsbManager::class.java)
    private val prefs = app.getSharedPreferences("qmx", Context.MODE_PRIVATE)

    private val _state = MutableStateFlow(RadioState())
    val state: StateFlow<RadioState> = _state.asStateFlow()

    private val _log = MutableStateFlow<List<LogLine>>(emptyList())
    val log: StateFlow<List<LogLine>> = _log.asStateFlow()

    val stepHz = MutableStateFlow(prefs.getLong("step", 100))
    val ts480KyCompat = MutableStateFlow(prefs.getBoolean("kycompat", false))
    val catWatchdog = MutableStateFlow(prefs.getBoolean("watchdog", true))
    val cwDecoder = MutableStateFlow(prefs.getBoolean("decoder", true))
    val showLcd = MutableStateFlow(prefs.getBoolean("lcd", true))
    val bandWarning = MutableStateFlow(prefs.getBoolean("bandwarn", true))
    val keepScreenOn = MutableStateFlow(prefs.getBoolean("keepon", true))
    val licence = MutableStateFlow(
        runCatching { BandPlan.LicenceClass.valueOf(prefs.getString("licence", "A")!!) }.getOrDefault(BandPlan.LicenceClass.A)
    )
    // Phone audio bridge (QMX USB sound card <-> phone speaker / mic)
    val audio = AudioBridge(app).apply {
        rxGain = prefs.getFloat("rxgain", 1f)
        micGain = prefs.getFloat("micgain", 1f)
    }
    val audioOn = MutableStateFlow(false)
    /** Audio was on when the radio disconnected: switch it back on when the radio reconnects. */
    private var resumeAudioOnConnect = false
    /** Runs while the audio service is kept alive, without audio, for a radio that may come back. */
    private var audioHold: Job? = null
    val phoneMicTx = MutableStateFlow(prefs.getBoolean("phonemic", true))
    val rxGain = MutableStateFlow(audio.rxGain)
    val micGain = MutableStateFlow(audio.micGain)

    val memories = MutableStateFlow(
        (0 until 4).map { prefs.getString("mem$it", DEFAULT_MEMS[it]) ?: "" }
    )

    @Volatile private var port: UsbSerialPort? = null
    private var ioManager: SerialInputOutputManager? = null
    /** deviceName of the UsbDevice behind [port]; detach events for other devices are ignored. */
    private var openDeviceName: String? = null
    private var pollJob: Job? = null
    private val rx = Cat.FrameBuffer()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val writer = Dispatchers.IO.limitedParallelism(1)

    // Tuning: conflate knob movement so the radio sees at most ~25 FA/FB commands/s.
    private val freqChannel = Channel<Long>(Channel.CONFLATED)
    @Volatile private var lastUserTune = 0L
    @Volatile private var lastUserCmd = 0L
    @Volatile private var lastRawPrefix: String? = null
    /** The TUNE button is keying the radio (as opposed to a sweep, which also sets state.tuning). */
    private var tuneHeld = false
    /** The app started a transmission that has no button to release (CW text, raw command). */
    private var appKeyed = false

    /** Radio settings the app has changed, and how to put them back. */
    private val overrides = RadioOverrides()

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.usbDevice() ?: return
            when (intent.action) {
                ACTION_USB_PERMISSION ->
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) open(device)
                    else setStatus("USB permission denied")
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (_state.value.connected && isSameUsbDevice(openDeviceName, device.deviceName))
                        disconnect("QMX unplugged", holdAudio = true)
            }
        }
    }

    init {
        val filter = IntentFilter().apply {
            addAction(ACTION_USB_PERMISSION)
            addAction(UsbManager.ACTION_USB_DEVICE_DETACHED)
        }
        ContextCompat.registerReceiver(app, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        viewModelScope.launch(Dispatchers.IO) { freqSender() }
        viewModelScope.launch { AudioService.stopEvents.collect { userSetAudio(false) } }
        // Keep the background notification showing the current frequency and mode.
        viewModelScope.launch {
            var last = ""
            state.collect { s ->
                val text = notificationText(s)
                if (audioOn.value && text != last) { last = text; AudioService.update(getApplication(), text) }
            }
        }
    }

    override fun onCleared() {
        getApplication<Application>().unregisterReceiver(receiver)
        disconnect("Closed")
        audio.release()
        AudioService.stop(getApplication())   // also covers the case where audio was already off
    }

    // ---------------------------------------------------------------- connection

    private fun findDriver(device: UsbDevice? = null): UsbSerialDriver? {
        val devices = device?.let { listOf(it) } ?: usb.deviceList.values.toList()
        // Prefer known drivers, then any device exposing a CDC ACM interface (the QMX does).
        UsbSerialProber.getDefaultProber().let { p ->
            devices.firstNotNullOfOrNull { p.probeDevice(it) }?.let { return it }
        }
        return devices.firstOrNull { d ->
            (0 until d.interfaceCount).any { d.getInterface(it).interfaceClass == UsbConstants.USB_CLASS_COMM }
        }?.let { CdcAcmSerialDriver(it) }
    }

    fun connect(device: UsbDevice? = null) {
        if (_state.value.connected) return
        val driver = findDriver(device)
        if (driver == null) {
            setStatus("No QMX found. Check the cable is a data (OTG) cable.")
            return
        }
        if (!usb.hasPermission(driver.device)) {
            val app = getApplication<Application>()
            val pi = PendingIntent.getBroadcast(
                app, 0, Intent(ACTION_USB_PERMISSION).setPackage(app.packageName), PendingIntent.FLAG_MUTABLE
            )
            setStatus("Waiting for USB permission…")
            usb.requestPermission(driver.device, pi)
            return
        }
        open(driver.device)
    }

    private fun open(device: UsbDevice) {
        if (_state.value.connected) return
        val driver = findDriver(device) ?: return setStatus("Not a serial device")
        val conn = usb.openDevice(driver.device) ?: return setStatus("Could not open USB device")
        // QMX exposes up to 3 virtual COM ports; the first one is the CAT port.
        val p = driver.ports.first()
        try {
            p.open(conn)
            p.setParameters(115200, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE)
            // QMX firmware can key CW / PTT from DTR. Keep both lines low.
            runCatching { p.dtr = false }
            runCatching { p.rts = false }
        } catch (e: Exception) {
            runCatching { p.close() }
            runCatching { conn.close() }
            return setStatus("Open failed: ${e.message}")
        }
        port = p
        openDeviceName = device.deviceName
        rx.clear()
        ioManager = SerialInputOutputManager(p, object : SerialInputOutputManager.Listener {
            override fun onNewData(data: ByteArray) = onBytes(data)
            override fun onRunError(e: Exception) {
                // Ignore errors of a connection that was already replaced by a newer one.
                viewModelScope.launch { if (port === p && _state.value.connected) disconnect("Connection lost", retry = true) }
            }
        }).also { it.start() }

        val name = listOfNotNull(device.manufacturerName, device.productName).joinToString(" ")
            .ifBlank { "USB %04X:%04X".format(device.vendorId, device.productId) }
        _state.update { RadioState(connected = true, status = "Connected", deviceName = name) }
        addLog(false, "Connected to $name")
        writeFailures = 0
        // Only reset the reconnect budget once the link has stayed up for a while.
        viewModelScope.launch { delay(10_000); if (port === p) reconnectAttempts = 0 }
        if (resumeAudioOnConnect && !audioOn.value) {
            resumeAudioOnConnect = false
            setAudio(true)
        }

        val init = overrides.connect(catWatchdog.value)
        send(init.cmd) { overrides.confirmed(init) }
        startPolling()
    }

    private var reconnectAttempts = 0

    /**
     * Close the CAT connection. [retry]: the link failed while the radio may still be plugged in,
     * so try to connect again (a few times) instead of leaving the app disconnected.
     * [holdAudio]: the radio may come back soon, so keep the audio service ready for it.
     */
    fun disconnect(reason: String = "Disconnected", retry: Boolean = false, holdAudio: Boolean = retry) {
        sweepJob?.cancel()
        // A PTT still waiting for the mic must not key the next connection.
        pttJob?.cancel()
        tuneHeld = false
        appKeyed = false
        val p = port
        pollJob?.cancel()
        pollJob = null
        // From here on queued writes are skipped; the lock waits for one already under way, so that
        // nothing (e.g. a TX) can follow the goodbye.
        port = null
        if (p != null) synchronized(writeLock) {
            val sent = runCatching { p.write(overrides.disconnectCmd().toByteArray(Charsets.US_ASCII), 200) }
            overrides.disconnected(delivered = sent.isSuccess)
        }
        ioManager?.stop()
        ioManager = null
        openDeviceName = null
        cwPacer.clear()
        while (freqChannel.tryReceive().isSuccess) { /* drop stale tuning */ }
        runCatching { p?.close() }
        _state.update { RadioState(status = reason) }
        endMicTx()
        // Audio belongs to the radio connection: stop it with it.
        if (audioOn.value) {
            resumeAudioOnConnect = true
            if (holdAudio && AudioService.running) holdAudioService() else setAudio(false)
        }
        if (retry && reconnectAttempts < 3) {
            reconnectAttempts++
            viewModelScope.launch {
                delay(1500)
                if (!_state.value.connected) {
                    _state.update { it.copy(status = "$reason. Reconnecting…") }
                    connect()
                }
            }
        } else if (!retry) {
            reconnectAttempts = 0
        }
    }

    private var started = false

    /**
     * Connects when the app starts, also when Android restores it after killing the process
     * ([restored]; the launch intent is stale then). Not when only the Activity is recreated:
     * the user may have disconnected on purpose.
     */
    fun onStart(intent: Intent?, restored: Boolean) {
        if (started) return
        started = true
        if (!restored && intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) handleIntent(intent) else connect()
    }

    /** Called from the Activity when launched by USB_DEVICE_ATTACHED. */
    fun handleIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            intent.usbDevice()?.let { connect(it) }
        }
    }

    // ---------------------------------------------------------------- I/O

    /** Writes queued but not yet done; polling skips a round while the radio is behind. */
    private val pendingWrites = java.util.concurrent.atomic.AtomicInteger(0)
    /** Consecutive failed writes. One slow moment (e.g. the QMX busy with USB audio) is not a lost link. */
    @Volatile private var writeFailures = 0

    /** Held while writing, so that disconnect() can be sure its command is the last one. */
    private val writeLock = Any()

    /** Queues [cmd]; [onWritten] runs on the writer thread once it has been written. */
    fun send(cmd: String, onWritten: (() -> Unit)? = null) {
        val p = port ?: return
        if (cmd.isEmpty()) return
        // Commands that end a transmission must get through: retry them.
        val unkeys = Cat.unkeys(cmd)
        val attempts = if (unkeys) 4 else 1
        pendingWrites.incrementAndGet()
        viewModelScope.launch(writer) {
            try {
                var error: Exception? = null
                for (i in 0 until attempts) {
                    try {
                        synchronized(writeLock) {
                            if (port !== p) return@launch
                            p.write(cmd.toByteArray(Charsets.US_ASCII), 1000)
                        }
                        error = null
                        break
                    } catch (e: Exception) {
                        error = e
                    }
                }
                if (error == null) {
                    writeFailures = 0
                    onWritten?.invoke()
                } else if (++writeFailures >= 3 || unkeys) {
                    // An unkey that did not get through may leave the radio transmitting, and polling
                    // would keep its watchdog quiet: reconnect, which starts with RX.
                    val msg = error.message
                    viewModelScope.launch {
                        if (_state.value.connected && port === p) disconnect("Lost contact with the QMX ($msg)", retry = true)
                    }
                } else {
                    viewModelScope.launch { addLog(false, "Radio did not accept a command in time, continuing") }
                }
            } finally {
                pendingWrites.decrementAndGet()
            }
        }
    }

    /** User-initiated command: pauses meter polling briefly so the reply is easy to spot. */
    private fun user(cmd: String, onWritten: (() -> Unit)? = null) {
        lastUserCmd = System.currentTimeMillis()
        send(cmd, onWritten)
    }

    private fun onBytes(data: ByteArray) {
        val frames = rx.feed(data)
        if (frames.isNotEmpty()) viewModelScope.launch { frames.forEach(::onFrame) }
    }

    private fun onFrame(f: String) {
        val raw = lastRawPrefix
        if (f == "?") {
            addLog(false, "?;  (radio rejected a command)")
            return
        }
        if (f.length < 2) return
        val cmd = f.substring(0, 2)
        val body = f.substring(2)
        if (raw != null && cmd == raw) {
            addLog(false, "$f;")
            lastRawPrefix = null
        }
        val recentlyTuned = System.currentTimeMillis() - lastUserTune < 800
        when (cmd) {
            "IF" -> Cat.parseIf(body)?.let { i ->
                _state.update {
                    var s = it.copy(
                        tx = i.tx, mode = if (it.tuning || i.mode == 8) it.mode else i.mode,
                        rxVfo = i.rxVfo, split = i.split, ritOn = i.ritOn, ritHz = i.ritHz,
                    )
                    if (!recentlyTuned) s = s.copy(opFreq = i.freq)
                    if (!i.tx && !it.tuning) s = s.copy(powerW = null, swr = null)
                    s
                }
            }
            "FA" -> if (!recentlyTuned) body.trim().toLongOrNull()?.let { v -> _state.update { it.copy(freqA = v) } }
            "FB" -> if (!recentlyTuned) body.trim().toLongOrNull()?.let { v -> _state.update { it.copy(freqB = v) } }
            "MD" -> Cat.int(body)?.let { v -> if (v != 8 && v != 0) _state.update { it.copy(mode = v) } }
            "SM" -> Cat.int(body)?.let { v -> _state.update { it.copy(sMeterDb = v) } }
            "PC" -> Cat.int(body)?.let { v -> _state.update { it.copy(powerW = v / 10.0) } }
            "SW" -> _state.update { it.copy(swr = Cat.int(body)?.let { v -> v / 100.0 }) }
            "AG" -> Cat.int(body)?.let { v -> _state.update { it.copy(afGainQdb = v) } }
            "RG" -> Cat.int(body)?.let { v -> _state.update { it.copy(rfGainDb = v) } }
            "KS" -> Cat.int(body)?.let { v -> _state.update { it.copy(wpm = v) } }
            "SR" -> _state.update { it.copy(swrLocked = body.startsWith("1")) }
            "VN" -> {
                _state.update { it.copy(firmware = body) }
                val v = Cat.parseFirmware(body)
                if (v != null && v >= Cat.MIN_FIRMWARE) send("SR;")
            }
            "KY" -> kyReplies.trySend(KyStatus(body, tbSending))
            "SS", "QB", "QC" -> overrides.onReply(cmd, body)
            "LC" -> _state.update { it.copy(lcd = body) }
            "TB" -> {
                tbSending = Cat.tbSending(body)
                if (cwDecoder.value) Cat.parseTb(body)?.let { text ->
                    _state.update { it.copy(cwDecoded = (it.cwDecoded + text).takeLast(600)) }
                }
            }
        }
    }

    private fun srSupported(s: RadioState) = s.firmwareVersion != null && !s.firmwareTooOld

    private fun startPolling() {
        pollJob?.cancel()
        pollJob = viewModelScope.launch(Dispatchers.IO) {
            var tick = 0
            while (isActive && port != null) {
                val s = _state.value
                val quiet = System.currentTimeMillis() - lastUserCmd < 400
                if (!quiet && !sweeping) {
                    val q = StringBuilder("IF;SM;")
                    if (tick % 2 == 0) q.append("FA;FB;")
                    if (s.tx || s.tuning) q.append("PC;SW;")
                    if (showLcd.value && tick % 2 == 1) q.append("LC;")
                    if (cwDecoder.value && (s.mode == 3 || s.mode == 7)) q.append("TB;")
                    // SR needs firmware 1_04_004; on older firmware it only produces "?;" replies.
                    if (tick % 8 == 0) q.append(if (srSupported(s)) "AG;RG;KS;SR;" else "AG;RG;KS;")
                    if (pendingWrites.get() <= 1) send(q.toString())
                }
                tick++
                delay(250)
            }
        }
    }

    /** At most one FA/FB command per 40 ms; while the knob spins only the newest frequency is sent. */
    private suspend fun freqSender() {
        for (f in freqChannel) {
            if (port != null) send(Cat.freqCmd(_state.value.vfoB, f))
            delay(40)
        }
    }

    // ---------------------------------------------------------------- controls

    /**
     * A command that changes frequency, VFO or mode. Ignored during a sweep, which transmits: it
     * would move the carrier to somewhere the sweep did not choose. The UI disables these controls.
     */
    private fun tuningCmd(cmd: String) { if (!sweeping) user(cmd) }

    fun setFrequency(hz: Long) {
        if (sweeping || !Cat.isTunable(hz)) return
        lastUserTune = System.currentTimeMillis()
        _state.update { if (it.vfoB) it.copy(freqB = hz, opFreq = hz) else it.copy(freqA = hz, opFreq = hz) }
        freqChannel.trySend(hz)
    }

    fun tuneSteps(steps: Int) {
        val s = _state.value
        val step = stepHz.value
        val base = s.activeFreq.takeIf { it > 0 } ?: return
        // Snap to the step grid when moving, like a real VFO.
        val snapped = (base / step) * step
        val next = if (snapped != base && steps < 0) snapped + (steps + 1) * step else snapped + steps * step
        setFrequency(next)
    }

    fun setStep(hz: Long) { stepHz.value = hz; prefs.edit().putLong("step", hz).apply() }

    fun setBand(b: Cat.Band) {
        val m = _state.value.mode
        setFrequency(if (Cat.isDigitalMode(m)) b.digiHz else b.cwHz)
    }

    fun bandUp() = tuningCmd("BU;FA;FB;IF;")
    fun bandDown() = tuningCmd("BD;FA;FB;IF;")

    fun setMode(m: Cat.Mode) {
        if (sweeping) return
        _state.update { it.copy(mode = m.code) }
        user("MD${m.code};IF;")
    }

    fun vfoA() = tuningCmd("FT0;IF;")
    fun vfoB() = tuningCmd("FT1;IF;")
    fun splitOn() = tuningCmd("FT2;IF;")
    fun copyAtoB() { val a = _state.value.freqA; if (a > 0) tuningCmd(Cat.freqCmd(true, a) + "FB;") }
    fun swapAB() {
        val s = _state.value
        if (s.freqA > 0 && s.freqB > 0) tuningCmd(Cat.freqCmd(false, s.freqB) + Cat.freqCmd(true, s.freqA) + "FA;FB;")
    }

    fun setRit(on: Boolean) = user("RT${if (on) 1 else 0};IF;")
    fun clearRit() = user("RC;IF;")
    fun ritBy(deltaHz: Int) {
        val target = (_state.value.ritHz + deltaHz).coerceIn(-9999, 9999)
        _state.update { it.copy(ritHz = target, ritOn = true) }
        user(Cat.ritCmd(target) + "IF;")
    }

    fun setAfGain(qdb: Int) { _state.update { it.copy(afGainQdb = qdb) }; user("AG0$qdb;") }
    fun setRfGain(db: Int) { _state.update { it.copy(rfGainDb = db) }; user("RG$db;") }
    fun setWpm(w: Int) { _state.update { it.copy(wpm = w) }; user(Cat.keyerSpeedCmd(w)) }

    /** PTT was pressed for phone-mic transmit, but the app may not record audio yet. */
    val micPermissionMissing = MutableStateFlow(false)
    /** The audio bridge was started only for this transmission (receive audio is off). */
    private var micOnlyForTx = false
    private var pttJob: Job? = null

    private fun hasMicPermission() = ContextCompat.checkSelfPermission(
        getApplication(), android.Manifest.permission.RECORD_AUDIO
    ) == android.content.pm.PackageManager.PERMISSION_GRANTED

    /** Stops feeding the mic to the radio, and the audio bridge if it ran only for that. */
    private fun endMicTx() {
        audio.setTransmit(false)
        if (micOnlyForTx) {
            micOnlyForTx = false
            if (!audioOn.value) audio.stop()
        }
    }

    /**
     * Hold-to-talk. Release always sends RX. With the phone mic on (receive audio on or off),
     * TX is keyed only after the audio thread is actually capturing the mic; if it does not get
     * there in time the radio is not keyed at all (it would send a carrier with no audio).
     */
    fun ptt(on: Boolean) {
        if (!_state.value.connected || sweeping) return
        _state.update { it.copy(ptt = on) }
        pttJob?.cancel()
        if (on) {
            var mic = phoneMicTx.value
            if (mic && !hasMicPermission()) {
                micPermissionMissing.value = true
                mic = false
            }
            if (mic) micPermissionMissing.value = false
            pttJob = viewModelScope.launch {
                if (mic) {
                    // Works with receive audio off too: run the audio bridge just for this over.
                    val fresh = !audioOn.value && !audio.state.value.running
                    if (fresh) {
                        micOnlyForTx = true
                        audio.refreshDevices()
                        audio.start()
                    }
                    audio.setTransmit(true)
                    val wait = if (fresh) MIC_READY_MS * 3 else MIC_READY_MS
                    val ready = withTimeoutOrNull(wait) { audio.state.first { it.transmitting } } != null
                    if (!ready) {
                        endMicTx()
                        _state.update { it.copy(ptt = false) }
                        addLog(false, "PTT refused: the phone microphone did not start (see Audio tab)")
                        return@launch
                    }
                }
                user((if (mic) overrides.forceUsbAudio() else "") + "TX;")
            }
        } else {
            // Hand the transmit source back to what the radio had (e.g. its own microphone).
            val back = overrides.usbAudioRestore()
            user("RX;" + back.cmd + "IF;") { overrides.confirmed(back) }
            endMicTx()
        }
    }

    /** Hold-to-tune: SWR tune mode (MD8). Release exits and restores the previous mode. */
    fun tune(on: Boolean) {
        val s = _state.value
        if (on) {
            if (!s.connected || sweeping) return
            tuneHeld = true
            overrides.beginTune(s.mode)
            _state.update { it.copy(tuning = true, powerW = null, swr = null) }
            user("MD8;")
        } else {
            // Not ours to end: the press was ignored (sweep running) or the radio disconnected since.
            if (!tuneHeld) return
            tuneHeld = false
            _state.update { it.copy(tuning = false) }
            val back = overrides.tuneRestore()
            user(back.cmd + "IF;") { overrides.confirmed(back) }
        }
    }

    /** The app left the screen: end every transmission it started. */
    fun onBackground() {
        if (sweeping) stopSweep()
        if (_state.value.ptt) ptt(false)
        tune(false)
        if (appKeyed) abortCw()
    }

    private val kyReplies = Channel<KyStatus>(Channel.CONFLATED)
    /** From the TB reply that precedes each KY reply. */
    private var tbSending: Boolean? = null

    /** Shown in the CW tab when a message was refused or dropped. */
    val cwNotice = MutableStateFlow<String?>(null)

    /**
     * The QMX keeps only 80 characters of KY text and rejects a message that would overflow it,
     * so a long text is sent chunk by chunk, each one only after the radio reports room.
     */
    private val cwPacer = CwPacer(
        scope = viewModelScope,
        ready = ::waitForKyRoom,
        transmit = { chunk -> addLog(true, chunk); user(chunk) },
        onDropped = {
            val why = if (kyRoom == KyRoom.WRONG_COMPAT)
                "The \"TS-480 KY compatibility\" switch does not match the QMX's own setting. The message was not (fully) sent."
            else "The QMX did not answer, so the rest of the message was dropped."
            addLog(false, "CW: $why")
            cwNotice.value = why
        },
    )

    fun sendCw(text: String) {
        if (sweeping) {
            cwNotice.value = "Stop the antenna sweep first."
            return
        }
        if (Cat.hasPlaceholderCall(text)) {
            cwNotice.value = "Replace N0CALL with your callsign first (long-press the memory to edit it)."
            return
        }
        val cmds = Cat.kyCommands(text, ts480KyCompat.value)
        if (cmds.isEmpty()) return
        cwNotice.value = null
        appKeyed = true
        cwPacer.enqueue(cmds)
    }

    private var kyRoom = KyRoom.READY

    private suspend fun waitForKyRoom(): Boolean {
        kyRoom = awaitKyRoom(ts480KyCompat.value, query = {
            tbSending = null
            kyReplies.tryReceive()   // drop a late answer to an earlier query
            send("TB;KY;")
            withTimeoutOrNull(700) { kyReplies.receive() }
        }, pause = { delay(250) })
        return kyRoom == KyRoom.READY
    }

    fun abortCw() {
        cwPacer.clear()
        appKeyed = false
        user(Cat.cwStopCmd(ts480KyCompat.value))
    }

    fun saveMemory(i: Int, text: String) {
        memories.update { it.toMutableList().also { l -> l[i] = text } }
        prefs.edit().putString("mem$i", text).apply()
    }

    fun clearDecoded() = _state.update { it.copy(cwDecoded = "") }

    fun resetSwrLock() = user("SR0;SR;")

    fun syncClock() {
        val f = SimpleDateFormat("HHmmss", Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }
        val cmd = "TM${f.format(Date())};"
        addLog(true, cmd)
        user(cmd)
    }

    fun powerOff() { user("RX;PS0;") }

    fun rawCommand(input: String) {
        val cmd = Cat.sanitizeRaw(input)
        if (cmd.isEmpty()) return
        if (port == null) { addLog(false, "Not connected: $cmd was not sent"); return }
        if (sweeping) { addLog(false, "Antenna sweep running: $cmd was not sent"); return }
        if (Cat.canKey(cmd)) appKeyed = true
        lastRawPrefix = cmd.take(2).uppercase()
        addLog(true, cmd)
        user(cmd)
    }

    fun setBool(key: String, flow: MutableStateFlow<Boolean>, v: Boolean) {
        flow.value = v
        prefs.edit().putBoolean(key, v).apply()
        if (key == "watchdog" && port != null) send(overrides.setWatchdog(v))
    }

    // ---------------------------------------------------------------- audio

    /**
     * Audio runs under a foreground service so it keeps playing with the app in the
     * background or the screen off (Android blocks background capture otherwise).
     * Must be switched on while the app is visible.
     */
    /** The user switched audio on or off: that overrides any automatic resume. */
    fun userSetAudio(on: Boolean) {
        resumeAudioOnConnect = false
        setAudio(on)
    }

    fun setAudio(on: Boolean) {
        val held = audioHold != null
        audioHold?.cancel()
        audioHold = null
        audioOn.value = on
        val app = getApplication<Application>()
        if (on) {
            val text = notificationText(_state.value)
            if (held && AudioService.running) AudioService.update(app, text) else AudioService.start(app, text)
            audio.refreshDevices()
            audio.start()
        } else {
            audio.stop()
            AudioService.stop(app)
        }
    }

    /**
     * Stops the audio but keeps its service for [AUDIO_HOLD_MS]. Android doesn't let an app in the
     * background start the service again, so without this, audio would stay off after a reconnect
     * with the screen off.
     */
    private fun holdAudioService() {
        audioOn.value = false
        audio.stop()
        val app = getApplication<Application>()
        AudioService.update(app, "QMX disconnected, waiting for it…")
        audioHold = viewModelScope.launch {
            delay(AUDIO_HOLD_MS)
            audioHold = null
            AudioService.stop(app)
        }
    }

    private fun notificationText(s: RadioState): String =
        if (!s.connected) "Radio audio on (CAT not connected)"
        else "${Cat.formatFreq(s.activeFreq)}  ${Cat.Mode.of(s.mode)?.label ?: ""}".trim()

    fun setOutput(id: Int) { audio.outputId = id; audio.refreshDevices() }
    fun setMic(id: Int) { audio.micId = id; audio.refreshDevices() }
    fun setRxGain(g: Float) { rxGain.value = g; audio.rxGain = g; prefs.edit().putFloat("rxgain", g).apply() }
    fun setMicGain(g: Float) { micGain.value = g; audio.micGain = g; prefs.edit().putFloat("micgain", g).apply() }
    fun setPhoneMicTx(v: Boolean) { phoneMicTx.value = v; prefs.edit().putBoolean("phonemic", v).apply() }

    fun setLicence(c: BandPlan.LicenceClass) { licence.value = c; prefs.edit().putString("licence", c.name).apply() }

    // ---------------------------------------------------------------- antenna sweep

    private val _sweep = MutableStateFlow(SweepState())
    val sweep: StateFlow<SweepState> = _sweep.asStateFlow()
    val wireLength = MutableStateFlow(prefs.getString("wirelen", "") ?: "")
    @Volatile var sweeping = false
        private set
    private var sweepJob: Job? = null

    fun setWireLength(v: String) { wireLength.value = v; prefs.edit().putString("wirelen", v).apply() }

    /** Bands the QMX can transmit on that the chosen licence class may use. */
    fun sweepBands(): List<BandPlan.Range> =
        BandPlan.germany.filter { licence.value in it.classes && it.lowHz >= 1_800_000 }

    /**
     * SWR sweep across [band]: at each step set the frequency, key SWR tune mode (MD8)
     * briefly, read SW, unkey. Stays inside the legal band with a 2 kHz margin.
     */
    fun startSweep(band: BandPlan.Range, targetHz: Long, steps: Int = 21) {
        val s0 = _state.value
        if (sweepJob?.isActive == true || !s0.connected || s0.ptt || s0.tuning) return
        if (s0.split) {
            _sweep.value = SweepState(band = band, message = "Turn off split first: tune transmits on VFO B in split.")
            return
        }
        val freqs = Antenna.sweepPoints(band.lowHz + 2_000, band.highHz - 2_000, steps)
        val vfoB = s0.vfoB
        val savedFreq = s0.activeFreq
        val savedMode = s0.mode
        // Set before launch: the PTT/TUNE guards and the poller read it from other threads.
        sweeping = true
        val job = viewModelScope.launch(Dispatchers.IO) {
            _sweep.value = SweepState(running = true, band = band, targetHz = targetHz, total = freqs.size)
            _state.update { it.copy(tuning = true, powerW = null, swr = null) }
            val points = mutableListOf<Antenna.Point>()
            var message: String? = null
            try {
                send("SR;")
                delay(150)
                if (_state.value.swrLocked) {
                    message = "SWR protection is active. Reset it in Tools first."
                    return@launch
                }
                overrides.beginTune(savedMode, if (savedFreq > 0) Cat.freqCmd(vfoB, savedFreq) else "")
                for (f in freqs) {
                    lastUserTune = System.currentTimeMillis()
                    send(Cat.freqCmd(vfoB, f))
                    delay(120)
                    _state.update { it.copy(swr = null, powerW = null, opFreq = f) }
                    send("MD8;")
                    delay(350)
                    val reads = mutableListOf<Double>()
                    repeat(3) {
                        send("SW;PC;")
                        delay(110)
                        _state.value.swr?.let(reads::add)
                    }
                    // Unkey before moving on; the mode has to change for the next MD8 to key again.
                    send(Cat.leaveTuneCmd(savedMode) + "SR;")
                    delay(150)
                    val swr = reads.sorted().getOrNull(reads.size / 2)
                    points += Antenna.Point(f, swr)
                    _sweep.update { it.copy(points = points.toList()) }
                    if (_state.value.swrLocked) {
                        message = "SWR protection tripped at ${Cat.formatFreq(f)}. Stopped. " +
                            "SWR there is very high; check the antenna and reset the lock in Tools."
                        break
                    }
                    delay(100)
                }
                message = Antenna.sweepMessage(message, points)
            } finally {
                // Always unkey and restore, also when cancelled.
                val back = overrides.tuneRestore()
                send("RX;" + back.cmd + "IF;") { overrides.confirmed(back) }
                lastUserTune = System.currentTimeMillis()
                // After a disconnect the state was reset already: do not write a frequency into it.
                _state.update { if (it.connected) it.copy(tuning = false, opFreq = savedFreq) else it }
                sweeping = false
                val len = wireLength.value.replace(",", ".").toDoubleOrNull()?.takeIf { it > 0 }
                _sweep.update {
                    it.copy(
                        running = false,
                        message = message ?: it.message,
                        verdict = Antenna.analyzeSweep(points, freqs.size, targetHz, len),
                    )
                }
            }
        }
        sweepJob = job
        // Also runs when the job was cancelled before it ever started (its finally never ran).
        job.invokeOnCompletion { if (sweepJob === job) sweeping = false }
    }

    fun stopSweep() {
        if (sweepJob?.isActive == true) {
            send("RX;")
            _sweep.update { it.copy(message = "Stopped.") }
            sweepJob?.cancel()
        }
    }

    private fun setStatus(s: String) = _state.update { it.copy(status = s) }

    private var logSeq = 0L

    private fun addLog(out: Boolean, text: String) {
        val line = LogLine(logSeq++, out, text)
        _log.update { (it + line).takeLast(300) }
    }

    companion object {
        const val MIC_READY_MS = 600L
        /** How long the audio service waits for a lost radio to come back. */
        const val AUDIO_HOLD_MS = 5 * 60_000L
        const val ACTION_USB_PERMISSION = "de.nyxnord.pocketqmx.USB_PERMISSION"
        val DEFAULT_MEMS = listOf("CQ CQ DE N0CALL N0CALL K", "TU 5NN K", "QRZ?", "73 TU EE")
    }
}

/** True when a detach event is for the device we have open (and we have one). */
internal fun isSameUsbDevice(openName: String?, detachedName: String?): Boolean =
    openName != null && openName == detachedName

private fun Intent.usbDevice(): UsbDevice? = getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
