package org.evsyukov.hermes.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.evsyukov.hermes.data.remote.SocketState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class ReconnectWarningTest {
    @Test
    fun `a restored transcript does not hide a failed initial socket upgrade`() = runTest {
        val access = MutableStateFlow(Access.OK)
        val socket = MutableStateFlow(SocketState.CONNECTING)
        val active = MutableStateFlow(true)
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { reconnectWarning(access, socket, active = active).collect { warnings += it } }
        advanceTimeBy(500)
        socket.value = SocketState.DISCONNECTED
        active.value = false
        advanceTimeBy(2_500)
        runCurrent()
        assertEquals(listOf(false, true), warnings)
    }

    @Test
    fun `idle chat waits five minutes but an active turn needs a warning sooner`() = runTest {
        val access = MutableStateFlow(Access.OK)
        val socket = MutableStateFlow(SocketState.READY)
        val active = MutableStateFlow(false)
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { reconnectWarning(access, socket, active = active).collect { warnings += it } }
        runCurrent()
        socket.value = SocketState.DISCONNECTED
        advanceTimeBy(299_999)
        runCurrent()
        assertEquals(listOf(false), warnings)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(false, true), warnings)
        socket.value = SocketState.READY
        runCurrent()
        socket.value = SocketState.DISCONNECTED
        advanceTimeBy(10_000)
        runCurrent()
        assertEquals(listOf(false, true, false), warnings)
        active.value = true
        advanceTimeBy(3_000)
        runCurrent()
        assertEquals(listOf(false, true, false, true), warnings)
    }

    @Test
    fun `a routine liveness probe blocks actions but does not start a warning`() = runTest {
        val access = MutableStateFlow(Access.OK)
        val socket = MutableStateFlow(SocketState.READY)
        val probing = MutableStateFlow(false)
        fun canActNow() = serverActionsReady(access.value, socket.value, probing.value)
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { reconnectWarning(access, socket).collect { warnings += it } }
        runCurrent()

        assertTrue(canActNow())
        probing.value = true
        assertFalse("a captured action must read liveness again at invocation", canActNow())
        assertTrue("a healthy HTTP connection can still serve Search", httpAvailable(access.value))
        advanceTimeBy(4_000)
        runCurrent()
        assertEquals(listOf(false), warnings)
        probing.value = false
        assertTrue(canActNow())

        socket.value = SocketState.CONNECTING
        assertFalse(canActNow())
        assertTrue(httpAvailable(access.value))
        socket.value = SocketState.READY
        access.value = Access.OFFLINE
        assertFalse(canActNow())
        assertFalse(httpAvailable(access.value))
    }

    @Test
    fun `brief disconnect and failed access check never show a warning`() = runTest {
        val access = MutableStateFlow(Access.OK)
        val socket = MutableStateFlow(SocketState.READY)
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { reconnectWarning(access, socket).collect { warnings += it } }
        runCurrent()

        socket.value = SocketState.DISCONNECTED
        runCurrent()
        access.value = Access.OFFLINE
        socket.value = SocketState.CONNECTING
        runCurrent()
        advanceTimeBy(2_000)
        access.value = Access.OK
        socket.value = SocketState.READY
        runCurrent()
        advanceTimeBy(3_000)
        runCurrent()

        assertEquals("quick recovery never paints a warning, even after the cancelled deadline", listOf(false), warnings.distinct())
    }

    @Test
    fun `a background disconnection does not consume the foreground grace period`() = runTest {
        val access = MutableStateFlow(Access.OK)
        val socket = MutableStateFlow(SocketState.READY)
        val foreground = MutableStateFlow(true)
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { reconnectWarning(access, socket, foreground).collect { warnings += it } }
        runCurrent()

        foreground.value = false
        socket.value = SocketState.DISCONNECTED
        runCurrent()
        advanceTimeBy(30_000)
        runCurrent()
        foreground.value = true
        socket.value = SocketState.CONNECTING
        runCurrent()
        advanceTimeBy(5_999)
        runCurrent()
        assertEquals("the app gets its grace period on return", listOf(false), warnings)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(false, true), warnings)

        foreground.value = false
        runCurrent()
        foreground.value = true
        runCurrent()
        assertEquals("an already visible warning does not clear on a new attempt", listOf(false, true), warnings)
    }

    @Test
    fun `retry transitions keep the deadline and only full readiness clears the warning`() = runTest {
        val access = MutableStateFlow(Access.OFFLINE)
        val socket = MutableStateFlow(SocketState.DISCONNECTED)
        val warnings = mutableListOf<Boolean>()
        backgroundScope.launch { reconnectWarning(access, socket).collect { warnings += it } }
        runCurrent()
        advanceTimeBy(2_000)
        socket.value = SocketState.CONNECTING
        access.value = Access.UNKNOWN
        runCurrent()
        advanceTimeBy(999)
        runCurrent()
        assertEquals(listOf(false), warnings)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(listOf(false, true), warnings)

        socket.value = SocketState.READY // HTTP still unavailable.
        runCurrent()
        socket.value = SocketState.DISCONNECTED
        runCurrent()
        access.value = Access.OK
        socket.value = SocketState.CONNECTING // HTTP recovered before the socket.
        runCurrent()
        assertEquals(listOf(false, true), warnings)

        socket.value = SocketState.READY
        runCurrent()
        assertEquals(listOf(false, true, false), warnings)
    }

    @Test
    fun `replacing the warning collector does not inherit the old deadline`() = runTest {
        val warnings = mutableListOf<Boolean>()
        val first = backgroundScope.launch {
            reconnectWarning(MutableStateFlow(Access.OFFLINE), MutableStateFlow(SocketState.DISCONNECTED)).collect { warnings += it }
        }
        runCurrent()
        advanceTimeBy(2_000)
        first.cancelAndJoin()
        backgroundScope.launch {
            reconnectWarning(MutableStateFlow(Access.UNKNOWN), MutableStateFlow(SocketState.CONNECTING)).collect { warnings += it }
        }
        runCurrent()
        advanceTimeBy(1_000)
        runCurrent()
        assertEquals(listOf(false, false), warnings)
        advanceTimeBy(2_000)
        runCurrent()
        assertEquals(listOf(false, false, true), warnings)
    }
}
