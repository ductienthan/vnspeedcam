package com.example.speedcam.voice

/** Something the app should say out loud. */
sealed interface Callout {
    data class Speed(val kmh: Int) : Callout
    data class LimitChanged(val limitKmh: Int) : Callout
    data class OverLimit(val kmh: Int, val limitKmh: Int) : Callout
}

/**
 * Decides when to speak about speed. Pure logic, no Android, so it is easy to test.
 *
 * [onFix] takes only a posted limit. Pass null when the map has none (a guessed
 * legal default counts as none).
 *
 * - With a limit: the speed is said only when it is above limit + [overToleranceKmh],
 *   then again every [overRepeatMs] while you stay over.
 * - Without a limit: the speed is said only above [noLimitKmh], once when you pass it
 *   and again each time it rises [stepKmh] above the last spoken value.
 * - New road: says the new limit when it changes.
 */
class SpeedCallouts(
    private val stepKmh: Int = 5,
    private val noLimitKmh: Int = 60,
    private val overToleranceKmh: Int = 0,
    private val overRepeatMs: Long = 10_000,
) {
    /** Last speed said (or followed down to) while there is no limit; null = not above [noLimitKmh] yet. */
    private var baseline: Int? = null
    private var lastLimit: Int? = null
    private var lastOverAtMs: Long? = null

    fun onFix(kmh: Int, limitKmh: Int?, nowMs: Long): Callout? {
        val limitChanged = limitKmh != null && limitKmh != lastLimit
        if (limitKmh != null) lastLimit = limitKmh

        if (limitKmh != null) {
            baseline = null
            if (kmh > limitKmh + overToleranceKmh) {
                val last = lastOverAtMs
                if (last == null || nowMs - last >= overRepeatMs) {
                    lastOverAtMs = nowMs
                    return Callout.OverLimit(kmh, limitKmh)
                }
                return null
            }
            return if (limitChanged) Callout.LimitChanged(limitKmh) else null
        }

        // No limit here. Re-arm only well below the threshold, so 60-61-60 does not chatter.
        if (kmh <= noLimitKmh - stepKmh) baseline = null
        if (kmh <= noLimitKmh) return null

        val base = baseline
        if (base == null || kmh >= base + stepKmh) {
            baseline = kmh
            return Callout.Speed(kmh)
        }
        if (kmh <= base - stepKmh) baseline = kmh
        return null
    }
}
