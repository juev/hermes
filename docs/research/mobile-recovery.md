# Mobile reconnect: Dashboard chat (#207)

## Transport decision

The baseline is Android `v0.1.0-rc27` (`8face420`). The upstream comparison is a
source review of Hermes Agent 1.0.3 (`0d114645`), not a claim about the version or
route on the reporting device.

Keep `session.resume` and `prompt.submit` on Dashboard `/api/ws`. Re-read the same
chat's stored rows with HTTP `GET /api/sessions/{id}/messages` (`ChatApi.recentHistory`).
HTTP alone cannot supply an in-flight prefix or reattach the live session. Dashboard
has no corresponding HTTP prompt handler in the reviewed routers
(`hermes_cli/web_routers/{chat_ws,sessions}.py`).

The separate API Server can replay a `/v1/runs` admission with an `Idempotency-Key`
(`gateway/platforms/api_server_runs.py`). It is not a fallback for a Dashboard
submission: it uses a different API, and session authority refuses ordinary `gui`
targets (`gateway/session_api_turn.py`, foreign-surface check). An HTTP replacement
would need same-session admission, shared receipt identity and live catch-up on the
server. A legacy Dashboard can reject `submission_id` before admission; only that
explicit rejection justifies the existing compatibility retry. Never replay a lost
receipt or infer delivery from matching text in history.

## Lost acknowledgement

`DeliveryStatusTest` uses the production socket and controller against a loopback
MockWebServer. Its peer records the first prompt and exposes the stored answer over
HTTP, then closes before acknowledging `prompt.submit`. The old waiter is deliberately
held until the new connection has rejoined. The clock starts when the test signals
network availability via `checkAlive()` after observing DISCONNECTED. The next
message and reply use that same open chat. Times are cumulative milliseconds from
`System.nanoTime()` on GitHub-hosted runners (JDK 21, Robolectric API 36, OkHttp 5.5.0).

| App code / run | Counted socket | Rejoin + history | Next reply | Original message |
| --- | ---: | ---: | ---: | --- |
| [Baseline, tests only](https://github.com/juev/hermes/actions/runs/49131568716) | 8 | 66 | 99 | `SENDING` |
| [Local delivery fix](https://github.com/juev/hermes/actions/runs/49132161794) | 14 | 70 | 118 | `UNKNOWN` |

One observation per revision, not a speed comparison. Both runs accepted each
prompt exactly once. The failure was the status update: publishing an old socket's
result was correctly forbidden, but the local row was also left pending. A late
failure can settle that row under its original owner and observation ticket without
changing the replacement turn. The fixture cannot prove real mobile-network latency.

## Queue blocked after reconnection

The production controller, HTTP fixture and `LiveGateway` model the same open chat.
After an acknowledged first submission, the second stays queued until an explicit
idle snapshot. The [pre-fix run](https://github.com/juev/hermes/actions/runs/49132735921)
received no second submission within the 4 s observation window in each case.
The [fixed run](https://github.com/juev/hermes/actions/runs/49133230928) received
both in order, once each. Cumulative time from synthetic reconnect to next reply:

| Case | Before | After (one sample) |
| --- | --- | ---: |
| Start and completion missed | Rejoined idle, still awaiting start | 67 ms |
| Session no longer listed | No second join, still running locally | 55 ms |
| Resume deadline | No usable join, still running locally | 53 ms |

The last two cases also miss start and completion. The injected RPC timeout is
1 ms, **not** the production 120 s deadline. The retry is for resume only, once
on the same transport. A second timeout can require a later reconnect; a cancelled
controller or changed authorization cannot continue its old work. These tests
measure controller recovery, not radio transitions or model latency. The socket
test simulates consecutive availability notifications on silent connections; it
does not change Android's default network.

## Rejoin ordering

`FastOpenTest` controls the order of HTTP snapshots and socket frames. All three
cases [failed on the original PR candidate](https://github.com/juev/hermes/actions/runs/49143630430)
and [passed unchanged after the fix](https://github.com/juev/hermes/actions/runs/49144221211).
The diagnostic branch differed from each candidate only in the workflow.

- A metadata-only `session.info` between idle binding and adoption blocked the
  next queued prompt. Only changes of running state now invalidate the idle proof.
- A completion between a running snapshot and its binding left the chat busy.
  The matching completion is applied after binding, not to a different socket,
  live session or newer send.
- A history page taken before an interrupted stream finished could omit the
  final answer seen by a subsequent idle join. Read the tail again after that join.

The [next run](https://github.com/juev/hermes/actions/runs/49144884456) kept these
three checks and reproduced three more failures. [All six passed unchanged](https://github.com/juev/hermes/actions/runs/49145473990)
on the corrected source (`6e54d44`):

- An early `message.start` overrides idle. Keep the follow-up queued until the
  new turn completes, then send it exactly once.
- A locally submitted turn can finish offline before its start is seen. Catch up
  after an idle rejoin even without a streaming bubble.
- A page can already include a committed answer by the time its terminal frame
  arrives. Retire the live copy only with matching session, profile, transport,
  full receipt row coverage and final answer. Equal text alone is not evidence.

## Distinguish token rejection from lookup failure (#243)

`ReviewHttpLifetimeTest` holds a POST retry until another session sharing the
same store has persisted a newer bearer. On the previous implementation the
late 401 cleared both memory and storage. Check the generation **and** the
rejected bearer under the credential write lock: a successful rotation keeps
the generation. Fail the stale request without replay; retain sign-in for a
current rejection. An identity provider may independently invalidate refresh
tokens when a browser session ends, even before their nominal expiry. A new
APK cannot extend those grants. If the operator enables `offline_access`,
authorize again and verify refresh beyond browser expiry as well as explicit
revocation. Signing out of the browser alone may leave offline grants valid.

`DefaultNetworkTest` covers changes to DNS configuration without a route
change. `AccessRecoveryTest` checks foreground fallback intervals starting at
500 ms and capped at 5 s. In a JVM loopback probe with the resolver restored
at 250 ms and no connectivity event, a check succeeded at 578 ms versus
5,139 ms before the change. These are individual observations, not device
latencies. `HttpClientsTest` checks the fixed operation and host-role labels
under `HermesNetwork`; do not share raw logs. During a failure compare the
same endpoint in the phone browser before changing networks. Record the
screen, time, labels and whether authenticated access returns without login.

## Browser return is not a completed sign-in (#243)

On rc36 the browser could return a code while the Android resolver was
unavailable. Two server traces showed a code issuance without a successful
exchange, then a new authorization and successful exchange 3–5 seconds later.
A DNS error on the sign-in screen is consistent with the first exchange
failing before dispatch. The earlier provider refusal during refresh is a
separate event. A missing server event alone is not proof of non-delivery.

For a phone check, use a test account and break name resolution only after
the browser authorizes. Restore it within a few seconds. Verify one browser
visit and one token redemption, followed by authenticated access. Repeat
with a profile switch or cancellation during the outage: no retired attempt
may write credentials. Never record callback URLs, codes or verifiers.

## Resume after an idle period (#238)

On rc37, a connection check could replace a new chat with an offline screen,
while the reconnect banner could disappear as soon as the socket started
connecting. Neither condition tells us whether an authenticated chat is ready.
The HTTP status endpoint and a newly issued socket ticket are not a live
WebSocket probe. Conversely, a socket cannot override a revoked credential.

The chat drawer stays available during recovery. Search and uncached downloads
need HTTP access, not an upgraded socket. Sending also requires a ready socket
and no outstanding liveness check. A reply to an existing RPC can confirm that
socket; a subsequent network change must still start a fresh check.

A live socket does not imply DNS works for a new HTTP connection. Automatic
history and chat-list reads therefore retry lookup failures independently,
report a persistent failure after three seconds and stop on retirement. In an
isolated Kotlin test with virtual time, history recovered at 17 seconds after
16 seconds of simulated DNS failures without a socket replacement. This does
not identify the cause of resolver failures on a phone. No pending submission
is replayed to test connectivity.

For the phone check, keep permanent connection off and notifications enabled.
Return after a short app switch and after 15–20 minutes. During a brief outage,
check that a saved conversation and the current draft remain readable and no
warning flashes. On a longer outage, check for one warning after three seconds,
including while reconnect attempts alternate between connecting and disconnected.
Switch profiles while a warning is pending. Restore connectivity without pressing
Retry, verify the warning clears, then send a **new** prompt and verify exactly
one corresponding turn. Check an explicit sign-in refusal separately.

## Device verification still required

Use a disposable chat over direct Dashboard access, without a proxy or embedded
Tailscale. Record app build, Android and server versions, route and elapsed times,
not hostnames, credentials, message contents or session identifiers. Keep the same
chat open. Try a short outage during send, repeated outages, Wi-Fi to cellular and
back, and a connection that stays open without passing traffic. For each case time
from restored reachability through reconnect and rejoin to a **new** reply. Check
the server transcript for a single turn per submission. Interrupt a stream and
compare the complete answer to stored history. Keep an ambiguous send distinct from
a definite failure; inspect history before any deliberate resend.