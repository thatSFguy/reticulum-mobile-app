package io.github.thatsfguy.reticulum.engine

import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * How many Resource transfers are in progress, in either direction, so
 * the platform can keep the CPU awake while any is (#71).
 *
 * A transfer's loss recovery runs on timers: the receiver's stall
 * watchdog re-asks for lost parts and the sender's idle wait gives up on
 * a silent receiver. On Android those timers are coroutine `delay()`s,
 * timed by a clock that stops while the CPU is suspended. With the
 * screen off and nothing holding the CPU, a 60 s watchdog only advances
 * in the moments a BLE packet wakes the phone; once packets stop, it
 * stops too. The field log for #71 shows exactly that: a lost request
 * was never re-asked, and a 10-minute announce due during the transfer
 * never fired.
 *
 * Shared code only counts; the Android service holds a partial wakelock
 * while [active] is above zero. iOS doesn't observe it.
 */
object TransferKeepAwake {
    private val _active = MutableStateFlow(0)
    val active: StateFlow<Int> = _active.asStateFlow()

    fun begin() = _active.update { it + 1 }
    fun end() = _active.update { (it - 1).coerceAtLeast(0) }
}
