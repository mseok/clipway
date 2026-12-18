package dev.mseok.clipway

import dev.mseok.clipway.WatcherMonitor.State
import org.junit.Assert.assertEquals
import org.junit.Test

class WatcherMonitorTest {
    private var time = 0L
    private var blocked: State? = null
    private var binds = 0
    private var resets = 0
    private var registrations = 0
    private var failBind = false
    private val monitor = WatcherMonitor(
        now = { time },
        access = { blocked },
        bind = {
            binds++
            check(!failBind)
        },
        reset = { resets++ },
    )

    @Test fun renewsSilentListenerAndRefreshesOnUnlock() {
        monitor.check()
        monitor.connected { registrations++ }
        assertEquals(State.WATCHING, monitor.state.value)
        time = 119_999
        monitor.check()
        assertEquals(1, registrations)
        time++
        monitor.check()
        assertEquals(2, registrations)
        monitor.check(renew = true)
        assertEquals(3, registrations)
        assertEquals(1, binds)
    }

    @Test fun retriesStalledStartWithoutRepeatedBindsDuringStartup() {
        monitor.check()
        time = 14_999
        monitor.check(renew = true)
        assertEquals(1, binds)
        time++
        monitor.check()
        assertEquals(1, resets)
        assertEquals(2, binds)
        monitor.connected { registrations++ }
        assertEquals(1, registrations)
    }

    @Test fun recoversAfterBindAndRegistrationFailures() {
        failBind = true
        monitor.check()
        assertEquals(State.FAILED, monitor.state.value)
        failBind = false
        monitor.check()
        monitor.connected { error("dead binder") }
        assertEquals(State.FAILED, monitor.state.value)
        monitor.check()
        monitor.connected { registrations++ }
        assertEquals(State.WATCHING, monitor.state.value)
        assertEquals(2, resets)
    }

    @Test fun failedCleanupDoesNotPreventRebinding() {
        val recovering = WatcherMonitor({ time }, { null }, { binds++ }, { error("already gone") })
        recovering.check()
        time = 15_000
        recovering.check()
        assertEquals(2, binds)
    }

    @Test fun disconnectWaitsForPermissionAndIgnoresLateCallback() {
        monitor.check()
        monitor.disconnected()
        monitor.connected { registrations++ }
        assertEquals(0, registrations)
        for (reason in listOf(State.NOT_RUNNING, State.NO_PERMISSION)) {
            blocked = reason
            monitor.check()
            assertEquals(reason, monitor.state.value)
        }
        assertEquals(1, binds)
        blocked = null
        monitor.check()
        monitor.connected { registrations++ }
        assertEquals(2, binds)
        assertEquals(1, registrations)
    }
}
