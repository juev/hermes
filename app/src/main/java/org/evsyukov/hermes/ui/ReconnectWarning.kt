package org.evsyukov.hermes.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.channelFlow
import org.evsyukov.hermes.data.remote.SocketState

internal fun httpAvailable(access: Access): Boolean = access == Access.OK

internal fun chatReady(access: Access, socket: SocketState?): Boolean =
    httpAvailable(access) && socket == SocketState.READY

internal fun serverActionsReady(access: Access, socket: SocketState?, probing: Boolean): Boolean =
    chatReady(access, socket) && !probing

private enum class WarningPhase { CLEAR, IDLE, ACTIVE }

/** Socket attempts and access retries are part of the same outage, not new grace periods. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun reconnectWarning(
    access: Flow<Access>,
    socket: Flow<SocketState>,
    foreground: Flow<Boolean> = flowOf(true),
    active: Flow<Boolean> = flowOf(true),
): Flow<Boolean> =
    channelFlow {
        var connectedOnce = false
        var background = false
        var resumeGrace: Job? = null
        var idleTimer: Job? = null
        var activeTimer: Job? = null
        combine(access, socket, foreground, active) { accessState, socketState, visible, busy ->
            if (chatReady(accessState, socketState)) connectedOnce = true
            val phase = when {
                accessState == Access.SIGN_IN || chatReady(accessState, socketState) -> WarningPhase.CLEAR
                !connectedOnce || busy || accessState != Access.OK -> WarningPhase.ACTIVE
                else -> WarningPhase.IDLE
            }
            visible to phase
        }.distinctUntilChanged().collect { (visible, phase) ->
            if (!visible) resumeGrace?.cancel()
            if (visible && background) resumeGrace = launch { delay(6_000) }
            background = !visible
            if (!visible || phase == WarningPhase.CLEAR) {
                idleTimer?.cancel()
                idleTimer = null
                activeTimer?.cancel()
                activeTimer = null
                if (phase == WarningPhase.CLEAR) send(false)
            } else {
                // Keep the original idle deadline even if activity changes during an outage.
                if (idleTimer == null) idleTimer = launch { delay(300_000); send(true) }
                if (phase == WarningPhase.IDLE) {
                    activeTimer?.cancel()
                    activeTimer = null
                } else if (activeTimer == null) activeTimer = launch {
                    delay(3_000)
                    resumeGrace?.join()
                    send(true)
                }
            }
        }
    }.onStart { emit(false) }.distinctUntilChanged()
