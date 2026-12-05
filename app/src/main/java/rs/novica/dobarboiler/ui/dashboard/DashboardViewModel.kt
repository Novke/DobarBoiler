package rs.novica.dobarboiler.ui.dashboard

import android.app.Application
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import rs.novica.dobarboiler.api.AristonException
import rs.novica.dobarboiler.di.AppContainer
import rs.novica.dobarboiler.domain.DeviceLink
import rs.novica.dobarboiler.domain.DeviceSnapshot
import rs.novica.dobarboiler.domain.StateSource
import rs.novica.dobarboiler.domain.TempWatch
import rs.novica.dobarboiler.scheduling.BoostService
import rs.novica.dobarboiler.scheduling.TempWatchWorker
import rs.novica.dobarboiler.scheduling.Triggers
import rs.novica.dobarboiler.ui.common.ContainerViewModel
import rs.novica.dobarboiler.ui.common.Fmt
import rs.novica.dobarboiler.ui.common.HealthIssue
import rs.novica.dobarboiler.ui.common.SourceUi
import rs.novica.dobarboiler.ui.common.clampTemp
import rs.novica.dobarboiler.ui.common.computeHealthIssues
import rs.novica.dobarboiler.ui.common.nextWindow
import rs.novica.dobarboiler.ui.common.sourceUiFrom
import java.time.Duration
import java.time.Instant
import java.time.LocalTime
import java.time.ZoneId
import kotlin.math.roundToInt

data class DashboardUiState(
    val snapshot: DeviceSnapshot? = null,
    val lastSyncSecondsAgo: Long? = null,
    /** Seconds until manual refresh is allowed again (30 s etiquette floor). */
    val refreshCooldownSeconds: Long = 0,
    val activeSource: StateSource = StateSource.DEFAULT_OFF,
    val source: SourceUi = SourceUi.Off,
    /** Upcoming window (start, end) labels for "Sledeće: grejanje X–Y", when known. */
    val nextWindowLabels: Pair<String, String>? = null,
    val healthIssues: List<HealthIssue> = emptyList(),
    /** "15:53" / "27.10. 15:53" while a confirmed outage is on (SPEC §7.5), else null. */
    val deviceOfflineSinceLabel: String? = null,
    val isRefreshing: Boolean = false,
    val manualHold: Boolean = false,
    val manualHoldUntilLabel: String? = null,
    val boostActive: Boolean = false,
    /** While a boost runs: the planner state it returns to when it ends or is cancelled. */
    val boostRevert: SourceUi? = null,
    /** Starting point for the quick temp-bump stepper. */
    val currentReqTemp: Int = 55,
    /** Upper clamp for user-selectable temperatures (maxSetpointGuard-aware). */
    val maxSelectableTemp: Int = 75,
    /** Next planner transition: default end of a "Drži do vremena" bump. */
    val defaultHoldUntil: LocalTime? = null,
    /** Observed-eco heating rate (°C/h) for the "Dogrej" ETA. */
    val heatRatePerHour: Double = 15.0,
)

/** What the dashboard Temp button does once the target is set. */
enum class TempBumpMode {
    /** Heat up to the target, then hand the boiler back to the planner. */
    REACH_AND_STOP,

    /** Keep the target until [DashboardViewModel.tempBump]'s `holdUntil`. */
    HOLD,
}

class DashboardViewModel(app: Application, container: AppContainer) :
    ContainerViewModel(app, container) {

    private val _state = MutableStateFlow(DashboardUiState())
    val state: StateFlow<DashboardUiState> = _state

    init {
        refresh()
        // Periodic ticker: keeps "Ažurirano pre X", refresh cooldown and health checks live.
        viewModelScope.launch(Dispatchers.Default) {
            while (isActive) {
                recompute()
                delay(15_000)
            }
        }
        viewModelScope.launch { container.deviceRepository.snapshot.collect { recompute() } }
        viewModelScope.launch { container.scheduleRepository.inputsChanged().collect { recompute() } }
        viewModelScope.launch { container.settings.runtime.collect { recompute() } }
    }

    private suspend fun recompute() {
        try {
            val now = Instant.now(container.clock)
            val zone = container.zone
            val snapshot = container.deviceRepository.snapshot.value
            val runtime = container.settings.runtimeSnapshot()
            val inputs = container.scheduleRepository.scheduleInputs(now)
            val resolution = container.engine.resolve(now, inputs)
            val manualHoldUntil = runtime.manualHoldUntil?.takeIf { now < it }
            val sinceSync = snapshot?.let { Duration.between(it.at, now).seconds.coerceAtLeast(0) }
            val upcoming = nextWindow(now, inputs, zone)

            _state.update {
                it.copy(
                    snapshot = snapshot,
                    lastSyncSecondsAgo = sinceSync,
                    refreshCooldownSeconds = sinceSync?.let { s -> (30 - s).coerceAtLeast(0) } ?: 0,
                    activeSource = resolution.source,
                    source = sourceUiFrom(resolution, inputs, now, zone, container.engine),
                    nextWindowLabels = upcoming?.let { (s, e) ->
                        Fmt.time(s, zone) to Fmt.time(e, zone)
                    },
                    healthIssues = computeHealthIssues(
                        context = app,
                        canScheduleExact = container.alarmScheduler.canScheduleExact(),
                        lastCloudContactAt = runtime.lastCloudContactAt,
                        now = now,
                    ),
                    deviceOfflineSinceLabel = runtime.deviceOfflineSince
                        ?.takeIf { Duration.between(it, now) >= DeviceLink.CONFIRM_AFTER }
                        ?.let { since ->
                            if (since.atZone(zone).toLocalDate() == now.atZone(zone).toLocalDate()) Fmt.time(since, zone)
                            else Fmt.dateTime(since, zone)
                        },
                    manualHold = manualHoldUntil != null,
                    manualHoldUntilLabel = manualHoldUntil?.let { u -> Fmt.time(u, zone) },
                    boostActive = inputs.boost != null,
                    boostRevert = inputs.boost?.let {
                        val noBoost = inputs.copy(boost = null)
                        sourceUiFrom(container.engine.resolve(now, noBoost), noBoost, now, zone, container.engine)
                    },
                    currentReqTemp = snapshot?.reqTemp?.roundToInt()
                        ?: resolution.desired.targetTemp ?: 55,
                    maxSelectableTemp = minOf(75, inputs.config.maxSetpointGuard ?: 75),
                    defaultHoldUntil = resolution.nextTransition?.at?.let { LocalTime.ofInstant(it, zone).withSecond(0).withNano(0) },
                    heatRatePerHour = inputs.config.heatingRate.effectiveRatePerHour(snapshot?.eco ?: true),
                )
            }
        } catch (t: Throwable) {
            emitError(t)
        }
    }

    /** Manual poll; [rs.novica.dobarboiler.data.DeviceRepository.refresh] enforces the 30 s floor. */
    fun refresh() {
        if (_state.value.isRefreshing) return
        _state.update { it.copy(isRefreshing = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                val snapshot = container.deviceRepository.refresh()
                // Pull-to-refresh right after flipping the switch back on clears the alert.
                if (container.linkMonitor.reportOnline(Triggers.USER, snapshot.at)) {
                    convergeUser("Osveži — bojler ponovo na mreži")
                }
            } catch (_: AristonException.DeviceOffline) {
                container.linkMonitor.reportOffline(Triggers.USER) // the offline card says it all
            } catch (t: Throwable) {
                emitError(t)
            }
            _state.update { it.copy(isRefreshing = false) }
            recompute()
        }
    }

    /**
     * The X on the "Boost … u toku" card: same path as the sheet's "Prekini boost" — the
     * service completes the session as CANCELLED and converges back onto the planner state
     * (e.g. off outside the night window), the USER converge is belt-and-braces.
     */
    fun cancelBoost() {
        BoostService.cancel(app)
        convergeUser("Prekini boost (X na kartici)")
    }

    /**
     * "Vrati na plan": clears the manual hold and the baseline it contradicted (otherwise the
     * USER pass re-detects the same change and re-arms the hold), then converges.
     */
    fun returnToPlan() {
        viewModelScope.launch(Dispatchers.IO) {
            try {
                container.settings.updateRuntime {
                    it.copy(manualHoldUntil = null, lastAppliedStateJson = null, lastAppliedAt = null)
                }
            } catch (t: Throwable) {
                userActionFailed("Vrati na plan", t)
                return@launch
            }
            convergeUser("Vrati na plan")
        }
    }

    /**
     * Quick "Temp" bump (SPEC §8): a direct temp override, eco left as currently observed.
     * Anchored at `now` (with holdMinutes covering the span to its end) so the engine's
     * `[computedStart, eventTime + hold)` activation window includes `now` immediately —
     * an eventTime in the future would keep the bump inert until its heat-lead.
     *
     * - [TempBumpMode.REACH_AND_STOP]: ends at the next planner transition at the latest, but
     *   [rs.novica.dobarboiler.scheduling.TempWatchWorker] cancels it as soon as the water gets there.
     * - [TempBumpMode.HOLD]: keeps the target until the next [holdUntil] on the clock (default: next transition).
     * - [notify]: post "dostigao" when the water reaches the target (either mode).
     */
    fun tempBump(target: Int, mode: TempBumpMode, holdUntil: LocalTime?, notify: Boolean) {
        viewModelScope.launch(Dispatchers.IO) {
            val label: String
            try {
                val now = Instant.now(container.clock)
                val inputs = container.scheduleRepository.scheduleInputs(now)
                val resolution = container.engine.resolve(now, inputs)
                // No scheduled transition (empty world) → bound the bump to 2 h.
                val planEnd = resolution.nextTransition?.at ?: now.plus(Duration.ofHours(2))
                val end = when (mode) {
                    TempBumpMode.REACH_AND_STOP -> planEnd
                    TempBumpMode.HOLD -> holdUntil?.let { nextOccurrence(it, now, container.zone) } ?: planEnd
                }
                val eco = container.deviceRepository.snapshot.value?.eco ?: true
                val clamped = clampTemp(target, inputs)

                // A newer bump replaces the previous one (else the higher target of the two wins).
                container.settings.runtimeSnapshot().tempWatch?.let {
                    container.scheduleRepository.cancelOverride(it.hbtId, day = false)
                }
                val hbtId = container.scheduleRepository.addHeatByTime(
                    eventTime = now,
                    targetTemp = clamped,
                    eco = eco,
                    holdMinutes = Duration.between(now, end).toMinutes().toInt().coerceAtLeast(1),
                )
                val watch = if (mode == TempBumpMode.REACH_AND_STOP || notify) {
                    TempWatch(hbtId, clamped, endOnReach = mode == TempBumpMode.REACH_AND_STOP, notify = notify)
                } else null
                container.settings.updateRuntime { it.copy(tempWatch = watch) }
                if (watch != null) {
                    container.alarmScheduler.armTempWatch(now.plus(TempWatchWorker.TICK))
                } else {
                    container.alarmScheduler.cancelTempWatch()
                }
                label = when (mode) {
                    TempBumpMode.REACH_AND_STOP -> "Temp na $clamped °C, pa nazad na plan"
                    TempBumpMode.HOLD -> "Temp na $clamped °C do ${Fmt.time(end, container.zone)}"
                }
            } catch (t: Throwable) {
                userActionFailed("Temp na $target °C", t)
                return@launch
            }
            convergeUser(label)
        }
    }

    private fun nextOccurrence(t: LocalTime, now: Instant, zone: ZoneId): Instant {
        val today = now.atZone(zone).toLocalDate().atTime(t).atZone(zone).toInstant()
        return if (today.isAfter(now)) today else today.plus(Duration.ofDays(1))
    }
}
