package rs.novica.dobarboiler.scheduling

import android.content.Context
import androidx.work.CoroutineWorker
import androidx.work.WorkerParameters
import java.time.Duration
import kotlin.math.roundToInt
import rs.novica.dobarboiler.App
import rs.novica.dobarboiler.domain.OneTimeOverride
import rs.novica.dobarboiler.domain.TempWatchRules

/**
 * Follows a "Temp" bump (dashboard Temp button). One tick = one fresh poll:
 *
 * - the water reached the target → optionally post "dostigao", and for "Dogrej i prekini"
 *   cancel the override so the planner state returns (the firmware then stops holding the
 *   raised setpoint);
 * - the override is gone (cancelled, expired, replaced) → forget the watch silently;
 * - otherwise re-arm the next tick ([TICK], well over the 30-60 s the slow bus needs).
 *
 * The next tick is armed BEFORE the poll so a failed poll can never break the chain.
 */
class TempWatchWorker(
    appContext: Context,
    params: WorkerParameters,
) : CoroutineWorker(appContext, params) {

    override suspend fun doWork(): Result {
        val c = (applicationContext as App).container
        val watch = c.settings.runtimeSnapshot().tempWatch ?: return Result.success()
        val now = c.clock.instant()

        val inputs = c.scheduleRepository.scheduleInputs(now)
        val hbt = inputs.overrides
            .filterIsInstance<OneTimeOverride.HeatByTime>()
            .firstOrNull { it.id == watch.hbtId }
        if (hbt == null) { // cancelled by hand or run out of its hold
            c.settings.updateRuntime { it.copy(tempWatch = null) }
            return Result.success()
        }

        c.alarmScheduler.armTempWatch(now.plus(TICK))

        val snapshot = try {
            c.deviceRepository.refresh(Duration.ZERO)
        } catch (_: Exception) {
            return Result.success() // the armed tick retries
        }
        if (!TempWatchRules.reached(snapshot.temp, snapshot.heatReq, snapshot.reqTemp, watch.targetTemp)) {
            return Result.success()
        }

        c.alarmScheduler.cancelTempWatch()
        c.settings.updateRuntime { it.copy(tempWatch = null) }
        if (watch.notify) c.notifier.tempReached(watch.targetTemp)
        c.actionLog.log(
            kind = LogKinds.CONVERGE, trig = Triggers.USER,
            detail = "Temp: voda dostigla ${snapshot.temp.roundToInt()} °C (cilj ${watch.targetTemp})" +
                if (watch.endOnReach) " — vraćam na plan" else "",
            outcome = LogOutcomes.SUCCESS,
        )
        if (watch.endOnReach) {
            c.scheduleRepository.cancelOverride(watch.hbtId, day = false)
            c.converger.converge(Triggers.USER, pollFresh = false)
        }
        return Result.success()
    }

    companion object {
        val TICK: Duration = Duration.ofMinutes(3)
    }
}
