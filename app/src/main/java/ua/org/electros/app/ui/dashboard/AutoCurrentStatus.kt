package ua.org.electros.app.ui.dashboard

import android.os.SystemClock
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.res.stringResource
import kotlinx.coroutines.delay
import ua.org.electros.app.R
import ua.org.electros.app.domain.balancing.VoltageLoadBalancer

/** What auto-current is doing right now, as shown next to its switch on the main screen. */
internal sealed interface AutoCurrentStatus {
    data object Off : AutoCurrentStatus
    data object NoData : AutoCurrentStatus
    data class Low(val voltage: Int) : AutoCurrentStatus
    /** The current was lowered and is held until the voltage reaches [voltage]. */
    data class Waiting(val voltage: Int) : AutoCurrentStatus
    data object Ok : AutoCurrentStatus
}

/**
 * Mirrors the steps of [VoltageLoadBalancer]: between the low threshold and the first recovery
 * stage the current is held, so "voltage OK" there would wrongly suggest nothing is limited.
 */
internal fun resolveAutoCurrentStatus(
    enabled: Boolean,
    isOnline: Boolean,
    voltage: Int?,
    isCharging: Boolean,
    stationAmperes: Int?,
    lowThreshold: Int,
    highThreshold: Int,
    maxAmperage: Int,
    stationLowVoltageStop: Boolean = false
): AutoCurrentStatus {
    if (!enabled) return AutoCurrentStatus.Off
    if (!isOnline || voltage == null || voltage <= 0) return AutoCurrentStatus.NoData
    // The station's own protection cut the charge on a sag under load; the idle voltage read
    // afterwards can look fine, so "voltage OK" next to "low voltage" in the header would be wrong.
    if (voltage < lowThreshold || stationLowVoltageStop) return AutoCurrentStatus.Low(voltage)
    if (isCharging && stationAmperes != null && stationAmperes < maxAmperage && highThreshold > lowThreshold) {
        val stages = VoltageLoadBalancer.recoveryStages(lowThreshold, highThreshold, maxAmperage)
        val ceiling = VoltageLoadBalancer.ceilingFor(stages, voltage) ?: 0
        if (stationAmperes >= ceiling) {
            // Held at this stage's ceiling: name the voltage of the next stage that allows more.
            val next = stages.firstOrNull { it.floorV > voltage && it.ceilingA > stationAmperes }
            if (next != null) return AutoCurrentStatus.Waiting(next.floorV)
        }
    }
    return AutoCurrentStatus.Ok
}

@Composable
internal fun autoCurrentLabel(status: AutoCurrentStatus): String = when (status) {
    AutoCurrentStatus.Off -> stringResource(R.string.dlb_off_short)
    AutoCurrentStatus.NoData -> stringResource(R.string.dlb_standby)
    is AutoCurrentStatus.Low -> stringResource(R.string.dlb_derating, status.voltage)
    is AutoCurrentStatus.Waiting -> stringResource(R.string.dlb_waiting, status.voltage)
    AutoCurrentStatus.Ok -> stringResource(R.string.dlb_normal)
}

/** How long "sag" stays on screen after the last low reading: two polls of the supervisor. */
internal const val LOW_STATUS_HOLD_MS = 20_000L

/**
 * Keeps "sag" shown for [holdMs] after the last low reading. Auto-current itself waits for two low
 * readings in a row, so a voltage hovering at the threshold would otherwise flip the label between
 * "sag" and "OK" on every poll. Off and no-data are shown at once and end the hold.
 */
internal class LowStatusHold(private val holdMs: Long = LOW_STATUS_HOLD_MS) {
    private var lastLow: AutoCurrentStatus.Low? = null
    private var lastLowAt = 0L

    fun apply(status: AutoCurrentStatus, nowMs: Long): AutoCurrentStatus {
        if (status is AutoCurrentStatus.Low) {
            lastLow = status
            lastLowAt = nowMs
            return status
        }
        val held = lastLow
        if (held != null && (status == AutoCurrentStatus.Ok || status is AutoCurrentStatus.Waiting) &&
            nowMs - lastLowAt < holdMs
        ) {
            return held
        }
        lastLow = null
        return status
    }

    /** When the sag being held runs out, or null when nothing is held. */
    fun heldUntil(): Long? = lastLow?.let { lastLowAt + holdMs }
}

/** [status] with "sag" held on screen for [LOW_STATUS_HOLD_MS]; redraws by itself when the hold ends. */
@Composable
internal fun rememberHeldAutoCurrentStatus(status: AutoCurrentStatus): AutoCurrentStatus {
    val hold = remember { LowStatusHold() }
    var wake by remember { mutableIntStateOf(0) }
    val shown = remember(status, wake) { hold.apply(status, SystemClock.elapsedRealtime()) }
    val until = if (shown != status) hold.heldUntil() else null
    LaunchedEffect(until) {
        if (until != null) {
            delay((until - SystemClock.elapsedRealtime()).coerceAtLeast(0L) + 50L)
            wake++
        }
    }
    return shown
}
