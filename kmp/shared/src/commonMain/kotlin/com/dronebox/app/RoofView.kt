package com.dronebox.app

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import kotlin.math.floor

/** Segments in the travel bar. Cosmetic: the dock has no position, only its two ends. */
private const val SLOTS = 6

/**
 * The roof's travel as a bar from "down" at the bottom to "up" at the top.
 *
 * There is no position sensor, so the bar never claims one. It lights only
 * the end the dock has confirmed: the GPIO9 switch at the bottom, or the
 * current drop at the top. Between the two it stays amber and unfilled.
 * While the motor runs, a pulse travels the way the roof is going, so
 * "moving" reads at a glance from across the bench.
 */
@Composable
fun RoofGauge(status: DockStatus?, modifier: Modifier = Modifier) {
    val state = status?.roofState()
    val running = state == RoofState.GoingUp || state == RoofState.GoingDown

    val transition = rememberInfiniteTransition()
    val phase by transition.animateFloat(
        initialValue = 0f,
        targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1200, easing = LinearEasing)),
    )
    val sweep = floor(phase * SLOTS).toInt().coerceIn(0, SLOTS - 1)
    val pulseAt = if (state == RoofState.GoingDown) SLOTS - 1 - sweep else sweep

    Column(modifier, verticalArrangement = Arrangement.spacedBy(5.dp)) {
        for (slot in SLOTS - 1 downTo 0) {
            val top = slot == SLOTS - 1
            val bottom = slot == 0
            val target = when {
                state == null -> Dock.Raised
                state == RoofState.Fault -> Dock.Stop.copy(alpha = if (top || bottom) 0.30f else 0.14f)
                running && slot == pulseAt -> Dock.Warn
                running -> Dock.Warn.copy(alpha = 0.14f)
                state == RoofState.Up && top -> Dock.Ok
                state == RoofState.Up -> Dock.Ok.copy(alpha = 0.30f)
                state == RoofState.Down && bottom -> Dock.Ok
                state == RoofState.Down -> Dock.Raised
                else -> Dock.Warn.copy(alpha = 0.08f)
            }
            val fill by animateColorAsState(target, tween(if (running) 120 else 260))
            val unknown = state == RoofState.Between
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    when { top -> "up"; bottom -> "down"; else -> "" },
                    color = Dock.Faint,
                    fontSize = 11.sp,
                    textAlign = TextAlign.End,
                    modifier = Modifier.width(34.dp),
                )
                Spacer(Modifier.width(10.dp))
                Box(
                    Modifier
                        .weight(1f)
                        .height(22.dp)
                        .clip(RoundedCornerShape(6.dp))
                        .background(fill)
                        .then(
                            if (unknown) Modifier.border(1.dp, Dock.Warn.copy(alpha = 0.35f), RoundedCornerShape(6.dp))
                            else Modifier
                        ),
                )
            }
        }
    }
}

/** The headline beside the gauge: where the roof is, and what that means. */
@Composable
fun RoofReadout(status: DockStatus?, modifier: Modifier = Modifier) {
    val (big, color, caption) = when (status?.roofState()) {
        null -> Triple("–", Dock.Faint, "Waiting for the dock")
        RoofState.GoingUp -> Triple(
            "UP…", Dock.Warn,
            (if (status.rawHold) "Raw hold A. " else "Going up. ") +
                (status.upStopSeconds()?.let { "Auto-stop in $it s, unless the current drops first." }
                    ?: "Stops when the current drops at the top."),
        )
        RoofState.GoingDown -> Triple(
            "DOWN…", Dock.Warn,
            (if (status.rawHold) "Raw hold B. " else "Going down. ") + "Stops at the down switch.",
        )
        RoofState.Down -> Triple("DOWN", Dock.Ok, "At the down switch.")
        RoofState.Up -> Triple("UP", Dock.Ok, "Up. The current dropped at the top.")
        RoofState.Between -> Triple("?", Dock.Warn, "Between the ends. The dock has no position, only its two ends.")
        RoofState.Fault -> Triple("FAULT", Dock.Stop, "The driver reported a fault (IS high) and the actuator stopped.")
    }
    Column(modifier) {
        Text("STATE", color = Dock.Dim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)
        Text(big, color = color, fontSize = 44.sp, fontWeight = FontWeight.Bold, fontFamily = Dock.Mono, lineHeight = 52.sp, maxLines = 1)
        Text(caption, color = Dock.Dim, fontSize = 14.sp, lineHeight = 19.sp)
    }
}

/**
 * Roof-up drive current, from the BTS7960's R_IS. Shown all the time, as the
 * dock's own page does: it is what RUN_MA and STOP_MA get tuned from.
 */
@Composable
fun CurrentReadout(status: DockStatus?, modifier: Modifier = Modifier) {
    Column(modifier) {
        Text("CURRENT", color = Dock.Dim, fontSize = 11.sp, fontWeight = FontWeight.SemiBold, letterSpacing = 1.4.sp)
        Row(verticalAlignment = Alignment.Bottom) {
            Text(
                status?.let { "${it.currentMa}" } ?: "–",
                color = Dock.Text, fontSize = 22.sp, fontWeight = FontWeight.Bold, fontFamily = Dock.Mono,
            )
            Spacer(Modifier.width(4.dp))
            Text("mA", color = Dock.Dim, fontSize = 13.sp, modifier = Modifier.padding(bottom = 3.dp))
            if (status != null) {
                Spacer(Modifier.width(10.dp))
                Text(
                    "IS ${status.isMv} mV", color = Dock.Faint, fontSize = 12.sp, fontFamily = Dock.Mono,
                    modifier = Modifier.padding(bottom = 3.dp),
                )
            }
        }
    }
}

/** The tag in the Roof panel's header. */
@Composable
@ReadOnlyComposable
fun roofLabel(status: DockStatus): Pair<String, Color> = when (status.roofState()) {
    RoofState.GoingUp -> (if (status.rawHold) "Raw hold A" else "Extending") to Dock.Motion
    RoofState.GoingDown -> (if (status.rawHold) "Raw hold B" else "Retracting") to Dock.Motion
    RoofState.Fault -> "Driver fault" to Dock.Stop
    RoofState.Up, RoofState.Down, RoofState.Between -> "Stopped" to Dock.Dim
}

/** A compact word and colour for one end of travel. */
@Composable
@ReadOnlyComposable
fun endLabel(end: EndState): Pair<String, Color> = when (end) {
    EndState.Clear -> "clear" to Dock.Dim
    EndState.Pressed -> "pressed" to Dock.Warn
    EndState.Blocked -> "blocked" to Dock.Warn
}
