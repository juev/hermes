# Android: retry before reporting a lost connection (#255)

A user sees repeated disconnect and DNS notices here but not in Console.
These are source comparisons, not measurements on the same phone or evidence
that Console has a more reliable resolver.

* Hermes Console (Flutter): [gateway backoff](https://github.com/xP3ta/hermes-console/blob/4fb32bca7a792bc6d7ec5e6192bca7d9b291ea78/lib/core/services/tui_gateway_client.dart#L244-L305) uses full jitter starting with a 300 ms ceiling, capped at 15 s foreground and 60 s background. The [chat recovery row](https://github.com/xP3ta/hermes-console/blob/4fb32bca7a792bc6d7ec5e6192bca7d9b291ea78/lib/core/widgets/chat_connection_recovery_row.dart#L10-L100) distinguishes active work (3 s), idle (5 min) and resume (6 s). A quiet UI does not imply an uninterrupted socket.
* Hermes Mobile (Kotlin): [reconnect policy](https://github.com/Hy4ri/hermes-mobile/blob/3c3e94ea2dbd12aaa0fd40257776de17c7b7d951/app/src/main/java/com/m57/hermescontrol/data/ws/ReconnectPolicy.kt#L11-L56) starts with a randomized 300–1000 ms wait and doubles the ceiling up to 30 s, with a shorter ceiling for ticket server errors. [WebSocket transport](https://github.com/Hy4ri/hermes-mobile/blob/3c3e94ea2dbd12aaa0fd40257776de17c7b7d951/app/src/main/java/com/m57/hermescontrol/data/ws/WsTransport.kt#L720-L735) schedules the retry. Neither policy justifies bypassing Android DNS or retrying a message.

DNS is separate from socket recovery. Console [classifies lookup failures in diagnostics](https://github.com/xP3ta/hermes-console/blob/4fb32bca7a792bc6d7ec5e6192bca7d9b291ea78/lib/core/services/connection_diagnostics.dart#L280-L285). Hermes Mobile [excludes UnknownHostException from its HTTP retry classifier](https://github.com/Hy4ri/hermes-mobile/blob/3c3e94ea2dbd12aaa0fd40257776de17c7b7d951/app/src/main/java/com/m57/hermescontrol/data/remote/NetworkResult.kt#L93-L100) and [refreshes the current session on start](https://github.com/Hy4ri/hermes-mobile/blob/3c3e94ea2dbd12aaa0fd40257776de17c7b7d951/app/src/main/java/com/m57/hermescontrol/ui/chat/components/ChatLifecycleEffects.kt#L129-L143). This does not establish which errors a particular phone displayed.

## Decision

At `v0.1.0-rc41`, for immediate failures with no route callback, `OfflineRecovery` and `retrySidebarDns` retry at 500, 1500, 3500 ms; `GatewaySocket.connectLoop` at 1000, 3000 ms. If connectivity returns at 2000 ms there is no attempt between recovery and the 3000 ms warning. A retry at the deadline leaves no time for a handshake.

Adopt Console's [separation of warning policy and transport](https://github.com/xP3ta/hermes-console/blob/4fb32bca7a792bc6d7ec5e6192bca7d9b291ea78/lib/core/widgets/chat_connection_recovery_row.dart#L208-L247). Keep 3 seconds for an active turn or blocked startup, allow 6 seconds for foreground recovery, and wait up to 5 minutes for a socket-only interruption in an idle, readable chat. Do not conflate the timer with permission to send. Surface a localized connection failure for persistent automatic DNS errors; keep the technical class in redacted diagnostics. Do not mask manual or uncertain delivery failures.

Use a randomized initial socket delay per client (300–350 ms) and a 350 ms initial delay for offline access and sidebar DNS reads, doubling to the existing 5 s cap. For immediate failures socket attempts fall at 300–350, 900–1050 and 2100–2450 ms; the reads use the upper bounds. Unlike full jitter this guarantees a retry opportunity after a two-second gap in the virtual-clock test without a zero-delay loop. Extra early requests are the trade-off; the steady retry rate is unchanged. Slow operations, negative DNS caching or suspension can still miss the window. Keep route wakeups, credentials, system DNS and send semantics unchanged.

## Observed in CI

[Baseline](https://github.com/juev/hermes/actions/runs/50519783905): the last socket attempt before 3 s was at 1000 ms and the sidebar warned at 3000 ms despite the simulated recovery. [After changing the retry intervals](https://github.com/juev/hermes/actions/runs/50520760636), the new presentation tests still caught a premature idle and resume banner and a raw resolver error from automatic history retrieval. These are controlled failure injections, not attribution of a particular handset incident.

## Reproduce

Run `./gradlew :app:testDebugUnitTest --tests '*AccessRecoveryTest' --tests '*GatewaySocketTest' --tests '*ReconnectWarningTest' --tests '*ConnectionChatTest'`. The virtual clock exercises a two-second interruption without a network callback. The socket test injects a setup failure before I/O and checks retry opportunity, not successful name resolution. Persistent failure must still warn at three seconds and back off.

On a phone compare both clients on the same route and endpoint. Resume an idle and an active chat; repeat with a short outage, a longer outage and a Wi-Fi/mobile handoff. Record sanitized relative times to warning, recovery and first working reply. Check draft retention and no duplicate sends. Do not collect addresses, tokens or chat content.
