package rs.novica.dobarboiler.domain

/**
 * "Temp" bump bookkeeping: the app watches the water temperature after the user raised the
 * target, to (optionally) end the override and/or notify once the target is reached.
 *
 * Lives in the DataStore runtime state, not in Room: the override itself is a plain
 * `heat_by_time` row ([hbtId]); this only records what to do when the water gets there.
 */
data class TempWatch(
    val hbtId: Long,
    val targetTemp: Int,
    /** "Dogrej i prekini": cancel the override as soon as the target is reached. */
    val endOnReach: Boolean,
    /** Post a "reached" notification. */
    val notify: Boolean,
)

object TempWatchRules {
    /** Same tolerance as the boost completion check: the sensor rounds, the thermostat stops a hair early. */
    fun reached(waterTemp: Double, heatReq: Boolean, reqTemp: Double, target: Int): Boolean =
        waterTemp >= target - 0.5 ||
            (!heatReq && reqTemp >= target && waterTemp >= target - 2)
}
