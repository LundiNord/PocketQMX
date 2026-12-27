package de.nyxnord.pocketqmx

import android.Manifest
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.ui.platform.LocalContext
import androidx.core.content.ContextCompat
import android.os.Bundle
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.viewModels
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.input.KeyboardCapitalization
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val Amber = Color(0xFFFFB300)
private val TxRed = Color(0xFFE53935)
private val Panel = Color(0xFF1B1F24)
private val Lcd = Color(0xFF0B1A10)
private val LcdText = Color(0xFF7CFF9B)

class MainActivity : ComponentActivity() {
    private val vm: QmxViewModel by viewModels()

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        vm.onStart(intent, restored = savedInstanceState != null)
        setContent {
            MaterialTheme(
                colorScheme = darkColorScheme(
                    primary = Amber, onPrimary = Color.Black,
                    secondary = Color(0xFF80CBC4),
                    background = Color(0xFF101214), surface = Panel,
                    surfaceVariant = Color(0xFF262B31),
                )
            ) {
                Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                    App(vm)
                }
            }
        }
    }

    override fun onNewIntent(intent: Intent) {
        super.onNewIntent(intent)
        vm.handleIntent(intent)
    }

    override fun onPause() {
        super.onPause()
        // Safety: never keep transmitting when the app leaves the screen.
        vm.onBackground()
    }
}

@Composable
fun App(vm: QmxViewModel) {
    val s by vm.state.collectAsStateWithLifecycle()
    var tab by rememberSaveable { mutableIntStateOf(0) }
    val keepOn by vm.keepScreenOn.collectAsStateWithLifecycle()
    val view = LocalView.current
    DisposableEffect(keepOn) {
        view.keepScreenOn = keepOn
        onDispose { view.keepScreenOn = false }
    }

    Column(
        Modifier
            .fillMaxSize()
            .systemBarsPadding()
            .imePadding()
    ) {
        TopBar(s, vm)
        Display(s, vm)
        BandNotice(s, vm)
        SidebandHint(s, vm)
        FirmwareNotice(s)
        TxBar(s, vm)
        // Five tabs don't fit on narrow phones without wrapping; scroll instead.
        SecondaryScrollableTabRow(
            selectedTabIndex = tab, containerColor = Color.Transparent,
            contentColor = TabRowDefaults.primaryContentColor, edgePadding = 0.dp
        ) {
            listOf("Radio", "Audio", "CW", "Antenna", "Console").forEachIndexed { i, t ->
                Tab(selected = tab == i, onClick = { tab = i }, text = { Text(t, maxLines = 1, softWrap = false) })
            }
        }
        Box(Modifier.weight(1f)) {
            when (tab) {
                0 -> RadioTab(s, vm)
                1 -> AudioTab(s, vm)
                2 -> CwTab(s, vm)
                3 -> AntennaTab(s, vm)
                4 -> ConsoleTab(vm)
            }
        }
    }
}

@Composable
private fun TopBar(s: RadioState, vm: QmxViewModel) {
    Row(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            Modifier
                .size(10.dp)
                .clip(CircleShape)
                .background(if (s.connected) Color(0xFF43A047) else Color(0xFF616161))
        )
        Spacer(Modifier.width(8.dp))
        Column(Modifier.weight(1f)) {
            Text(
                if (s.connected) (s.deviceName.ifBlank { "QMX" }) else "Pocket QMX",
                fontWeight = FontWeight.SemiBold, fontSize = 15.sp, maxLines = 1
            )
            Text(
                if (s.connected && s.firmware.isNotEmpty()) "Firmware ${s.firmware}" else s.status,
                fontSize = 12.sp, color = Color.Gray, maxLines = 2
            )
        }
        if (s.connected) OutlinedButton(onClick = { vm.disconnect() }) { Text("Disconnect") }
        else Button(onClick = { vm.connect() }) { Text("Connect") }
    }
}

@Composable
private fun Display(s: RadioState, vm: QmxViewModel) {
    var editing by remember { mutableStateOf(false) }
    val showLcd by vm.showLcd.collectAsStateWithLifecycle()
    val sweep by vm.sweep.collectAsStateWithLifecycle()
    Card(
        Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp),
        colors = CardDefaults.cardColors(containerColor = Panel)
    ) {
        Column(Modifier.padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Badge(
                    when {
                        s.split -> "SPLIT"
                        s.vfoB -> "VFO B"
                        else -> "VFO A"
                    }, Amber
                )
                Spacer(Modifier.width(6.dp))
                Badge(if (s.tuning) "TUNE" else Cat.Mode.of(s.mode)?.label ?: "--", Color(0xFF80CBC4))
                if (s.ritOn) {
                    Spacer(Modifier.width(6.dp))
                    Badge("RIT %+d".format(s.ritHz), Color(0xFFCE93D8))
                }
                Spacer(Modifier.weight(1f))
                if (s.swrLocked) {
                    Badge("SWR LOCK", TxRed)
                    Spacer(Modifier.width(6.dp))
                }
                Badge(if (s.tx) "TX" else "RX", if (s.tx) TxRed else Color(0xFF43A047), filled = s.tx)
            }
            val shown = if (s.tx) s.opFreq else s.activeFreq.takeIf { it > 0 } ?: s.opFreq
            Text(
                Cat.formatFreq(shown),
                fontFamily = FontFamily.Monospace,
                fontSize = 44.sp,
                fontWeight = FontWeight.Bold,
                color = if (s.tx || s.tuning) TxRed else Amber,
                textAlign = TextAlign.Center,
                modifier = Modifier
                    .fillMaxWidth()
                    .clickable(enabled = s.connected && !sweep.running) { editing = true }
                    .padding(vertical = 4.dp)
            )
            Row {
                Text(
                    "A ${Cat.formatFreq(s.freqA)}", fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp, color = if (!s.vfoB) Color.White else Color.Gray
                )
                Spacer(Modifier.weight(1f))
                Text(
                    "B ${Cat.formatFreq(s.freqB)}", fontFamily = FontFamily.Monospace,
                    fontSize = 13.sp, color = if (s.vfoB || s.split) Color.White else Color.Gray
                )
            }
            Spacer(Modifier.height(8.dp))
            if (s.tx || s.tuning) {
                Meter("PWR", ((s.powerW ?: 0.0) / 10.0).toFloat(), s.powerW?.let { "%.1f W".format(it) } ?: "--", TxRed)
                Spacer(Modifier.height(4.dp))
                Meter(
                    "SWR", (((s.swr ?: 1.0) - 1.0) / 2.0).toFloat(),
                    s.swr?.let { "%.2f".format(it) } ?: "--",
                    if ((s.swr ?: 1.0) > 2.0) TxRed else Amber
                )
            } else {
                Meter("S", ((s.sMeterDb ?: 0) / 100f), s.sMeterDb?.let { "$it dB" } ?: "--", Color(0xFF66BB6A))
            }
            if (showLcd && s.lcd.isNotEmpty()) {
                Spacer(Modifier.height(8.dp))
                val l = s.lcd.padEnd(32)
                Text(
                    l.take(16) + "\n" + l.drop(16).take(16),
                    fontFamily = FontFamily.Monospace, color = LcdText, fontSize = 14.sp,
                    modifier = Modifier
                        .fillMaxWidth()
                        .clip(RoundedCornerShape(6.dp))
                        .background(Lcd)
                        .padding(8.dp),
                    textAlign = TextAlign.Center, lineHeight = 17.sp
                )
            }
        }
    }
    if (editing) FreqDialog(s.activeFreq, onDismiss = { editing = false }) {
        vm.setFrequency(it); editing = false
    }
}

/** Suggests the conventional sideband (LSB below 10 MHz, USB above; USB on 60 m). */
@Composable
private fun SidebandHint(s: RadioState, vm: QmxViewModel) {
    if (!s.connected || s.tuning) return
    val hint = Sideband.hint(s.activeFreq, s.mode) ?: return
    val name = { m: Int -> if (m == 1) "LSB" else "USB" }
    val text = when (hint) {
        is Sideband.Hint.Wrong ->
            "Voice ${if (hint.bandName.startsWith("above") || hint.bandName.startsWith("below")) hint.bandName else "on ${hint.bandName}"} " +
                "is normally ${name(hint.recommended)}, not ${name(hint.current)}."
        is Sideband.Hint.NoSsb ->
            "SSB is not used on ${hint.bandName}: the maximum bandwidth there is 800 Hz (CW and narrow digital modes only)."
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(Amber.copy(alpha = 0.12f))
            .border(1.dp, Amber.copy(alpha = 0.6f), RoundedCornerShape(8.dp))
            .padding(start = 12.dp, end = 4.dp, top = 4.dp, bottom = 4.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("ⓘ", color = Amber, fontSize = 16.sp)
        Spacer(Modifier.width(10.dp))
        Text(text, color = Color(0xFFFFE0B2), fontSize = 13.sp, lineHeight = 17.sp, modifier = Modifier.weight(1f))
        when (hint) {
            is Sideband.Hint.Wrong -> TextButton(onClick = {
                vm.setMode(if (hint.recommended == 1) Cat.Mode.LSB else Cat.Mode.USB)
            }) { Text("Use ${name(hint.recommended)}") }
            is Sideband.Hint.NoSsb -> TextButton(onClick = { vm.setMode(Cat.Mode.CW) }) { Text("Use CW") }
        }
    }
}

/** Warns when the transmit frequency is not legal in Germany for the chosen licence class. */
@Composable
private fun BandNotice(s: RadioState, vm: QmxViewModel) {
    val enabled by vm.bandWarning.collectAsStateWithLifecycle()
    val licence by vm.licence.collectAsStateWithLifecycle()
    if (!enabled || !s.connected) return
    val txFreq = if (s.split) s.freqB else s.activeFreq
    if (txFreq <= 0) return
    val mode = Cat.Mode.of(s.mode)?.label ?: ""
    val text = when (val r = BandPlan.check(txFreq, s.mode, licence)) {
        is BandPlan.Result.Inside -> return
        BandPlan.Result.Outside ->
            "${Cat.formatFreq(txFreq)} is outside the German amateur bands. Do not transmit here."
        is BandPlan.Result.WrongClass ->
            "${r.band.name} is not allowed for ${licence.label} in Germany. Do not transmit here."
        is BandPlan.Result.NearEdge ->
            "Too close to the ${r.band.name} band edge: a $mode signal here extends outside the band."
    }
    Row(
        Modifier
            .fillMaxWidth()
            .padding(start = 12.dp, end = 12.dp, top = 8.dp)
            .clip(RoundedCornerShape(8.dp))
            .background(TxRed.copy(alpha = 0.18f))
            .border(1.dp, TxRed, RoundedCornerShape(8.dp))
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text("⚠", color = TxRed, fontSize = 18.sp)
        Spacer(Modifier.width(10.dp))
        Text(
            (if (s.split) "TX (VFO B): " else "") + text,
            color = Color(0xFFFFCDD2), fontSize = 13.sp, lineHeight = 17.sp
        )
    }
}

/** Warns when the radio's firmware predates the CAT commands this app relies on. */
@Composable
private fun FirmwareNotice(s: RadioState) {
    if (!s.connected || !s.firmwareTooOld) return
    Text(
        "QMX firmware ${s.firmwareVersion} is older than ${Cat.MIN_FIRMWARE}, which this app is written for. " +
            "Mode changes, band ▲/▼, power off and the antenna sweep may not work.",
        color = Amber, fontSize = 13.sp, lineHeight = 17.sp,
        modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 8.dp)
    )
}

@Composable
private fun Badge(text: String, color: Color, filled: Boolean = false) {
    Text(
        text,
        fontSize = 12.sp,
        fontWeight = FontWeight.Bold,
        color = if (filled) Color.White else color,
        modifier = Modifier
            .clip(RoundedCornerShape(4.dp))
            .background(if (filled) color else color.copy(alpha = 0.15f))
            .padding(horizontal = 6.dp, vertical = 2.dp)
    )
}

@Composable
private fun Meter(label: String, fraction: Float, value: String, color: Color) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Text(label, Modifier.width(36.dp), fontSize = 12.sp, color = Color.Gray)
        LinearProgressIndicator(
            progress = { fraction.coerceIn(0f, 1f) },
            modifier = Modifier
                .weight(1f)
                .height(10.dp)
                .clip(RoundedCornerShape(5.dp)),
            color = color, trackColor = Color(0xFF2A2F35), drawStopIndicator = {}
        )
        Text(value, Modifier.width(72.dp), fontSize = 12.sp, textAlign = TextAlign.End, fontFamily = FontFamily.Monospace)
    }
}

@Composable
private fun TxBar(s: RadioState, vm: QmxViewModel) {
    val phoneMic by vm.phoneMicTx.collectAsStateWithLifecycle()
    val noPermission by vm.micPermissionMissing.collectAsStateWithLifecycle()
    val a by vm.audio.state.collectAsStateWithLifecycle()
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { ok ->
        if (ok) vm.micPermissionMissing.value = false
    }
    Column(Modifier.padding(12.dp)) {
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            HoldButton("Hold to TUNE", active = s.tuning, enabled = s.connected && !s.ptt, color = Amber,
                modifier = Modifier.weight(1f)) { vm.tune(it) }
            HoldButton("Hold for PTT", active = s.ptt, enabled = s.connected && !s.tuning, color = TxRed,
                modifier = Modifier.weight(1.4f)) { vm.ptt(it) }
        }
        if (s.ptt && phoneMic && a.transmitting) {
            Spacer(Modifier.height(6.dp))
            Meter("MIC", a.micLevel, "%.0f%%".format(a.micLevel * 100), if (a.micLevel > 0.95f) TxRed else Amber)
        }
        if (phoneMic && noPermission) {
            Row(
                Modifier
                    .fillMaxWidth()
                    .padding(top = 6.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    "Microphone access is needed to transmit with the phone mic.",
                    color = Amber, fontSize = 13.sp, modifier = Modifier.weight(1f)
                )
                TextButton(onClick = { permission.launch(Manifest.permission.RECORD_AUDIO) }) { Text("Allow") }
            }
        }
    }
}

/** Momentary button: transmits only while a finger is on it. */
@Composable
private fun HoldButton(
    label: String, active: Boolean, enabled: Boolean, color: Color,
    modifier: Modifier = Modifier, onHold: (Boolean) -> Unit,
) {
    val haptic = LocalHapticFeedback.current
    val currentEnabled by rememberUpdatedState(enabled)
    val current by rememberUpdatedState(onHold)
    Box(
        modifier
            .height(56.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(if (active) color else color.copy(alpha = if (enabled) 0.18f else 0.06f))
            .border(1.dp, color.copy(alpha = if (enabled) 0.8f else 0.2f), RoundedCornerShape(12.dp))
            .pointerInput(Unit) {
                detectTapGestures(onPress = {
                    if (!currentEnabled) return@detectTapGestures
                    haptic.performHapticFeedback(HapticFeedbackType.LongPress)
                    current(true)
                    try { tryAwaitRelease() } finally { current(false) }
                })
            },
        contentAlignment = Alignment.Center
    ) {
        Text(
            if (active) "TRANSMITTING" else label,
            fontWeight = FontWeight.Bold,
            color = if (active) Color.White else color.copy(alpha = if (enabled) 1f else 0.4f)
        )
    }
}

@Composable
private fun RadioTab(s: RadioState, vm: QmxViewModel) {
    val step by vm.stepHz.collectAsStateWithLifecycle()
    val sweep by vm.sweep.collectAsStateWithLifecycle()
    // The antenna sweep transmits: nothing may move its frequency or mode meanwhile.
    val canTune = s.connected && !sweep.running
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        // Tuning
        Section("Tuning step") {
            ChipRow(
                listOf(10L to "10", 100L to "100", 1_000L to "1k", 10_000L to "10k", 100_000L to "100k"),
                selected = step
            ) { vm.setStep(it) }
        }
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceEvenly
        ) {
            StepButton("−", canTune) { vm.tuneSteps(-1) }
            TuningKnob(enabled = canTune) { vm.tuneSteps(it) }
            StepButton("+", canTune) { vm.tuneSteps(1) }
        }

        Section("Band") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Cat.bands.forEach { b ->
                    val on = Cat.bandOf(s.activeFreq)?.name == b.name
                    FilterChip(selected = on, enabled = canTune, onClick = { vm.setBand(b) }, label = { Text("${b.name}m") })
                }
                AssistChip(enabled = canTune, onClick = { vm.bandDown() }, label = { Text("Band ▼") })
                AssistChip(enabled = canTune, onClick = { vm.bandUp() }, label = { Text("Band ▲") })
            }
        }

        Section("Mode") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                Cat.Mode.entries.forEach { m ->
                    FilterChip(selected = s.mode == m.code, enabled = canTune, onClick = { vm.setMode(m) }, label = { Text(m.label) })
                }
            }
        }

        Section("VFO") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                FilterChip(selected = !s.split && !s.vfoB, enabled = canTune, onClick = vm::vfoA, label = { Text("A") })
                FilterChip(selected = s.vfoB, enabled = canTune, onClick = vm::vfoB, label = { Text("B") })
                FilterChip(selected = s.split, enabled = canTune, onClick = vm::splitOn, label = { Text("Split") })
                AssistChip(enabled = canTune, onClick = vm::copyAtoB, label = { Text("A → B") })
                AssistChip(enabled = canTune, onClick = vm::swapAB, label = { Text("A ⇄ B") })
            }
        }

        Section("RIT  ${if (s.ritOn) "%+d Hz".format(s.ritHz) else "off"}") {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Switch(checked = s.ritOn, enabled = s.connected, onCheckedChange = vm::setRit)
                OutlinedButton(enabled = s.connected, onClick = { vm.ritBy(-50) }) { Text("−50") }
                OutlinedButton(enabled = s.connected, onClick = { vm.ritBy(-10) }) { Text("−10") }
                OutlinedButton(enabled = s.connected, onClick = { vm.ritBy(10) }) { Text("+10") }
                OutlinedButton(enabled = s.connected, onClick = { vm.ritBy(50) }) { Text("+50") }
            }
            TextButton(enabled = s.connected, onClick = vm::clearRit) { Text("Clear RIT") }
        }

        Section("Volume (AF gain)  ${s.afGainQdb?.let { "%.2f dB".format(it / 4.0) } ?: "--"}") {
            SendOnRelease(s.afGainQdb ?: 0, 0..240, s.connected) { vm.setAfGain(it) }
        }
        Section("RF gain  ${s.rfGainDb?.let { "$it dB" } ?: "--"}") {
            SendOnRelease(s.rfGainDb ?: 0, 0..80, s.connected) { vm.setRfGain(it) }
        }

        ToolsSection(s, vm)
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun ToolsSection(s: RadioState, vm: QmxViewModel) {
    val watchdog by vm.catWatchdog.collectAsStateWithLifecycle()
    val lcd by vm.showLcd.collectAsStateWithLifecycle()
    var confirmOff by remember { mutableStateOf(false) }
    Section("Tools") {
        SettingSwitch(
            "TX watchdog",
            "The QMX returns to receive if the phone stops talking to it (CAT timeout 10 s)",
            watchdog
        ) { vm.setBool("watchdog", vm.catWatchdog, it) }
        val bandWarn by vm.bandWarning.collectAsStateWithLifecycle()
        val licence by vm.licence.collectAsStateWithLifecycle()
        SettingSwitch(
            "German band warning",
            "Notice when the transmit frequency is outside the bands allowed for your licence class (AFuV Anlage 1)",
            bandWarn
        ) { vm.setBool("bandwarn", vm.bandWarning, it) }
        if (bandWarn) Row(horizontalArrangement = Arrangement.spacedBy(6.dp), modifier = Modifier.padding(bottom = 6.dp)) {
            BandPlan.LicenceClass.entries.forEach { c ->
                FilterChip(selected = licence == c, onClick = { vm.setLicence(c) }, label = { Text(c.label) })
            }
        }
        val keepOn by vm.keepScreenOn.collectAsStateWithLifecycle()
        SettingSwitch("Keep screen on", "Stops the display from turning off while the app is in front", keepOn) {
            vm.setBool("keepon", vm.keepScreenOn, it)
        }
        SettingSwitch("Mirror QMX LCD", "Show the radio's own 16×2 display", lcd) { vm.setBool("lcd", vm.showLcd, it) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
            OutlinedButton(enabled = s.connected, onClick = vm::syncClock) { Text("Set QMX clock (UTC)") }
            OutlinedButton(enabled = s.connected && s.swrLocked, onClick = vm::resetSwrLock) { Text("Reset SWR lock") }
            OutlinedButton(
                enabled = s.connected, onClick = { confirmOff = true },
                colors = ButtonDefaults.outlinedButtonColors(contentColor = TxRed)
            ) { Text("Power off QMX") }
        }
    }
    if (confirmOff) AlertDialog(
        onDismissRequest = { confirmOff = false },
        title = { Text("Power off the QMX?") },
        text = { Text("Sends PS0;. You will need to switch it back on at the radio.") },
        confirmButton = { TextButton(onClick = { confirmOff = false; vm.powerOff() }) { Text("Power off") } },
        dismissButton = { TextButton(onClick = { confirmOff = false }) { Text("Cancel") } }
    )
}

@Composable
private fun CwTab(s: RadioState, vm: QmxViewModel) {
    val mems by vm.memories.collectAsStateWithLifecycle()
    val compat by vm.ts480KyCompat.collectAsStateWithLifecycle()
    val decoder by vm.cwDecoder.collectAsStateWithLifecycle()
    val notice by vm.cwNotice.collectAsStateWithLifecycle()
    var text by rememberSaveable { mutableStateOf("") }
    var editMem by remember { mutableIntStateOf(-1) }
    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        if (s.mode != 3 && s.mode != 7 && s.connected) {
            Text("The radio is not in CW mode.", color = Amber, fontSize = 13.sp)
            Button(enabled = !s.tuning, onClick = { vm.setMode(Cat.Mode.CW) }) { Text("Switch to CW") }
        }
        notice?.let { Text(it, color = TxRed, fontSize = 13.sp) }
        Section("Keyer speed  ${s.wpm?.let { "$it WPM" } ?: "--"}") {
            SendOnRelease(s.wpm ?: 20, 5..45, s.connected) { vm.setWpm(it) }
        }
        Section("Send text") {
            OutlinedTextField(
                value = text, onValueChange = { text = it.uppercase().replace(";", "") },
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Type a message to key") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = {
                    if (s.connected && text.isNotBlank()) { vm.sendCw(text); text = "" }
                }),
            )
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp), modifier = Modifier.padding(top = 6.dp)) {
                Button(enabled = s.connected && text.isNotBlank(), onClick = { vm.sendCw(text); text = "" }) { Text("Send") }
                OutlinedButton(
                    enabled = s.connected, onClick = vm::abortCw,
                    colors = ButtonDefaults.outlinedButtonColors(contentColor = TxRed)
                ) { Text("Stop") }
            }
        }
        Section("Memories (tap to send, long-press to edit)") {
            mems.forEachIndexed { i, m ->
                Box(
                    Modifier
                        .fillMaxWidth()
                        .padding(vertical = 3.dp)
                        .clip(RoundedCornerShape(8.dp))
                        .background(Color(0xFF262B31))
                        .combinedClickable(
                            onClick = { if (s.connected) vm.sendCw(m) },
                            onLongClick = { editMem = i }
                        )
                        .padding(12.dp)
                ) {
                    Text("M${i + 1}  $m", fontFamily = FontFamily.Monospace, fontSize = 14.sp)
                }
            }
        }
        Section("Decoded CW") {
            SettingSwitch("CW decoder", "Read the QMX's built-in decoder (CW mode only)", decoder) {
                vm.setBool("decoder", vm.cwDecoder, it)
            }
            Text(
                s.cwDecoded.ifEmpty { "…" },
                fontFamily = FontFamily.Monospace,
                color = LcdText,
                modifier = Modifier
                    .fillMaxWidth()
                    .heightIn(min = 80.dp)
                    .clip(RoundedCornerShape(6.dp))
                    .background(Lcd)
                    .padding(10.dp)
            )
            TextButton(onClick = vm::clearDecoded) { Text("Clear") }
        }
        SettingSwitch(
            "TS-480 KY compatibility",
            "Turn on only if 'KY TS480 compatibility' is enabled in the QMX System config menu",
            compat
        ) { vm.setBool("kycompat", vm.ts480KyCompat, it) }
        Spacer(Modifier.height(24.dp))
    }
    if (editMem >= 0) {
        var t by remember(editMem) { mutableStateOf(mems[editMem]) }
        AlertDialog(
            onDismissRequest = { editMem = -1 },
            title = { Text("Memory M${editMem + 1}") },
            text = {
                OutlinedTextField(
                    t, { t = it.uppercase().replace(";", "") },
                    keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters)
                )
            },
            confirmButton = { TextButton(onClick = { vm.saveMemory(editMem, t); editMem = -1 }) { Text("Save") } },
            dismissButton = { TextButton(onClick = { editMem = -1 }) { Text("Cancel") } }
        )
    }
}

@Composable
private fun AudioTab(s: RadioState, vm: QmxViewModel) {
    val a by vm.audio.state.collectAsStateWithLifecycle()
    val on by vm.audioOn.collectAsStateWithLifecycle()
    val phoneMic by vm.phoneMicTx.collectAsStateWithLifecycle()
    val rxGain by vm.rxGain.collectAsStateWithLifecycle()
    val micGain by vm.micGain.collectAsStateWithLifecycle()
    val ctx = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    // Mic permission is required; notification permission (Android 13+) is optional:
    // without it the background service still runs, the notification is just hidden.
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { res ->
        val ok = res[Manifest.permission.RECORD_AUDIO] == true ||
            ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED
        denied = !ok
        if (ok) vm.userSetAudio(true)
    }
    fun enable(v: Boolean) {
        if (!v) return vm.userSetAudio(false)
        val needed = buildList {
            if (ContextCompat.checkSelfPermission(ctx, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.RECORD_AUDIO)
            if (Build.VERSION.SDK_INT >= 33 &&
                ContextCompat.checkSelfPermission(ctx, Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED)
                add(Manifest.permission.POST_NOTIFICATIONS)
        }
        if (needed.isEmpty()) vm.userSetAudio(true) else permission.launch(needed.toTypedArray())
    }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        SettingSwitch(
            "Phone audio",
            (if (a.radioFound) "QMX sound card: ${a.radioName.ifBlank { "found" }}"
            else "QMX sound card not detected yet (plug in the radio)") +
                ". Keeps playing in the background and with the screen off.",
            on
        ) { enable(it) }
        if (denied) Text("Microphone permission is needed to capture the radio's audio.", color = TxRed, fontSize = 13.sp)
        a.error?.let { if (on) Text(it, color = Amber, fontSize = 13.sp) }

        Section("Receive audio to") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                a.outputs.forEach { d ->
                    FilterChip(selected = d.id == a.outputSel, onClick = { vm.setOutput(d.id) }, label = { Text(d.name) })
                }
            }
        }
        Section("Speaker volume  ×%.1f".format(rxGain)) {
            ValueSlider(value = rxGain, onValueChange = vm::setRxGain, valueRange = 0f..6f)
            Meter("RX", a.rxLevel, if (a.running && !a.transmitting) "%.0f%%".format(a.rxLevel * 100) else "--", Color(0xFF66BB6A))
        }

        HorizontalDivider()

        SettingSwitch(
            "Transmit with phone mic",
            "PTT sends the mic to the QMX over USB (sets SSB source to USB with SS0;). Use LSB or USB mode.",
            phoneMic
        ) { vm.setPhoneMicTx(it) }
        if (phoneMic) {
            Section("Microphone") {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    a.mics.forEach { d ->
                        FilterChip(selected = d.id == a.micSel, onClick = { vm.setMic(d.id) }, label = { Text(d.name) })
                    }
                }
            }
            Section("Mic gain  ×%.1f".format(micGain)) {
                ValueSlider(value = micGain, onValueChange = vm::setMicGain, valueRange = 0f..6f)
                Meter(
                    "MIC", a.micLevel,
                    if (a.transmitting) "%.0f%%".format(a.micLevel * 100) else "PTT",
                    if (a.micLevel > 0.95f) TxRed else Amber
                )
            }
            if (s.mode != 1 && s.mode != 2 && s.connected) {
                Text("The radio is not in LSB/USB mode.", color = Amber, fontSize = 13.sp)
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    OutlinedButton(enabled = !s.tuning, onClick = { vm.setMode(Cat.Mode.LSB) }) { Text("LSB") }
                    OutlinedButton(enabled = !s.tuning, onClick = { vm.setMode(Cat.Mode.USB) }) { Text("USB") }
                }
            }
            Text(
                "Tip: set mic gain so the meter peaks around 50–70% while talking; use the radio's SWR/power meter to check. " +
                    "Receive audio is muted while transmitting, so there is no feedback.",
                fontSize = 12.sp, color = Color.Gray
            )
        }
        Spacer(Modifier.height(24.dp))
    }
}

@Composable
private fun AntennaTab(s: RadioState, vm: QmxViewModel) {
    val sw by vm.sweep.collectAsStateWithLifecycle()
    val licence by vm.licence.collectAsStateWithLifecycle()
    val wire by vm.wireLength.collectAsStateWithLifecycle()
    val bands = remember(licence) { vm.sweepBands() }
    val current = s.activeFreq
    var bandName by rememberSaveable(licence) {
        mutableStateOf(bands.firstOrNull { current in it.lowHz..it.highHz }?.name ?: bands.firstOrNull()?.name ?: "")
    }
    val band = bands.firstOrNull { it.name == bandName }
    var targetText by rememberSaveable(bandName) {
        val t = band?.let { b -> if (current in b.lowHz..b.highHz) current else (b.lowHz + b.highHz) / 2 } ?: 0L
        mutableStateOf(if (t > 0) "%.1f".format(t / 1000.0) else "")
    }
    val target = Cat.parseUserFreq(targetText)?.takeIf { band != null && it in band.lowHz..band.highHz }
    var confirm by remember { mutableStateOf(false) }

    Column(
        Modifier
            .fillMaxSize()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 12.dp, vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Text(
            "Sweeps the band with the QMX's SWR tune mode to find where your end-fed antenna is resonant, " +
                "and tells you whether the wire is too long or too short.",
            fontSize = 13.sp, color = Color.Gray
        )
        Section("Band (${licence.label})") {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                bands.forEach { b ->
                    FilterChip(
                        selected = b.name == bandName, enabled = !sw.running,
                        onClick = { bandName = b.name }, label = { Text(b.name) }
                    )
                }
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            OutlinedTextField(
                targetText, { targetText = it }, modifier = Modifier.weight(1f),
                label = { Text("Target") }, suffix = { Text("kHz") }, singleLine = true,
                enabled = !sw.running, isError = targetText.isNotBlank() && target == null,
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
            )
            OutlinedTextField(
                wire, vm::setWireLength, modifier = Modifier.weight(1f),
                label = { Text("Wire length") }, suffix = { Text("m") }, singleLine = true,
                enabled = !sw.running, placeholder = { Text("optional") },
                keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal)
            )
        }
        if (sw.running) {
            Button(
                onClick = vm::stopSweep, modifier = Modifier.fillMaxWidth(),
                colors = ButtonDefaults.buttonColors(containerColor = TxRed, contentColor = Color.White)
            ) { Text("Stop sweep (${sw.points.size}/${sw.total})") }
            LinearProgressIndicator(
                progress = { if (sw.total > 0) sw.points.size / sw.total.toFloat() else 0f },
                modifier = Modifier.fillMaxWidth(), drawStopIndicator = {}
            )
        } else {
            Button(
                onClick = { confirm = true }, modifier = Modifier.fillMaxWidth(),
                enabled = s.connected && band != null && target != null && !s.ptt
            ) { Text("Start sweep") }
        }

        sw.message?.let { Text(it, color = Amber, fontSize = 13.sp) }
        if (sw.points.isNotEmpty() && sw.band != null) SwrChart(sw)
        if (!sw.running) sw.verdict?.let { VerdictCard(it, sw.targetHz) }

        Text(
            "Tips: for a multiband EFHW, trim on the lowest band first; the higher bands follow. " +
                "Cut a little less than suggested and sweep again. Readings change with the antenna's height " +
                "and surroundings, so measure it where you will use it.",
            fontSize = 12.sp, color = Color.Gray
        )
        Spacer(Modifier.height(24.dp))
    }

    if (confirm && band != null && target != null) AlertDialog(
        onDismissRequest = { confirm = false },
        title = { Text("Transmit to sweep ${band.name}?") },
        text = {
            Text(
                "The QMX will key SWR tune mode briefly at 21 frequencies between " +
                    "${Cat.formatFreq(band.lowHz + 2_000)} and ${Cat.formatFreq(band.highHz - 2_000)} " +
                    "(about 20 seconds). Only use this with your antenna connected and the frequencies clear."
            )
        },
        confirmButton = {
            TextButton(onClick = { confirm = false; vm.startSweep(band, target) }) { Text("Transmit and sweep") }
        },
        dismissButton = { TextButton(onClick = { confirm = false }) { Text("Cancel") } }
    )
}

@Composable
private fun SwrChart(sw: SweepState) {
    val band = sw.band ?: return
    val maxSwr = 5.0
    val res = sw.verdict?.resonanceHz
    Column {
        Canvas(
            Modifier
                .fillMaxWidth()
                .height(180.dp)
                .clip(RoundedCornerShape(8.dp))
                .background(Color(0xFF0C0E10))
        ) {
            val padL = 8.dp.toPx(); val padR = 8.dp.toPx(); val padT = 8.dp.toPx(); val padB = 8.dp.toPx()
            val w = size.width - padL - padR; val h = size.height - padT - padB
            fun x(hz: Long) = padL + w * ((hz - band.lowHz).toFloat() / (band.highHz - band.lowHz))
            fun y(swr: Double) = padT + h * (1f - ((swr.coerceIn(1.0, maxSwr) - 1.0) / (maxSwr - 1.0)).toFloat())
            listOf(1.5, 2.0, 3.0).forEach { g ->
                drawLine(Color(0xFF2A2F35), Offset(padL, y(g)), Offset(padL + w, y(g)), 1.dp.toPx())
            }
            if (sw.targetHz > 0) drawLine(Amber, Offset(x(sw.targetHz), padT), Offset(x(sw.targetHz), padT + h), 2.dp.toPx())
            res?.let { drawLine(Color(0xFF80CBC4), Offset(x(it), padT), Offset(x(it), padT + h), 1.dp.toPx()) }
            val pts = sw.points.filter { it.swr != null }
            for (i in 1 until pts.size) {
                drawLine(
                    Color(0xFF66BB6A),
                    Offset(x(pts[i - 1].hz), y(pts[i - 1].swr!!)), Offset(x(pts[i].hz), y(pts[i].swr!!)),
                    2.5.dp.toPx(), StrokeCap.Round
                )
            }
            pts.forEach { drawCircle(Color(0xFF66BB6A), 3.dp.toPx(), Offset(x(it.hz), y(it.swr!!))) }
            sw.points.filter { it.swr == null }.forEach {
                drawCircle(TxRed, 3.dp.toPx(), Offset(x(it.hz), padT + 3.dp.toPx()))
            }
        }
        Row(Modifier.fillMaxWidth()) {
            Text(Cat.formatFreq(band.lowHz), fontSize = 11.sp, color = Color.Gray, fontFamily = FontFamily.Monospace)
            Spacer(Modifier.weight(1f))
            Text("SWR 1 to 5 · lines at 1.5, 2, 3", fontSize = 11.sp, color = Color.Gray)
            Spacer(Modifier.weight(1f))
            Text(Cat.formatFreq(band.highHz), fontSize = 11.sp, color = Color.Gray, fontFamily = FontFamily.Monospace)
        }
        Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            Text("━ target", color = Amber, fontSize = 11.sp)
            if (res != null) Text("━ resonance", color = Color(0xFF80CBC4), fontSize = 11.sp)
            if (sw.points.any { it.swr == null }) Text("● no reading", color = TxRed, fontSize = 11.sp)
        }
    }
}

@Composable
private fun VerdictCard(v: Antenna.Verdict, targetHz: Long) {
    val res = v.resonanceHz?.let { Cat.formatFreq(it) } ?: "--"
    val swr = v.minSwr?.let { "%.2f".format(it) } ?: "--"
    val cm = v.cutMetres?.let { Math.round(kotlin.math.abs(it) * 100) }
    val (title, color, detail) = when (v.kind) {
        Antenna.Kind.OK -> Triple("On target", Color(0xFF66BB6A),
            "Resonance at $res (SWR $swr), within 0.5 % of ${Cat.formatFreq(targetHz)}. Leave it as it is.")
        Antenna.Kind.TOO_LONG -> Triple("Too long: shorten it", Amber,
            "Resonance at $res (SWR $swr) is below the target ${Cat.formatFreq(targetHz)}. " +
                (cm?.let { "Cut about $it cm off the end." } ?: "Enter the wire length for a cut estimate."))
        Antenna.Kind.TOO_SHORT -> Triple("Too short: lengthen it", Amber,
            "Resonance at $res (SWR $swr) is above the target ${Cat.formatFreq(targetHz)}. " +
                (cm?.let { "Add about $it cm of wire." } ?: "Enter the wire length for an estimate."))
        Antenna.Kind.BELOW_BAND -> Triple("Much too long", TxRed,
            "The SWR keeps falling towards the bottom of the band, so the resonance is below it. " +
                "Shorten the wire by a few percent and sweep again.")
        Antenna.Kind.ABOVE_BAND -> Triple("Much too short", TxRed,
            "The SWR keeps falling towards the top of the band, so the resonance is above it. " +
                "Add a few percent of wire and sweep again.")
        Antenna.Kind.NO_RESONANCE -> Triple("No clear resonance", TxRed,
            "The lowest SWR is $swr at $res. That is too high to trim by length: check the matching " +
                "transformer, the counterpoise/coax and the connections first.")
        Antenna.Kind.FLAT -> Triple("No dip in the SWR", Amber,
            "The SWR stays around $swr across the whole sweep, so there is no resonance to measure. " +
                "That looks like a dummy load, a missing antenna, or a very broadband match.")
        Antenna.Kind.NO_DATA -> Triple("Not enough readings", TxRed,
            "The sweep did not get enough SWR readings to judge the antenna.")
    }
    Column(
        Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(10.dp))
            .background(color.copy(alpha = 0.12f))
            .border(1.dp, color, RoundedCornerShape(10.dp))
            .padding(14.dp)
    ) {
        Text(title, color = color, fontWeight = FontWeight.Bold, fontSize = 20.sp)
        Spacer(Modifier.height(4.dp))
        Text(detail, fontSize = 14.sp, lineHeight = 19.sp)
    }
}

@Composable
private fun ConsoleTab(vm: QmxViewModel) {
    val log by vm.log.collectAsStateWithLifecycle()
    val s by vm.state.collectAsStateWithLifecycle()
    var cmd by rememberSaveable { mutableStateOf("") }
    val listState = rememberLazyListState()
    // Key on the newest line's id: the log is capped, so its size stops changing at the cap.
    LaunchedEffect(log.lastOrNull()?.id) { if (log.isNotEmpty()) listState.animateScrollToItem(log.size - 1) }
    Column(Modifier.fillMaxSize().padding(12.dp)) {
        Text(
            "Send any CAT command, e.g. VN; FA; MD3; KS022; MMAUDIO|AGC SETTINGS|THRESHOLD S;",
            fontSize = 12.sp, color = Color.Gray
        )
        LazyColumn(
            state = listState,
            modifier = Modifier
                .weight(1f)
                .fillMaxWidth()
                .padding(vertical = 8.dp)
                .clip(RoundedCornerShape(6.dp))
                .background(Color(0xFF0C0E10))
                .padding(8.dp)
        ) {
            items(log, key = { it.id }) { l ->
                Text(
                    (if (l.out) "> " else "< ") + l.text,
                    fontFamily = FontFamily.Monospace, fontSize = 13.sp,
                    color = if (l.out) Amber else LcdText
                )
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically) {
            OutlinedTextField(
                cmd, { cmd = it.replace("\n", "") },
                modifier = Modifier.weight(1f),
                singleLine = true,
                placeholder = { Text("FA;") },
                keyboardOptions = KeyboardOptions(capitalization = KeyboardCapitalization.Characters, imeAction = ImeAction.Send),
                keyboardActions = KeyboardActions(onSend = { vm.rawCommand(cmd); cmd = "" })
            )
            Spacer(Modifier.width(8.dp))
            Button(enabled = s.connected, onClick = { vm.rawCommand(cmd); cmd = "" }) { Text("Send") }
        }
    }
}

// ------------------------------------------------------------------ widgets

@Composable
private fun Section(title: String, content: @Composable ColumnScope.() -> Unit) {
    Column {
        Text(title, fontSize = 13.sp, color = Color.Gray, modifier = Modifier.padding(bottom = 6.dp))
        content()
    }
}

@Composable
private fun ChipRow(options: List<Pair<Long, String>>, selected: Long, onSelect: (Long) -> Unit) {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        options.forEach { (v, l) ->
            FilterChip(selected = v == selected, onClick = { onSelect(v) }, label = { Text(l) })
        }
    }
}

@Composable
private fun StepButton(label: String, enabled: Boolean, onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick, enabled = enabled,
        modifier = Modifier.size(64.dp), shape = CircleShape, contentPadding = PaddingValues(0.dp)
    ) { Text(label, fontSize = 28.sp) }
}

@Composable
private fun SettingSwitch(title: String, desc: String, checked: Boolean, onChange: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().padding(vertical = 4.dp), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text(title, fontSize = 15.sp)
            Text(desc, fontSize = 12.sp, color = Color.Gray)
        }
        Switch(checked = checked, onCheckedChange = onChange)
    }
}

/** A slider that always shows [value]; rememberSliderState() would only use it as the starting position. */
@Composable
private fun ValueSlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    valueRange: ClosedFloatingPointRange<Float>,
    enabled: Boolean = true,
    onValueChangeFinished: (() -> Unit)? = null,
) {
    val state = remember(valueRange) { SliderState(value, trackRange = valueRange) }
    state.value = value
    Slider(state = state, onValueChange = onValueChange, enabled = enabled, onValueChangeFinished = onValueChangeFinished)
}

/** A slider that follows the radio's value but only sends a command when released. */
@Composable
private fun SendOnRelease(value: Int, range: IntRange, enabled: Boolean, onSet: (Int) -> Unit) {
    var dragging by remember { mutableStateOf<Float?>(null) }
    ValueSlider(
        value = dragging ?: value.toFloat().coerceIn(range.first.toFloat(), range.last.toFloat()),
        onValueChange = { dragging = it },
        onValueChangeFinished = { dragging?.let { onSet(it.roundToInt()) }; dragging = null },
        valueRange = range.first.toFloat()..range.last.toFloat(),
        enabled = enabled,
    )
}

/** Rotary knob: drag in a circle; 36 detents per turn, each one tuning step. */
@Composable
private fun TuningKnob(enabled: Boolean, onSteps: (Int) -> Unit) {
    val haptic = LocalHapticFeedback.current
    var angle by remember { mutableFloatStateOf(0f) }
    val currentOnSteps by rememberUpdatedState(onSteps)
    val detent = 10f
    Canvas(
        Modifier
            .size(170.dp)
            .pointerInput(enabled) {
                if (!enabled) return@pointerInput
                var last = 0f
                var acc = 0f
                detectDragGestures(
                    onDragStart = { p ->
                        last = atan2(p.y - size.height / 2f, p.x - size.width / 2f) * 180f / PI.toFloat()
                        acc = 0f
                    },
                    onDrag = { change, _ ->
                        val p = change.position
                        val a = atan2(p.y - size.height / 2f, p.x - size.width / 2f) * 180f / PI.toFloat()
                        var d = a - last
                        if (d > 180f) d -= 360f
                        if (d < -180f) d += 360f
                        last = a
                        acc += d
                        angle += d
                        val steps = (acc / detent).toInt()
                        if (steps != 0) {
                            acc -= steps * detent
                            currentOnSteps(steps)
                            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                        }
                        change.consume()
                    }
                )
            }
    ) {
        val r = size.minDimension / 2f
        val c = center
        drawCircle(Color(0xFF2A2F35), r)
        drawCircle(Color(0xFF3A4048), r * 0.86f)
        drawCircle(if (enabled) Amber.copy(alpha = 0.5f) else Color.DarkGray, r, style = Stroke(3f))
        for (i in 0 until 36) {
            val t = ((i * 10f + angle) * PI / 180f).toFloat()
            drawLine(
                Color(0xFF555C66),
                Offset(c.x + cos(t) * r * 0.88f, c.y + sin(t) * r * 0.88f),
                Offset(c.x + cos(t) * r * 0.97f, c.y + sin(t) * r * 0.97f),
                strokeWidth = 2f
            )
        }
        val t = ((angle - 90f) * PI / 180f).toFloat()
        drawCircle(
            if (enabled) Amber else Color.Gray, r * 0.09f,
            Offset(c.x + cos(t) * r * 0.62f, c.y + sin(t) * r * 0.62f)
        )
        drawLine(Color(0xFF22262B), Offset(c.x - r * 0.15f, c.y), Offset(c.x + r * 0.15f, c.y), 4f, StrokeCap.Round)
    }
}

@Composable
private fun FreqDialog(current: Long, onDismiss: () -> Unit, onSet: (Long) -> Unit) {
    var text by remember { mutableStateOf(if (current > 0) "%.3f".format(current / 1000.0) else "") }
    val parsed = Cat.parseUserFreq(text)
    val valid = parsed?.takeIf { Cat.isTunable(it) }
    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Frequency") },
        text = {
            Column {
                OutlinedTextField(
                    text, { text = it },
                    singleLine = true,
                    suffix = { Text("kHz") },
                    isError = parsed != null && valid == null,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Decimal, imeAction = ImeAction.Done),
                    keyboardActions = KeyboardActions(onDone = { valid?.let(onSet) })
                )
                Text(
                    when {
                        valid != null -> Cat.formatFreq(valid) + " Hz"
                        parsed != null -> "Outside ${Cat.formatFreq(Cat.MIN_HZ)} to ${Cat.formatFreq(Cat.MAX_HZ)} Hz"
                        else -> "Enter kHz (7074) or MHz (7.074)"
                    },
                    fontSize = 12.sp, color = Color.Gray, modifier = Modifier.padding(top = 6.dp)
                )
            }
        },
        confirmButton = { TextButton(enabled = valid != null, onClick = { valid?.let(onSet) }) { Text("Set") } },
        dismissButton = { TextButton(onClick = onDismiss) { Text("Cancel") } }
    )
}
