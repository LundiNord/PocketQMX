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
import android.os.Build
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
import kotlinx.coroutines.delay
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
    private val rx = StringBuilder()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val writer = Dispatchers.IO.limitedParallelism(1)

    // Tuning: conflate knob movement so the radio sees at most ~25 FA/FB commands/s.
    @Volatile private var pendingFreq: Long? = null
    @Volatile private var lastUserTune = 0L
    @Volatile private var lastUserCmd = 0L
    @Volatile private var lastRawPrefix: String? = null
    private var modeBeforeTune = 0

    /** SSB transmit source (SS) the radio had at connect time, and whether PTT has forced it to USB. */
    @Volatile private var ssOriginal: Int? = null
    @Volatile private var ssOverridden = false

    private val receiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context, intent: Intent) {
            val device = intent.usbDevice() ?: return
            when (intent.action) {
                ACTION_USB_PERMISSION ->
                    if (intent.getBooleanExtra(UsbManager.EXTRA_PERMISSION_GRANTED, false)) open(device)
                    else setStatus("USB permission denied")
                UsbManager.ACTION_USB_DEVICE_DETACHED ->
                    if (_state.value.connected && isSameUsbDevice(openDeviceName, device.deviceName))
                        disconnect("QMX unplugged")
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
        AudioService.stop(getApplication())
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
            val flags = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) PendingIntent.FLAG_MUTABLE else 0
            val pi = PendingIntent.getBroadcast(
                app, 0, Intent(ACTION_USB_PERMISSION).setPackage(app.packageName), flags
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
            return setStatus("Open failed: ${e.message}")
        }
        port = p
        openDeviceName = device.deviceName
        rx.setLength(0)
        ioManager = SerialInputOutputManager(p, object : SerialInputOutputManager.Listener {
            override fun onNewData(data: ByteArray) = onBytes(data)
            override fun onRunError(e: Exception) {
                viewModelScope.launch { if (_state.value.connected) disconnect("Connection lost") }
            }
        }).also { it.start() }

        val name = listOfNotNull(device.manufacturerName, device.productName).joinToString(" ")
            .ifBlank { "USB %04X:%04X".format(device.vendorId, device.productId) }
        _state.update { RadioState(connected = true, status = "Connected", deviceName = name) }
        addLog(false, "Connected to $name")
        if (resumeAudioOnConnect && !audioOn.value) {
            resumeAudioOnConnect = false
            setAudio(true)
        }

        val init = buildString {
            append("VN;FA;FB;IF;AG;RG;KS;SS;")
            if (catWatchdog.value) append("QC10;QB1;")
        }
        send(init)
        startPolling()
    }

    fun disconnect(reason: String = "Disconnected") {
        sweepJob?.cancel()
        val p = port
        pollJob?.cancel()
        pollJob = null
        if (p != null) {
            // Never leave the rig transmitting.
            runCatching { p.write("RX;".toByteArray(), 200) }
        }
        ioManager?.stop()
        ioManager = null
        port = null
        openDeviceName = null
        cwQueue.clear()
        cwJob?.cancel()
        ssOverridden = false
        runCatching { p?.close() }
        _state.update { RadioState(status = reason) }
        // Audio belongs to the radio connection: stop it (and the background service) with it.
        if (audioOn.value) {
            resumeAudioOnConnect = true
            setAudio(false)
        }
    }

    /** Called from the Activity when launched by USB_DEVICE_ATTACHED. */
    fun handleIntent(intent: Intent?) {
        if (intent?.action == UsbManager.ACTION_USB_DEVICE_ATTACHED) {
            intent.usbDevice()?.let { connect(it) }
        }
    }

    // ---------------------------------------------------------------- I/O

    fun send(cmd: String) {
        val p = port ?: return
        if (cmd.isEmpty()) return
        viewModelScope.launch(writer) {
            try {
                p.write(cmd.toByteArray(Charsets.US_ASCII), 500)
            } catch (e: Exception) {
                viewModelScope.launch { if (_state.value.connected) disconnect("Write failed: ${e.message}") }
            }
        }
    }

    /** User-initiated command: pauses meter polling briefly so the reply is easy to spot. */
    private fun user(cmd: String) {
        lastUserCmd = System.currentTimeMillis()
        send(cmd)
    }

    private fun onBytes(data: ByteArray) {
        val frames = mutableListOf<String>()
        synchronized(rx) {
            for (b in data) {
                val c = (b.toInt() and 0xFF).toChar()
                if (c == ';') {
                    frames += rx.toString(); rx.setLength(0)
                } else if (c != '\r' && c != '\n') {
                    rx.append(c)
                    if (rx.length > 512) rx.setLength(0) // terminal-mode garbage guard
                }
            }
        }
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
                        tx = i.tx, mode = if (it.tuning) it.mode else i.mode,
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
            "KY" -> kyReply = body
            "SS" -> if (!ssOverridden) Cat.int(body)?.let { ssOriginal = it }
            "LC" -> _state.update { it.copy(lcd = body) }
            "TB" -> if (body.length >= 3) {
                val n = body.substring(1, 3).toIntOrNull() ?: 0
                val text = body.drop(3).take(n)
                if (text.isNotEmpty()) _state.update {
                    it.copy(cwDecoded = (it.cwDecoded + text).takeLast(600))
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
                    send(q.toString())
                }
                tick++
                delay(250)
            }
        }
    }

    private suspend fun freqSender() {
        while (true) {
            val f = pendingFreq
            if (f != null && port != null) {
                pendingFreq = null
                send(Cat.freqCmd(_state.value.vfoB, f))
            }
            delay(40)
        }
    }

    // ---------------------------------------------------------------- controls

    fun setFrequency(hz: Long) {
        if (hz < 100_000 || hz > 60_000_000) return
        lastUserTune = System.currentTimeMillis()
        _state.update { if (it.vfoB) it.copy(freqB = hz, opFreq = hz) else it.copy(freqA = hz, opFreq = hz) }
        pendingFreq = hz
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
        val digital = m == 1 || m == 2 || m == 6
        setFrequency(if (digital) b.digiHz else b.cwHz)
    }

    fun bandUp() = user("BU;FA;FB;IF;")
    fun bandDown() = user("BD;FA;FB;IF;")

    fun setMode(m: Cat.Mode) {
        _state.update { it.copy(mode = m.code) }
        user("MD${m.code};IF;")
    }

    fun vfoA() = user("FT0;IF;")
    fun vfoB() = user("FT1;IF;")
    fun splitOn() = user("FT2;IF;")
    fun copyAtoB() { val a = _state.value.freqA; if (a > 0) user(Cat.freqCmd(true, a) + "FB;") }
    fun swapAB() {
        val s = _state.value
        if (s.freqA > 0 && s.freqB > 0) user(Cat.freqCmd(false, s.freqB) + Cat.freqCmd(true, s.freqA) + "FA;FB;")
    }

    fun setRit(on: Boolean) = user("RT${if (on) 1 else 0};IF;")
    fun clearRit() = user("RC;IF;")
    fun ritBy(deltaHz: Int) {
        val target = (_state.value.ritHz + deltaHz).coerceIn(-9999, 9999)
        _state.update { it.copy(ritHz = target, ritOn = true) }
        // Kenwood-style absolute set: RC clears, then RU/RD sets the offset.
        val cmd = when {
            target > 0 -> "RC;RT1;RU${"%03d".format(target)};"
            target < 0 -> "RC;RT1;RD${"%03d".format(-target)};"
            else -> "RC;"
        }
        user("${cmd}IF;")
    }

    fun setAfGain(qdb: Int) { _state.update { it.copy(afGainQdb = qdb) }; user("AG0$qdb;") }
    fun setRfGain(db: Int) { _state.update { it.copy(rfGainDb = db) }; user("RG$db;") }
    fun setWpm(w: Int) { _state.update { it.copy(wpm = w) }; user("KS${"%03d".format(w)};") }

    /** Hold-to-talk. Release always sends RX. */
    fun ptt(on: Boolean) {
        if (!_state.value.connected || sweeping) return
        _state.update { it.copy(ptt = on) }
        val mic = audioOn.value && phoneMicTx.value
        if (on) {
            if (mic) audio.setTransmit(true)
            // SS0 = take SSB transmit audio from USB (the phone).
            if (mic) ssOverridden = true
            user(if (mic) "SS0;TX;" else "TX;")
        } else {
            // Hand the transmit source back to what the radio had (e.g. its own microphone).
            user("RX;" + Cat.ssRestoreCmd(ssOriginal, ssOverridden) + "IF;")
            ssOverridden = false
            audio.setTransmit(false)
        }
    }

    /** Hold-to-tune: SWR tune mode (MD8). Release exits and restores the previous mode. */
    fun tune(on: Boolean) {
        val s = _state.value
        if (!s.connected || sweeping) return
        if (on) {
            modeBeforeTune = s.mode
            _state.update { it.copy(tuning = true, powerW = null, swr = null) }
            user("MD8;")
        } else {
            _state.update { it.copy(tuning = false) }
            val back = if (modeBeforeTune in listOf(1, 2, 3, 5, 6, 7, 9)) "MD$modeBeforeTune;" else ""
            user("MD0;${back}RX;IF;")
        }
    }

    fun stopAll() = send("RX;")

    private val cwQueue = java.util.concurrent.ConcurrentLinkedQueue<String>()
    private var cwJob: Job? = null
    @Volatile private var kyReply: String? = null

    /**
     * The QMX keeps only 80 characters of KY text and rejects a message that would overflow it,
     * so a long text is sent chunk by chunk, each one only after the radio reports room.
     */
    fun sendCw(text: String) {
        val cmds = Cat.kyCommands(text, ts480KyCompat.value)
        if (cmds.isEmpty()) return
        cwQueue.addAll(cmds)
        if (cwJob?.isActive != true) cwJob = viewModelScope.launch { pumpCw() }
    }

    private suspend fun pumpCw() {
        while (true) {
            val chunk = cwQueue.poll() ?: return
            if (!waitForKyRoom()) {
                cwQueue.clear()
                addLog(false, "CW: the QMX did not free its text buffer; rest of the message dropped")
                return
            }
            addLog(true, chunk)
            user(chunk)
        }
    }

    /** Polls `KY;` until the radio can take another chunk; false after 2 s without a usable reply. */
    private suspend fun waitForKyRoom(): Boolean {
        val compat = ts480KyCompat.value
        repeat(14) {
            kyReply = null
            send("KY;")
            delay(150)
            if (kyReply?.let { Cat.kyReady(it, compat) } == true) return true
        }
        return false
    }

    fun abortCw() {
        cwQueue.clear()
        cwJob?.cancel()
        user(if (ts480KyCompat.value) "KY ${" ".repeat(24)};RX;" else "RX;")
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
        lastRawPrefix = cmd.take(2).uppercase()
        addLog(true, cmd)
        user(cmd)
    }

    fun setBool(key: String, flow: MutableStateFlow<Boolean>, v: Boolean) {
        flow.value = v
        prefs.edit().putBoolean(key, v).apply()
        if (key == "watchdog" && port != null) send(if (v) "QC10;QB1;" else "QB0;")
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
        audioOn.value = on
        val app = getApplication<Application>()
        if (on) {
            AudioService.start(app, notificationText(_state.value))
            audio.refreshDevices()
            audio.start()
        } else {
            audio.stop()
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
        sweepJob = viewModelScope.launch(Dispatchers.IO) {
            sweeping = true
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
                    send("MD0;SR;")
                    delay(120)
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
                if (points.none { it.swr != null }) {
                    message = "The QMX did not report SWR in tune mode, so the antenna can't be measured this way."
                }
            } finally {
                // Always unkey and restore, also when cancelled.
                send("MD0;" + (if (savedMode in listOf(1, 2, 3, 5, 6, 7, 9)) "MD$savedMode;" else "") + "RX;" +
                    (if (savedFreq > 0) Cat.freqCmd(vfoB, savedFreq) else "") + "IF;")
                lastUserTune = System.currentTimeMillis()
                _state.update { it.copy(tuning = false, opFreq = savedFreq) }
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
    }

    fun stopSweep() {
        if (sweepJob?.isActive == true) {
            send("MD0;RX;")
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
        const val ACTION_USB_PERMISSION = "de.nyxnord.pocketqmx.USB_PERMISSION"
        val DEFAULT_MEMS = listOf("CQ CQ DE N0CALL N0CALL K", "TU 5NN K", "QRZ?", "73 TU EE")
    }
}

/** True when a detach event is for the device we have open (and we have one). */
internal fun isSameUsbDevice(openName: String?, detachedName: String?): Boolean =
    openName != null && openName == detachedName

@Suppress("DEPRECATION")
private fun Intent.usbDevice(): UsbDevice? =
    if (Build.VERSION.SDK_INT >= 33) getParcelableExtra(UsbManager.EXTRA_DEVICE, UsbDevice::class.java)
    else getParcelableExtra(UsbManager.EXTRA_DEVICE)
