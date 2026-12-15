package com.dronebox.app

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawing
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.windowInsetsPadding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.navigationevent.NavigationEventInfo
import androidx.navigationevent.compose.NavigationBackHandler
import androidx.navigationevent.compose.rememberNavigationEventState

/** Speed presets, as the dock's own page offers them. '0' means 100 %, not zero. */
private val SPEEDS = listOf(50 to '5', 70 to '7', 90 to '9', 100 to '0')

private enum class Page { Control, Settings, Manual }

@Composable
fun ControlScreen(
    session: DockSession,
    themeMode: ThemeMode,
    onThemeMode: (ThemeMode) -> Unit,
    onDisconnect: () -> Unit,
) {
    val state by session.state.collectAsState()
    var page by remember { mutableStateOf(Page.Control) }

    // Poll only while the app is visible. Going to the background stops the
    // poll, and with it the dead-man, so the dock stops a running motor on its
    // own -- the safe outcome when nobody is looking at the controls.
    //
    // This sits above both pages on purpose: opening Settings must not stop
    // the poll, or the dock would halt a move just because the operator
    // looked at the Wi-Fi form.
    LifecycleStartEffect(session) {
        session.start()
        onStopOrDispose { session.pause() }
    }

    // The system back gesture steps back a page rather than leaving the app.
    NavigationBackHandler(
        state = rememberNavigationEventState(NavigationEventInfo.None),
        isBackEnabled = page != Page.Control,
        onBackCompleted = { page = if (page == Page.Manual) Page.Settings else Page.Control },
    )

    BoxWithConstraints(Modifier.fillMaxSize().background(Dock.Bg).windowInsetsPadding(WindowInsets.safeDrawing)) {
        val wide = maxWidth >= 860.dp
        when (page) {
            Page.Control -> ControlPage(state, session, wide, onSettings = { page = Page.Settings })
            Page.Settings -> SettingsScreen(
                state, session, themeMode, onThemeMode,
                onBack = { page = Page.Control }, onDisconnect = onDisconnect,
                onManual = { page = Page.Manual },
            )
            Page.Manual -> ManualPage(state, session, wide, onBack = { page = Page.Settings })
        }
    }
}

/**
 * Open, Close and Stop (spec 005), and what the dock reports. The step by
 * step buttons are on the Manual page, behind Settings.
 */
@Composable
private fun ControlPage(state: DockState, session: DockSession, wide: Boolean, onSettings: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 1180.dp).fillMaxWidth().padding(ScreenPadding),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                TopBar(state, onSettings)
                LinkBanner(state)
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            BoxPanel(state, session, buttons = true)
                            ActivityPanel(state)
                        }
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            RoofPanel(state)
                            LimitsPanel(state)
                        }
                    }
                } else {
                    BoxPanel(state, session, buttons = false)
                    RoofPanel(state)
                    LimitsPanel(state)
                    ActivityPanel(state)
                }
            }
        }
        // On a phone Open / Stop / Close never scroll away.
        if (!wide) BoxBar(state, session)
    }
}

/** What the box is doing, as one word, and which sequence step is running. */
@Composable
private fun boxHeadline(state: DockState): Pair<String, androidx.compose.ui.graphics.Color> {
    val routine = state.routine
    if (routine != null) {
        val word = if (routine.goal == Goal.Open) "Opening" else "Closing"
        return (routine.issued?.let { "$word · ${it.doing}" } ?: word) to Dock.Motion
    }
    val box = state.status?.box() ?: return "Waiting for the dock" to Dock.Dim
    return box.label to when (box) {
        BoxState.Closed -> Dock.Text
        BoxState.Open -> Dock.Ok
        BoxState.Moving -> Dock.Motion
        BoxState.PartOpen -> Dock.Warn
        BoxState.Fault -> Dock.Stop
    }
}

private fun openCloseOf(state: DockState): OpenClose =
    openClose(state.status, state.controlsFrozen, state.link == LinkState.Live, state.routine)

/** The first reason Open or Close is held off; "Already closed" is not worth a warning. */
private fun boxReason(c: OpenClose): String? =
    listOfNotNull(c.openWhy, c.closeWhy).firstOrNull { it != WHY_ALREADY_OPEN && it != WHY_ALREADY_CLOSED }

/** Close / STOP / Open. STOP is never disabled. */
@Composable
private fun BoxButtons(state: DockState, session: DockSession, height: androidx.compose.ui.unit.Dp) {
    val c = openCloseOf(state)
    val goal = state.routine?.goal
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        ControlButton(
            "Close", Glyph.Down, session::closeBox, Modifier.weight(1f),
            tone = if (goal == Goal.Close) Tone.Active else Tone.Neutral, enabled = c.close, height = height,
        )
        ControlButton("STOP", Glyph.Stop, session::stop, Modifier.weight(1.3f), tone = Tone.Stop, enabled = c.stop, height = height)
        ControlButton(
            "Open", Glyph.Up, session::openBox, Modifier.weight(1f),
            tone = if (goal == Goal.Open) Tone.Active else Tone.Neutral, enabled = c.open, height = height,
        )
    }
}

@Composable
private fun BoxPanel(state: DockState, session: DockSession, buttons: Boolean) {
    val (headline, color) = boxHeadline(state)
    val reason = boxReason(openCloseOf(state))
    Panel("Box") {
        Text(headline, color = color, fontSize = 26.sp, fontWeight = FontWeight.Bold)
        if (buttons) BoxButtons(state, session, 84.dp)
        Hint(
            reason ?: "Open raises the roof to the top, then turns the stepper out to its clockwise end. " +
                "Close parks the stepper, then lowers the roof. STOP stops both motors and the sequence.",
            warn = reason != null,
        )
    }
}

@Composable
private fun BoxBar(state: DockState, session: DockSession) {
    val reason = boxReason(openCloseOf(state))
    Column(Modifier.fillMaxWidth().background(Dock.Surface)) {
        HorizontalDivider(color = Dock.Line)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (reason != null) Hint(reason, warn = true)
            BoxButtons(state, session, 72.dp)
        }
    }
}

/**
 * Today's step by step buttons, for recovery and testing (spec 005, FR-9),
 * with the spec 004 interlock unchanged. Any of them cancels a running
 * Open or Close.
 */
@Composable
private fun ManualPage(state: DockState, session: DockSession, wide: Boolean, onBack: () -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Box(Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()), contentAlignment = Alignment.TopCenter) {
            Column(
                Modifier.widthIn(max = 1180.dp).fillMaxWidth().padding(ScreenPadding),
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(Glyph.Back, "Back", onBack)
                    Spacer(Modifier.width(12.dp))
                    Text("Manual controls", color = Dock.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold, modifier = Modifier.weight(1f))
                    LinkPill(state.link)
                }
                LinkBanner(state)
                if (wide) {
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            RoofPanel(state)
                            LimitsPanel(state)
                            ActivityPanel(state)
                        }
                        Column(Modifier.weight(1.15f), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                            DrivePanel(state, session)
                            StepperPanel(state, session)
                            SpeedPanel(state, session)
                        }
                    }
                } else {
                    RoofPanel(state)
                    StepperPanel(state, session)
                    SpeedPanel(state, session)
                    LimitsPanel(state)
                    ActivityPanel(state)
                }
            }
        }
        // On a phone the drive controls never scroll away: STOP is always
        // one tap from wherever the operator has scrolled to.
        if (!wide) DriveBar(state, session)
    }
}

@Composable
private fun TopBar(state: DockState, onSettings: () -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Box(
            Modifier.size(42.dp).clip(RoundedCornerShape(12.dp)).background(Dock.Ok.copy(alpha = 0.12f)),
            contentAlignment = Alignment.Center,
        ) { GlyphIcon(Glyph.Lift, Dock.Ok, size = 24.dp) }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f)) {
            Text("Dock", color = Dock.Text, fontSize = 20.sp, fontWeight = FontWeight.Bold)
            // Which way the app reaches the dock, so nobody mistakes a
            // Bluetooth session for Wi-Fi or the other way round (FR-3).
            Text(
                "${state.kind.label} · ${state.host.substringAfter("://")}",
                color = Dock.Dim, fontSize = 12.sp, fontFamily = Dock.Mono,
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        LinkPill(state.link)
        Spacer(Modifier.width(8.dp))
        IconButton(Glyph.Gear, "Settings", onSettings)
    }
}

@Composable
internal fun LinkPill(link: LinkState) = when (link) {
    LinkState.Connecting -> Pill("Connecting", Dock.Warn)
    LinkState.Live -> Pill("Live", Dock.Ok)
    LinkState.Lost -> Pill("No contact", Dock.Stop)
    LinkState.Paused -> Pill("Paused", Dock.Dim)
}

@Composable
private fun LinkBanner(state: DockState) {
    val (text, color) = when {
        state.link == LinkState.Lost ->
            "Lost contact. Commands may not arrive. The dock stops the actuator by itself 1.5 s after its last poll." to Dock.Stop
        state.link == LinkState.Connecting && state.status == null ->
            "Reaching ${state.host.substringAfter("://")}…" to Dock.Warn
        else -> return
    }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp)).background(color.copy(alpha = 0.10f)).padding(12.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(RoundedCornerShape(4.dp)).background(color))
        Spacer(Modifier.width(10.dp))
        Text(text, color = color, fontSize = 13.sp, lineHeight = 18.sp)
    }
}

@Composable
private fun RoofPanel(state: DockState) {
    val s = state.status
    Panel(
        "Roof",
        trailing = {
            if (s != null) {
                val (label, color) = roofLabel(s)
                Pill(label, color)
            }
        },
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RoofGauge(s, Modifier.weight(1f))
            Spacer(Modifier.width(20.dp))
            Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                RoofReadout(s)
                CurrentReadout(s)
                if (s != null) Pill("${s.speed}% speed", Dock.Text, dot = false)
            }
        }
    }
}

/** The first reason a drive button is held off, so the operator is never left guessing. */
private fun driveReason(c: Controls): String? = c.retractWhy ?: c.extendWhy

/** Retract / STOP / Extend. STOP is never disabled -- nothing on this screen may take it away. */
@Composable
private fun DriveButtons(state: DockState, session: DockSession, height: androidx.compose.ui.unit.Dp) {
    val s = state.status
    val c = controls(s, state.controlsFrozen)
    val roof = s?.roofState()
    Row(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
        ControlButton(
            "Retract", Glyph.Down, { session.send('r') }, Modifier.weight(1f),
            tone = if (roof == RoofState.GoingDown) Tone.Active else Tone.Neutral, enabled = c.retract, height = height,
        )
        ControlButton("STOP", Glyph.Stop, { session.send('s') }, Modifier.weight(1.3f), tone = Tone.Stop, enabled = c.stop, height = height)
        ControlButton(
            "Extend", Glyph.Up, { session.send('e') }, Modifier.weight(1f),
            tone = if (roof == RoofState.GoingUp) Tone.Active else Tone.Neutral, enabled = c.extend, height = height,
        )
    }
}

@Composable
private fun DrivePanel(state: DockState, session: DockSession) {
    val reason = driveReason(controls(state.status, state.controlsFrozen))
    Panel("Drive") {
        DriveButtons(state, session, 84.dp)
        Hint(
            reason ?: "Extend runs until the current drops at the top, or the auto-stop timer. " +
                "Retract runs until the down switch. STOP stops both motors.",
            warn = reason != null,
        )
    }
}

@Composable
private fun DriveBar(state: DockState, session: DockSession) {
    val reason = driveReason(controls(state.status, state.controlsFrozen))
    Column(Modifier.fillMaxWidth().background(Dock.Surface)) {
        HorizontalDivider(color = Dock.Line)
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            // On a phone the panel hint may be scrolled away; the reason rides with the buttons.
            if (reason != null) Hint(reason, warn = true)
            DriveButtons(state, session, 72.dp)
        }
    }
}

@Composable
private fun StepperPanel(state: DockState, session: DockSession) {
    val s = state.status
    val c = controls(s, state.controlsFrozen)
    val running = s?.stepper == true
    val cw = running && s?.stepperDir == "cw"
    val ccw = running && s?.stepperDir == "ccw"
    Panel(
        "Stepper",
        trailing = { if (s != null) Pill(if (running) "Turning" else "Off", if (running) Dock.Motion else Dock.Dim) },
    ) {
        ReadoutRow(
            "State",
            when {
                s == null -> "–"
                running -> "${if (cw) "clockwise" else "counter-clockwise"} · ${s.stepperRpm} rpm · ${s.stepperSteps} steps"
                else -> "off"
            },
            valueColor = if (running) Dock.Motion else Dock.Dim,
        )
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            ControlButton(
                "Counter", Glyph.RotateCcw, { session.send('w') }, Modifier.weight(1f),
                tone = if (ccw) Tone.Active else Tone.Neutral, enabled = c.ccw,
            )
            ControlButton("Off", null, { session.send('f') }, Modifier.weight(0.8f), enabled = c.stepperOff)
            ControlButton(
                "Clockwise", Glyph.RotateCw, { session.send('c') }, Modifier.weight(1f),
                tone = if (cw) Tone.Active else Tone.Neutral, enabled = c.cw,
            )
        }
        val reason = c.cwWhy ?: c.ccwWhy
        Hint(
            reason ?: "Tap the other direction while it turns to reverse it in place. " +
                "Steps count this run; they are not a position.",
            warn = reason != null,
        )
    }
}

@Composable
private fun LimitsPanel(state: DockState) {
    val ends = state.status?.ends()
    Panel("Limits") {
        @Composable
        fun row(label: String, end: EndState?) {
            if (end == null) ReadoutRow(label, "–", Dock.Faint)
            else endLabel(end).let { (text, color) -> ReadoutRow(label, text, color) }
        }
        row("Roof up (current)", ends?.up)
        row("Roof down switch", ends?.down)
        row("Stepper CCW switch", ends?.ccw)
        row("Stepper CW switch", ends?.cw)
        Hint(
            "Blocked means a switch or the current drop stopped that motion. " +
                "The dock refuses it until the motor has moved the other way.",
        )
    }
}

@Composable
private fun SpeedPanel(state: DockState, session: DockSession) {
    val current = state.status?.speed
    val enabled = controls(state.status, state.controlsFrozen).speed
    Panel("Speed", trailing = { if (current != null) Text("$current%", color = Dock.Dim, fontFamily = Dock.Mono, fontSize = 13.sp) }) {
        Row(
            Modifier.fillMaxWidth().alpha(if (enabled) 1f else 0.45f)
                .clip(RoundedCornerShape(12.dp)).background(Dock.Raised).padding(4.dp),
            horizontalArrangement = Arrangement.spacedBy(4.dp),
        ) {
            for ((pct, cmd) in SPEEDS) {
                val selected = current == pct
                Surface(
                    onClick = { session.send(cmd) },
                    enabled = enabled,
                    modifier = Modifier.weight(1f).height(44.dp),
                    shape = RoundedCornerShape(9.dp),
                    color = if (selected) Dock.Ok.copy(alpha = 0.16f) else Dock.Raised,
                    border = if (selected) BorderStroke(1.dp, Dock.Ok.copy(alpha = 0.7f)) else null,
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            "$pct%",
                            color = if (selected) Dock.Ok else Dock.Dim,
                            fontWeight = if (selected) FontWeight.Bold else FontWeight.Medium,
                            fontSize = 14.sp,
                        )
                    }
                }
            }
        }
        Hint(
            "Below 50% the actuator stalls, so the dock clamps there. A change applies at once, " +
                "and while going up it restarts the auto-stop timer.",
        )
    }
}

@Composable
private fun ActivityPanel(state: DockState) {
    Panel("Activity") {
        if (state.log.isEmpty()) {
            Text("Nothing yet.", color = Dock.Faint, fontSize = 13.sp)
        }
        state.log.forEachIndexed { i, line ->
            // Faults and limit stops keep their colour as they age, so a fault
            // two lines down still reads as one.
            val kind = eventKind(line)
            val accent = when (kind) {
                EventKind.Fault -> Dock.Stop
                EventKind.Warn -> Dock.Warn
                EventKind.Normal -> null
            }
            Row(verticalAlignment = Alignment.Top) {
                Box(
                    Modifier.padding(top = 6.dp).size(6.dp).clip(RoundedCornerShape(3.dp))
                        .background(accent ?: if (i == 0) Dock.Ok else Dock.Line),
                )
                Spacer(Modifier.width(10.dp))
                Text(
                    line,
                    color = accent ?: if (i == 0) Dock.Text else Dock.Dim,
                    fontSize = 13.sp, lineHeight = 18.sp,
                    fontWeight = if (kind == EventKind.Fault) FontWeight.SemiBold else FontWeight.Normal,
                )
            }
        }
    }
}

@Composable
private fun Hint(text: String, warn: Boolean = false) {
    Text(text, color = if (warn) Dock.Warn else Dock.Faint, fontSize = 12.sp, lineHeight = 17.sp)
}
