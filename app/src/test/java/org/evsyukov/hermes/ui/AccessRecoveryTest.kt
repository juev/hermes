package org.evsyukov.hermes.ui

import com.google.common.truth.Truth.assertThat
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Test
import java.net.UnknownHostException

@OptIn(ExperimentalCoroutinesApi::class)
class AccessRecoveryTest {
    @Test
    fun `two second outage without a network event recovers before either warning`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        val recovery = OfflineRecovery(access) {
            if (testScheduler.currentTime >= 2_000) access.value = Access.OK
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(MutableSharedFlow()) }
        val warnings = mutableListOf<Long>()
        val page = retrySidebarDns({ true }, { warnings += testScheduler.currentTime }) {
            if (testScheduler.currentTime < 2_000) throw UnknownHostException("DNS")
            "chat list"
        }
        testScheduler.advanceTimeBy(1)
        assertThat(page).isEqualTo("chat list")
        assertThat(warnings).isEmpty()
        assertThat(testScheduler.currentTime).isLessThan(3_000L)
        assertThat(access.value).isEqualTo(Access.OK)
    }

    @Test
    fun `persistent sidebar DNS warns at three seconds and retries with capped backoff`() = runTest {
        var online = false
        val calls = mutableListOf<Long>()
        val warnings = mutableListOf<Long>()
        val result = async {
            retrySidebarDns({ true }, { warnings += testScheduler.currentTime }) {
                calls += testScheduler.currentTime
                if (!online) throw UnknownHostException("DNS")
                "chat list"
            }
        }

        testScheduler.advanceTimeBy(2_999)
        assertThat(warnings).isEmpty()
        testScheduler.advanceTimeBy(1)
        testScheduler.runCurrent()
        assertThat(warnings).containsExactly(3_000L)
        testScheduler.advanceTimeBy(14_500)
        online = true
        assertThat(result.await()).isEqualTo("chat list")
        assertThat(calls).containsExactly(0L, 500L, 1_500L, 3_500L, 7_500L, 12_500L, 17_500L).inOrder()
        assertThat(warnings).containsExactly(3_000L)
    }

    @Test
    fun `sidebar DNS recovery before three seconds cancels the pending warning`() = runTest {
        var calls = 0
        val warnings = mutableListOf<UnknownHostException>()
        val result = retrySidebarDns({ true }, { warnings += it }) {
            if (++calls == 1) throw UnknownHostException("DNS")
            "chat list"
        }
        testScheduler.advanceTimeBy(3_000)
        assertThat(result).isEqualTo("chat list")
        assertThat(calls).isEqualTo(2)
        assertThat(warnings).isEmpty()
    }

    @Test
    fun `offline retry starts fast but backs off on a persistent outage`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        val checks = mutableListOf<Long>()
        val recovery = OfflineRecovery(access) { checks += testScheduler.currentTime }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(MutableSharedFlow()) }
        testScheduler.advanceTimeBy(17_501)
        assertThat(checks).containsExactly(500L, 1_500L, 3_500L, 7_500L, 12_500L, 17_500L).inOrder()
    }

    @Test
    fun `repeated network wakes never replace the check already running`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        val online = MutableSharedFlow<Unit>()
        var inFlight = false
        var checks = 0
        val recovery = OfflineRecovery(access) { checks++; inFlight = true }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(online) { !inFlight } }

        online.emit(Unit)
        val started = recovery.checkStarting()
        repeat(4) { online.emit(Unit) }
        testScheduler.advanceTimeBy(6_000)
        assertThat(checks).isEqualTo(1)

        // Once this check has failed, a newer signal can trigger one more check.
        inFlight = false
        recovery.checkFailed(started)
        assertThat(checks).isEqualTo(2)
        access.value = Access.OK
        online.emit(Unit)
        testScheduler.advanceTimeBy(6_000)
        assertThat(checks).isEqualTo(2)
    }

    @Test
    fun `network signals and delayed checks do not retry in the background`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        val online = MutableSharedFlow<Unit>()
        var inForeground = false
        var checks = 0
        val recovery = OfflineRecovery(access, { inForeground }) { checks++ }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(online) }
        val started = recovery.checkStarting()
        online.emit(Unit)
        recovery.checkFailed(started)
        testScheduler.advanceTimeBy(6_000)
        assertThat(checks).isEqualTo(0)

        inForeground = true
        online.emit(Unit)
        assertThat(checks).isEqualTo(1)
    }

    @Test
    fun `an offline check recovers in the foreground without a network change`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        var checks = 0
        val recovery = OfflineRecovery(access) {
            checks++
            if (checks == 2) access.value = Access.OK
        }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(MutableSharedFlow()) }
        testScheduler.advanceTimeBy(12_000)
        assertThat(checks).isEqualTo(2)
        testScheduler.advanceTimeBy(30_000)
        assertThat(checks).isEqualTo(2)
    }

    @Test
    fun `a foreground wake after offline backoff still requires a successful access check`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        val wakes = MutableSharedFlow<Unit>()
        var inForeground = false
        val checks = mutableListOf<Long>()
        val recovery = OfflineRecovery(access, { inForeground }) { checks += testScheduler.currentTime }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(wakes) }

        testScheduler.advanceTimeBy(18_000)
        assertThat(checks).isEmpty()
        inForeground = true
        wakes.emit(Unit)

        assertThat(checks).containsExactly(18_000L)
        assertThat(access.value).isEqualTo(Access.OFFLINE)
        access.value = Access.SIGN_IN
        wakes.emit(Unit)
        testScheduler.advanceTimeBy(10_000)
        assertThat(checks).containsExactly(18_000L)
    }

    @Test
    fun `retry only while visible and not already checking`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        var checks = 0
        var allowed = false
        val recovery = OfflineRecovery(access) { checks++; access.value = Access.SIGN_IN }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(MutableSharedFlow()) { allowed } }
        testScheduler.advanceTimeBy(16_000)
        assertThat(checks).isEqualTo(0)
        allowed = true
        testScheduler.advanceTimeBy(30_000)
        assertThat(checks).isEqualTo(1)
    }

    @Test
    fun `a server found offline is checked again when the network comes back`() = runTest {
        val online = MutableSharedFlow<Unit>()
        val access = MutableStateFlow(Access.OFFLINE)
        var checks = 0
        val recovery = OfflineRecovery(access) { checks++; access.value = Access.UNKNOWN }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(online) }

        online.emit(Unit)
        assertThat(checks).isEqualTo(1)

        // The check is under way, then it found the server: more networks bring no more checks.
        online.emit(Unit)
        access.value = Access.OK
        online.emit(Unit)
        assertThat(checks).isEqualTo(1)
    }

    @Test
    fun `a server that needs a sign-in is not checked on every network`() = runTest {
        val online = MutableSharedFlow<Unit>()
        val access = MutableStateFlow(Access.SIGN_IN)
        var checks = 0
        val recovery = OfflineRecovery(access) { checks++ }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(online) }

        online.emit(Unit)

        assertThat(checks).isEqualTo(0)
    }

    @Test
    fun `a network that comes during a check that then fails brings one more check, and no more`() = runTest {
        val online = MutableSharedFlow<Unit>()
        val access = MutableStateFlow(Access.UNKNOWN)
        var checks = 0
        val recovery = OfflineRecovery(access) { checks++; access.value = Access.UNKNOWN }
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { recovery.follow(online) }

        // A check started while the phone was offline; the network comes back while it runs.
        val first = recovery.checkStarting()
        online.emit(Unit)
        assertThat(checks).isEqualTo(0)

        // The check fails on the old network: the one that came meanwhile is worth another.
        access.value = Access.OFFLINE
        recovery.checkFailed(first)
        assertThat(checks).isEqualTo(1)

        // Another failure without a new network does not trigger an immediate retry.
        val second = recovery.checkStarting()
        access.value = Access.OFFLINE
        recovery.checkFailed(second)
        assertThat(checks).isEqualTo(1)
    }
}
