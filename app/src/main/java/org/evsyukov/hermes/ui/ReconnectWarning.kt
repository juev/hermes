package org.evsyukov.hermes.ui

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.onStart
import kotlinx.coroutines.flow.transformLatest
import org.evsyukov.hermes.data.remote.SocketState

internal fun httpAvailable(access: Access): Boolean = access == Access.OK

internal fun chatReady(access: Access, socket: SocketState?): Boolean =
    httpAvailable(access) && socket == SocketState.READY

internal fun serverActionsReady(access: Access, socket: SocketState?, probing: Boolean): Boolean =
    chatReady(access, socket) && !probing

private enum class WarningPhase { CLEAR, BACKGROUND, WAITING }

/** Socket attempts and access retries are part of the same outage, not new grace periods. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun reconnectWarning(
    access: Flow<Access>,
    socket: Flow<SocketState>,
    foreground: Flow<Boolean> = flowOf(true),
    active: Flow<Boolean> = flowOf(true),
): Flow<Boolean> =
    combine(access, socket, foreground) { accessState, socketState, visible ->
        when {
            accessState == Access.SIGN_IN || chatReady(accessState, socketState) -> WarningPhase.CLEAR
            !visible -> WarningPhase.BACKGROUND
            else -> WarningPhase.WAITING
        }
    }.distinctUntilChanged().transformLatest { phase ->
        when (phase) {
            WarningPhase.CLEAR -> emit(false)
            WarningPhase.BACKGROUND -> Unit
            WarningPhase.WAITING -> { delay(3_000); emit(true) }
        }
    }.onStart { emit(false) }.distinctUntilChanged()
