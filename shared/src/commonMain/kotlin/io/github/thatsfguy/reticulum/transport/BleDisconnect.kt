package io.github.thatsfguy.reticulum.transport

/**
 * Plain meaning of the `status` Android hands to
 * `BluetoothGattCallback.onConnectionStateChange` when a connection
 * ends. The numbers are Bluetooth HCI / Android GATT codes; phones and
 * Android versions differ in which one they report for the same event,
 * so callers always show the number next to the text.
 */
fun bleDisconnectMeaning(status: Int): String? = when (status) {
    0 -> "closed without an error"
    8 -> "no answer from the node: out of range, or it lost power"
    19 -> "the node ended the connection"
    22 -> "this phone ended the connection"
    133 -> "general Android Bluetooth failure"
    else -> null
}

/**
 * The log line for an established BLE connection that ended.
 * [status] is null when no status was reported (the app closed the
 * connection itself); [durationMs] is how long the connection was up.
 */
fun bleConnectionLostLine(status: Int?, durationMs: Long): String {
    val secs = (durationMs / 1000).coerceAtLeast(0)
    val lasted = when {
        secs < 120 -> "$secs s"
        secs < 7200 -> "${secs / 60} min"
        else -> "${secs / 3600} h ${(secs % 3600) / 60} min"
    }
    val why = when (status) {
        null -> "no status reported"
        else -> bleDisconnectMeaning(status)?.let { "status $status ($it)" } ?: "status $status"
    }
    return "BLE: connection lost after $lasted, $why"
}
