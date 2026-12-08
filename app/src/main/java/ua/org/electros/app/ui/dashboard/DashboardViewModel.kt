package ua.org.electros.app.ui.dashboard

import ua.org.electros.app.diag.DiagLog
import ua.org.electros.app.diag.reason
import androidx.annotation.StringRes
import ua.org.electros.app.R
import ua.org.electros.app.ui.UiText
import android.content.Context
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlin.math.roundToInt
import ua.org.electros.app.data.local.AppSettings
import ua.org.electros.app.data.local.SettingsStore
import ua.org.electros.app.data.local.entity.ChargeSessionEntity
import ua.org.electros.app.data.local.entity.ChargeSliceEntity
import ua.org.electros.app.data.local.entity.SessionStatus
import ua.org.electros.app.data.model.TelemetryData
import ua.org.electros.app.data.repository.ChargeRepository
import ua.org.electros.app.domain.accumulator.EnergyAccumulator
import ua.org.electros.app.service.ChargeMonitorService

data class DashboardUiState(
    val telemetry: TelemetryData? = null,
    val activeSession: ChargeSessionEntity? = null,
    val selectedAmperes: Int = 16,
    val isKwhLimitEnabled: Boolean = false,
    val targetQuotaKwh: Double = 15.0,
    val activeTargetKwh: Double = 0.0,
    val totalDeliveredKwh: Double = 0.0,
    val isOutageActive: Boolean = false,
    val isStopPending: Boolean = false,
    val isStartingOrStopping: Boolean = false,
    val isRefreshing: Boolean = false,
    val isVoltageBalancingEnabled: Boolean = true,
    val voltageLowThreshold: Int = AppSettings.DEFAULT_VOLTAGE_LOW_THRESHOLD,
    val voltageHighThreshold: Int = AppSettings.DEFAULT_VOLTAGE_HIGH_THRESHOLD,
    val voltageMaxAmperage: Int = 12,
    val isDurationTimerEnabled: Boolean = false,
    val targetDurationHours: Int = 2,
    val activeTargetDurationMinutes: Int = 0,
    val accumulatedChargingMs: Long = 0L,
    val lastTickAt: Long = 0L,
    val isScheduleEnabled: Boolean = false,
    val scheduleStartTime: String = "23:00",
    val scheduleStopTime: String = "07:00",
    val isAutoResumeEnabled: Boolean = true,
    val isWoodTheme: Boolean = false,
    val isWoodHiFi: Boolean = false,
    val errorMessage: UiText? = null
)

class DashboardViewModel(
    private val repository: ChargeRepository,
    private val settingsStore: SettingsStore,
    private val isMonitorServiceRunning: () -> Boolean = { ChargeMonitorService.isRunning },
    private val clockMs: () -> Long = { System.currentTimeMillis() }
) : ViewModel() {

    private val _isBusy = MutableStateFlow(false)
    private val _isRefreshing = MutableStateFlow(false)
    private val _errorMessage = MutableStateFlow<UiText?>(null)

    private val _operationState = combine(
        _isBusy,
        _isRefreshing,
        _errorMessage
    ) { busy, refreshing, err ->
        Triple(busy, refreshing, err)
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    private val activeSessionFlow = repository.observeActiveSession()

    @OptIn(ExperimentalCoroutinesApi::class)
    private val activeSlicesFlow = activeSessionFlow.flatMapLatest { session ->
        if (session != null) repository.observeSlicesForSession(session.id) else flowOf(emptyList())
    }

    val uiState: StateFlow<DashboardUiState> = combine(
        repository.telemetryState,
        activeSessionFlow,
        activeSlicesFlow,
        settingsStore.settingsFlow,
        _operationState
    ) { telemetry, activeSession, slices, settings, opState ->
        val (busy, refreshing, rawError) = opState
        // An "offline" banner describes the station at the moment of the failed action; drop it as
        // soon as fresh telemetry shows the station online again instead of leaving it up for good.
        val error = rawError?.takeUnless { telemetry?.isOnline == true && isOfflineError(it) }
        buildUiState(
            telemetry = telemetry,
            activeSession = activeSession,
            slices = slices,
            settings = settings,
            busy = busy,
            refreshing = refreshing,
            error = error
        )
    }.stateIn(
        scope = viewModelScope,
        started = SharingStarted.WhileSubscribed(5000),
        initialValue = buildUiState(
            telemetry = null,
            activeSession = null,
            slices = emptyList(),
            settings = settingsStore.currentSettings(),
            busy = false,
            refreshing = false,
            error = null
        )
    )

    private fun buildUiState(
        telemetry: TelemetryData?,
        activeSession: ChargeSessionEntity?,
        slices: List<ChargeSliceEntity>,
        settings: AppSettings,
        busy: Boolean,
        refreshing: Boolean,
        error: UiText?
    ): DashboardUiState {
        val isLimitEnabled = settings.isKwhLimitEnabled
        val configuredQuota = settings.targetKwhLimit
        val isDlbEnabled = settings.isVoltageBalancingEnabled
        val dlbThreshold = settings.voltageLowThreshold
        val dlbMaxAmperage = settings.voltageMaxAmperage
        val isTimerEnabled = settings.isDurationTimerEnabled
        val durationHours = settings.targetDurationHours
        val isSchedEnabled = settings.isScheduleEnabled
        val schedStart = settings.scheduleStartTime
        val schedStop = settings.scheduleStopTime

        val isOnline = telemetry?.isOnline == true
        val isCharging = telemetry?.isChargingActive == true

        val isTrackedOutage = activeSession?.status in listOf(
            SessionStatus.OUTAGE_DETECTED,
            SessionStatus.OUTAGE_STABILIZING,
            SessionStatus.AUTO_RESUMING
        )
        val isStopPendingSession = activeSession?.status == SessionStatus.STOP_PENDING
        val hasRecordedProgress = activeSession != null && (
            activeSession.totalKwhDelivered > 0.0 ||
                activeSession.accumulatedChargingMs > 0L ||
                activeSession.lastTickAt > 0L
            )
        val isStaleIdleOnlineSession = activeSession != null &&
            !isTrackedOutage &&
            !isStopPendingSession &&
            isOnline &&
            !isCharging &&
            !isMonitorServiceRunning() &&
            (clockMs() - activeSession.startedAt) >= STALE_IDLE_SESSION_GRACE_MS

        val effectiveSession = if (activeSession != null &&
            ((!isTrackedOutage &&
                !isStopPendingSession &&
                (!isOnline || !isCharging) &&
                !hasRecordedProgress) ||
                isStaleIdleOnlineSession)
        ) {
            null
        } else {
            activeSession
        }

        val delivered = if (effectiveSession == null) {
            0.0
        } else if (slices.isEmpty()) {
            effectiveSession.totalKwhDelivered
        } else {
            val finalizedSlices = slices.filter { it.endedAt != null }
            val openSlice = slices.lastOrNull { it.endedAt == null }
            val sliceStart = openSlice?.stationCounterStartKwh ?: 0.0
            val counterForCalc = when {
                openSlice == null -> 0.0
                telemetry != null && telemetry.isOnline &&
                    !EnergyAccumulator.isCounterRegression(telemetry.consumedEnergyKwh, openSlice.stationCounterStartKwh) ->
                    telemetry.consumedEnergyKwh
                else -> maxOf(openSlice.stationCounterStartKwh, openSlice.stationCounterLastKwh)
            }
            maxOf(
                effectiveSession.totalKwhDelivered,
                EnergyAccumulator.calculateTotalDeliveredKwh(
                    finalizedSlices = finalizedSlices,
                    activeSliceStartKwh = sliceStart,
                    currentStationCounterKwh = counterForCalc
                )
            )
        }
        val activeTargetQuota = effectiveSession?.targetKwh
            ?: if (isLimitEnabled) configuredQuota else 0.0
        val activeTargetMin = effectiveSession?.targetDurationMinutes ?: if (isTimerEnabled) durationHours * 60 else 0
        val accumulatedMs = effectiveSession?.accumulatedChargingMs ?: 0L
        val lastTick = effectiveSession?.lastTickAt ?: 0L

        val isStopPending = effectiveSession?.status == SessionStatus.STOP_PENDING
        val isOutage = effectiveSession != null &&
                !isStopPending &&
                (effectiveSession.totalKwhDelivered > 0.0 ||
                    effectiveSession.accumulatedChargingMs > 0L ||
                    effectiveSession.lastTickAt > 0L ||
                    isTrackedOutage) &&
                (isTrackedOutage || (telemetry != null && !isOnline))

        return DashboardUiState(
            telemetry = telemetry,
            activeSession = effectiveSession,
            selectedAmperes = settings.preferredAmperage,
            isKwhLimitEnabled = isLimitEnabled,
            targetQuotaKwh = configuredQuota,
            activeTargetKwh = activeTargetQuota,
            totalDeliveredKwh = delivered,
            isOutageActive = isOutage,
            isStopPending = isStopPending,
            isStartingOrStopping = busy,
            isRefreshing = refreshing,
            isVoltageBalancingEnabled = isDlbEnabled,
            voltageLowThreshold = dlbThreshold,
            voltageHighThreshold = settings.voltageHighThreshold,
            voltageMaxAmperage = dlbMaxAmperage,
            isDurationTimerEnabled = isTimerEnabled,
            targetDurationHours = durationHours,
            activeTargetDurationMinutes = activeTargetMin,
            accumulatedChargingMs = accumulatedMs,
            lastTickAt = lastTick,
            isScheduleEnabled = isSchedEnabled,
            scheduleStartTime = schedStart,
            scheduleStopTime = schedStop,
            isAutoResumeEnabled = settings.autoResumeAfterOutage,
            isWoodTheme = settings.isWoodTheme,
            isWoodHiFi = settings.isWoodHiFi,
            errorMessage = error
        )
    }

    suspend fun pollWhileVisible() {
        repository.cancelStaleSessionsIfOffline(isMonitorServiceRunning = isMonitorServiceRunning())
        repository.applySavedLimitsToActiveSession()
        var isInitialFetch = true
        while (currentCoroutineContext().isActive) {
            val monitorRunning = isMonitorServiceRunning()
            if (isInitialFetch || !monitorRunning) {
                val fresh = repository.fetchLatestTelemetry(isMonitorServiceRunning = monitorRunning).getOrNull()
                isInitialFetch = false
                // A charge the station started by itself gets a session; the screen then starts the monitor.
                if (fresh != null && !monitorRunning) repository.adoptUntrackedCharge(fresh)
                repository.applySavedLimitsToActiveSession()
                if (fresh?.isOnline == true && !monitorRunning && settingsStore.currentSettings().isSchedulePending) {
                    repository.syncScheduleToStation()
                }
            }
            delay(if (uiState.value.activeSession == null && uiState.value.telemetry?.isOnline == true) 20_000L else 60_000L)
        }
    }

    fun ensureMonitorServiceRunning(context: Context) {
        val active = uiState.value.activeSession ?: return
        if (!isMonitorServiceRunning()) {
            ChargeMonitorService.start(
                context,
                active.id,
                active.targetKwh,
                active.targetDurationMinutes
            )
        }
    }

    fun refreshTelemetry() {
        viewModelScope.launch {
            _isRefreshing.value = true
            repository.fetchLatestTelemetry(isMonitorServiceRunning = isMonitorServiceRunning())
            _isRefreshing.value = false
        }
    }

    fun toggleVoltageBalancing(enabled: Boolean) {
        settingsStore.setVoltageBalancingEnabled(enabled)
    }

    fun onAmperageSelected(amperes: Int) {
        DiagLog.i("Dashboard", "Current selected: ${amperes}A")
        settingsStore.setPreferredAmperage(amperes)
        _errorMessage.value = null
        val currentState = uiState.value
        val active = currentState.activeSession
        viewModelScope.launch {
            if (active != null) {
                repository.updateSessionAmperage(active.id, amperes)
            }
            // WS setAmperage sends a "start" frame on Electros firmware, so verify live charging before pushing it.
            if (currentState.telemetry?.isChargingActive == true) {
                val fresh = repository.fetchLatestTelemetry(isMonitorServiceRunning = isMonitorServiceRunning()).getOrNull()
                if (fresh?.isChargingActive == true) {
                    val setRes = repository.setAmperage(amperes)
                    if (setRes.isSuccess) {
                        if (active != null) {
                            repository.refreshDeadManTimer(
                                sessionId = active.id,
                                voltageVolts = fresh.voltageCurrent ?: 230,
                                deliveredKwh = currentState.totalDeliveredKwh
                            )
                        }
                    } else {
                        _errorMessage.value = formatDashboardError(
                            setRes.exceptionOrNull(),
                            R.string.err_set_current
                        )
                    }
                    repository.fetchLatestTelemetry(isMonitorServiceRunning = isMonitorServiceRunning())
                }
            }
        }
    }

    fun setKwhLimit(context: Context? = null, enabled: Boolean, quotaKwh: Double) {
        val clampedQuota = quotaKwh.roundToInt().toDouble().coerceIn(1.0, 100.0)
        settingsStore.setKwhLimit(enabled, clampedQuota)

        val currentState = uiState.value
        val existingSession = currentState.activeSession
        val appliedQuota = if (enabled) clampedQuota else 0.0

        viewModelScope.launch {
            if (existingSession != null) {
                repository.updateTargetKwh(existingSession.id, appliedQuota)
                if (context != null && !isMonitorServiceRunning()) {
                    ChargeMonitorService.start(
                        context,
                        existingSession.id,
                        appliedQuota,
                        existingSession.targetDurationMinutes
                    )
                }
            } else if (enabled && currentState.telemetry?.isChargingActive == true) {
                attachOngoingSessionIfStillCharging(context)
            }
        }
    }

    fun setDurationTimer(context: Context? = null, enabled: Boolean, hours: Int) {
        val clampedHours = hours.coerceIn(1, 12)
        settingsStore.setDurationTimer(enabled, clampedHours)

        val durationMinutes = if (enabled) clampedHours * 60 else 0
        val currentState = uiState.value
        val existingSession = currentState.activeSession

        viewModelScope.launch {
            if (existingSession != null) {
                repository.updateTargetDurationMinutes(existingSession.id, durationMinutes)
                if (context != null && !isMonitorServiceRunning()) {
                    ChargeMonitorService.start(
                        context,
                        existingSession.id,
                        existingSession.targetKwh,
                        durationMinutes
                    )
                }
            } else if (enabled && currentState.telemetry?.isChargingActive == true) {
                attachOngoingSessionIfStillCharging(context)
            }
        }
    }

    private suspend fun attachOngoingSessionIfStillCharging(context: Context?) {
        val fresh = repository.fetchLatestTelemetry(isMonitorServiceRunning = isMonitorServiceRunning()).getOrNull()
        if (fresh?.isChargingActive != true) return
        val settings = settingsStore.awaitSettings()
        val quota = if (settings.isKwhLimitEnabled) settings.targetKwhLimit else 0.0
        val durationMin = if (settings.isDurationTimerEnabled) settings.targetDurationHours * 60 else 0
        val amps = settings.preferredAmperage
        val attachRes = repository.attachSessionToOngoingCharge(quota, amps, durationMin)
        attachRes.onSuccess { sessionId ->
            if (context != null) {
                ChargeMonitorService.start(context, sessionId, quota, durationMin)
            }
        }
    }

    fun setScheduleTimer(enabled: Boolean, startTime: String, stopTime: String) {
        settingsStore.setSchedule(enabled, startTime, stopTime)
        _errorMessage.value = null

        viewModelScope.launch {
            // Offline or mid-session the write is deferred; the poll below and the session end retry it.
            repository.syncScheduleToStation().onFailure { err ->
                _errorMessage.value = formatDashboardError(err, R.string.err_schedule)
            }
        }
    }

    fun onStartClicked(context: Context?) {
        viewModelScope.launch {
            _isBusy.value = true
            _errorMessage.value = null

            // The cached telemetry may be one stale poll old; only refuse if a fresh read is offline too.
            if (uiState.value.telemetry?.isOnline == false) {
                val fresh = repository.fetchLatestTelemetry(isMonitorServiceRunning = isMonitorServiceRunning())
                if (fresh.getOrNull()?.isOnline != true) {
                    DiagLog.w("Dashboard", "Start refused: station offline on a fresh read")
                    _errorMessage.value = OFFLINE_START_MESSAGE
                    _isBusy.value = false
                    return@launch
                }
            }

            val settings = settingsStore.awaitSettings()
            val quota = if (settings.isKwhLimitEnabled) settings.targetKwhLimit else 0.0
            val durationMin = if (settings.isDurationTimerEnabled) settings.targetDurationHours * 60 else 0
            val amps = settings.preferredAmperage

            val result = repository.startNewSession(quota, amps, durationMin)
            result.onSuccess { sessionId ->
                if (context != null) ChargeMonitorService.start(context, sessionId, quota, durationMin)
            }.onFailure { err ->
                _errorMessage.value = formatDashboardError(err, R.string.err_start)
            }
            _isBusy.value = false
        }
    }

    fun onStopClicked(context: Context? = null) {
        viewModelScope.launch {
            _isBusy.value = true
            _errorMessage.value = null
            val session = uiState.value.activeSession
            DiagLog.i("Dashboard", "Stop pressed, session ${session?.id?.take(8) ?: "none"}")
            val res = if (session != null) {
                repository.stopActiveSession(session.id)
            } else {
                repository.stopActiveSession("manual_immediate")
            }
            if (res.isSuccess && context != null) {
                ChargeMonitorService.stop(context)
            }
            res.onFailure { err ->
                _errorMessage.value = formatDashboardError(err, R.string.err_stop)
            }
            repository.fetchLatestTelemetry(isMonitorServiceRunning = isMonitorServiceRunning())
            _isBusy.value = false
        }
    }

    /** Blocks charging on the idle station; the station keeps it until "Почати". */
    fun onForbidClicked() {
        viewModelScope.launch {
            _isBusy.value = true
            _errorMessage.value = null
            DiagLog.i("Dashboard", "Charging ban pressed")
            repository.forbidCharging().onFailure { err ->
                _errorMessage.value = formatDashboardError(err, R.string.err_forbid)
            }
            _isBusy.value = false
        }
    }

    /**
     * Known station and repository failures get a translated message; anything else falls back to
     * the generic message for the action, because raw exception text is not meant for the user.
     */
    private fun formatDashboardError(err: Throwable?, @StringRes fallback: Int): UiText {
        DiagLog.w("Dashboard", "Error shown to the user: ${err.reason()}", err)
        val raw = err?.message?.trim().orEmpty()
        val id = when {
            raw.contains("OFFLINE", ignoreCase = true) || raw.contains("вимкнена", ignoreCase = true) -> R.string.err_offline_start
            raw.contains("Авто не підключено", ignoreCase = true) -> R.string.err_vehicle
            raw.contains("Не вдалося зупинити", ignoreCase = true) -> R.string.err_stop_retry
            raw.contains("Невірний номер", ignoreCase = true) -> R.string.err_credentials
            else -> fallback
        }
        return UiText.Res(id)
    }

    private fun isOfflineError(message: UiText): Boolean = message == OFFLINE_START_MESSAGE

    companion object {
        private const val STALE_IDLE_SESSION_GRACE_MS = 30_000L
        internal val OFFLINE_START_MESSAGE: UiText = UiText.Res(R.string.err_offline_start)
    }
}
