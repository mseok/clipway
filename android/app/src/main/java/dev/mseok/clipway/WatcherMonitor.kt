package dev.mseok.clipway

import kotlinx.coroutines.flow.MutableStateFlow

/** All events run on the watcher's serial dispatcher. The clock is elapsed time. */
internal class WatcherMonitor(
    private val now: () -> Long,
    private val access: () -> State?,
    private val bind: () -> Unit,
    private val reset: () -> Unit,
) {
    enum class State { NOT_RUNNING, NO_PERMISSION, STARTING, WATCHING, FAILED }

    val state = MutableStateFlow(State.NOT_RUNNING)
    private var register: (() -> Unit)? = null
    private var deadline = 0L

    fun disconnected() {
        register = null
        state.value = State.NOT_RUNNING
    }

    fun connected(watch: () -> Unit) {
        if (state.value != State.STARTING) return
        register = watch
        check(renew = true)
    }

    fun check(renew: Boolean = false) {
        val time = now()
        if (register == null && state.value == State.STARTING && time < deadline) return
        if (state.value == State.WATCHING && !renew && time < deadline) return
        try {
            access()?.let { blocked ->
                register = null
                state.value = blocked
                return
            }
            val watch = register
            if (watch == null) {
                if (state.value == State.STARTING || state.value == State.FAILED) {
                    // The old service may have vanished before cleanup.
                    runCatching { reset() }
                }
                state.value = State.STARTING
                deadline = time + 15_000
                bind()
            } else {
                // Renew even a live binder. A lost Android listener need not kill the process.
                watch()
                state.value = State.WATCHING
                deadline = time + 120_000
            }
        } catch (_: Exception) {
            register = null
            state.value = State.FAILED
        }
    }
}
