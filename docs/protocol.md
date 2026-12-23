# The Hermes Agent dashboard contract

What the `hermes dashboard` server of [Hermes Agent](https://github.com/NousResearch/hermes-agent)
sends, expects and rejects, written once for every client of it: the Android app in this repository and
the macOS app in `juev/hermes-macos`.

Status: skeleton, 2026-10-30. §1, §3 and the framing of §5 are filled. §1 and the unauthenticated half of
§3 were observed against a live v0.22.5 dashboard and their payloads are under
`docs/fixtures/api-status/`; the rest was read from the Android client, which is the source of truth
here, and says so. Last server version observed: v0.22.5.

## How a section is finished

A section is done when it states:

- the exact route, socket method, event name or field, spelled as the server spells it;
- the server version and the mode it was observed on — a plain dashboard, or the gateway with
  `session_authority`;
- what a client has to do about it, and where that happens in the code;
- one captured payload under `docs/fixtures/` when the shape is not obvious.

A guess is marked `Unknown —` together with the observation that would settle it. Do not describe what
a client happens to do as what the server does.

## 1. Versions and modes

- `GET /api/status` answers without a token, in either mode. Observed on v0.22.5 on 2026-10-30, plain
  dashboard, captured whole in `docs/fixtures/api-status/dashboard.json`:

  ```json
  {
    "auth_required": true,
    "auth_flows": ["cookie", "native_pkce"],
    "auth_providers": ["self-hosted"],
    "version": "0.22.5",
    "release_date": "2026.9.24",
    "gateway_mode": "single",
    "gateway_running": true,
    "gateway_state": "running",
    "active_sessions": 0,
    "overall": "ok"
  }
  ```

  The payload carries forty-odd fields at the top level; the ones above are what a client needs.
  `auth_required` says whether a token is needed at all; `native_pkce` in `auth_flows` says the browser
  sign-in of §3 works; `auth_providers` lists what the browser may be sent to — `self-hosted` here,
  `nous` and others on other deployments, so a client reads the list and never assumes it. `version` and
  `release_date` are display strings. `gateway_running`, `gateway_state`, `active_sessions`, `overall`
  and `components` are what a connect screen may show; `disk`, `memory`, `profiles`, `install_id` and the
  per-platform gateway state belong to admin screens (§4).
- Without a token every REST route that needs one answers `401` with the same body. The socket is the
  exception: a real WebSocket handshake on `/api/ws` is refused with `403`, an empty body and no JSON to
  read (`docs/fixtures/socket/refusal.json`). The same address without an upgrade gets the `401` of REST
  instead — over HTTP/2 it always does, because HTTP/2 has no upgrade — so a client that probes the
  socket with a plain GET learns the wrong thing. The first reading of the Android client was right
  about the `403` and wrong about the reason: it is the handshake that is denied. The `401` body is in
  `docs/fixtures/api-status/unauthorized.json`:

  ```json
  {"error": "unauthenticated", "detail": "Unauthorized", "reason": "no_cookie", "login_url": "/login"}
  ```

  `reason` says what was missing; `no_cookie` is what a request with no token at all gets. `login_url` is
  the dashboard's own sign-in page, for a client that would rather open a browser than run §3.
- A plain dashboard owns its sessions. A gateway with `session_authority` owns them for the client: the
  socket reports it in `gateway.ready` (§5), and the calls that differ are the ones the gateway refuses
  on behalf of a session inside its own process (§4).
- `Unknown —` whether the server publishes a compatibility version a client can require. Neither client
  checks `version` before talking; the observation that would settle it is a dashboard older than the
  routes in §3 denying them with a plain 404.

Source: `../app/src/main/java/org/evsyukov/hermes/data/server/ServerSession.kt` (`authInfo`) for the
fields a client reads; observed on v0.22.5 against the dashboard on loffe, 2026-10-30.

## 2. Reaching the server

- Dashboard is the only chat backend. The app uses the phone’s network directly.
  A previously routed profile retains its address and sign-in but cannot connect
  until the user confirms direct access. Links requesting another route are refused.
- The `Host` header: the dashboard itself does not check it. Observed on v0.22.5 on 2026-10-30, a
  request straight to the process with `Host: example.test` answered `200`, so any rejection of a foreign
  `Host` belongs to whatever proxy stands in front of it and not to the contract.

Source: `../app/src/main/java/org/evsyukov/hermes/data/server/` (`HttpClients.kt`,
`ServerStore.kt`, `ServerProfile.kt`).

## 3. Authentication

- `native_pkce`. The browser gets the code, a listener on the loopback address of the client receives
  it, and the client trades it for tokens; the client never sees a password.
  - `GET /auth/native/authorize` — no `/api` prefix — with `code_challenge`,
    `code_challenge_method=S256`, `redirect_uri`, `state`, and `provider` when one of `auth_providers`
    is chosen. The dashboard answers with a redirect to the identity provider and the browser follows
    it.
  - `redirect_uri` is `http://127.0.0.1:<port>/<path>` and nothing else. Observed on v0.22.5 on
    2026-10-30: an `https` address or a custom scheme answers
    `400 {"detail":"native redirect_uri must be http:// on the loopback interface"}`, and a `localhost`
    name answers `400 {"detail":"native redirect_uri host must be a loopback IP literal (127.0.0.1 / ::1)"}`.
    Only the literal `127.0.0.1` or `::1` passes. Bodies in
    `docs/fixtures/auth/native-redirect-refusals.json`.
  - The same call answers `302` to the identity provider, with the dashboard's own `/auth/callback` as
    the OIDC `redirect_uri` and the client's `state` and `code_challenge` carried through. The client
    does not follow that answer itself: it opens the browser on it and waits on the loopback address for
    the browser to come back with the code.
  - The pending sign-in lives in a browser cookie, `hermes_session_pkce`, that the dashboard sets on the
    authorize answer; `/auth/callback` refuses without it (`400 OAuth state mismatch (CSRF check
    failed)`). The browser carries that cookie, so the client's own HTTP calls never need it.
  - The callback carries `code` and `state`, or `error` and `error_description` instead. The client
    compares `state` with its own and drops the code when they differ.
  - `POST /auth/native/token` with `{"code": "…", "code_verifier": "…"}` answers the token object:
    `{"access_token", "refresh_token", "expires_at", "provider", "user_id"}`. `expires_at` is unix
    seconds and written either as a number or as a string; `refresh_token` may be empty or absent,
    which leaves the previous one valid.
  - The code lives two minutes; a listener that waits longer than that cannot use it.
- Refresh: `POST /auth/native/refresh` with `{"refresh_token", "provider"}` answers the same token
  object. `400` and `401` mean the session is over and only a new sign-in helps; `503` means the
  identity provider is unreachable, and the stored tokens stay for a later try. A client refreshes a
  minute before `expires_at`.
- REST calls carry `Authorization: Bearer *** A `401` is retried once after a forced
  refresh; a second `401` ends the session.
- The socket takes no header: `POST /api/auth/ws-ticket` with the bearer answers `{"ticket": "…"}`,
  the ticket lives 30 seconds and opens one socket (§5). A dashboard that needs no sign-in takes no
  ticket.
- Without a token the REST routes answer `401` with the body of §1; the socket handshake is refused with
  `403` and an empty body instead (§5). A client reads `reason` and, if it wants a browser instead of
  §3's flow, follows `login_url`. A socket the dashboard refuses after the upgrade closes with the
  WebSocket code `4401` — that line is from the Android client and was not yet reproduced.
- `Unknown —` what `expires_at` is when the identity provider gives no expiry (both clients read `0`
  as "no expiry"), whether a refresh token expires, and what an expired ticket on `/api/ws` answers
  besides the close code.

Source, read on v0.22.5 and not yet reproduced against a live server:
`../app/src/main/java/org/evsyukov/hermes/data/auth/` (`NativeSignIn.kt` — the PKCE pair, the authorize
address, the loopback listener), `../app/src/main/java/org/evsyukov/hermes/data/remote/HermesHttp.kt`
(tokens, refresh, the bearer and the retry), `.../data/remote/GatewaySocket.kt` (the ticket),
`../app/src/main/java/org/evsyukov/hermes/data/server/ServerSession.kt` (the exchange). The `401`, `403`,
`4401` and `Host` lines come from the first session's findings and are the least checked of the three.

## 4. REST surface

- The routes a client uses outside the socket, with methods, bodies and error shapes.
- Which routes refuse sessions that live in the dashboard process, and the workaround over the socket.

Source: `../app/src/main/java/org/evsyukov/hermes/data/remote/` (`HermesHttp.kt`, `ChatApi.kt`,
`AdminApi.kt`, `Reads.kt`).

## 5. The socket

- `/api/ws` speaks JSON-RPC 2.0 as one JSON object per text frame, in both directions.
- A call: `{"jsonrpc": "2.0", "id": "a1", "method": "gateway.ping", "params": {}}`. `id` is a string the
  client picks and keeps unique while the connection lives; the Kotlin client numbers its own `a1`, `a2`.
- An answer: `{"jsonrpc": "2.0", "id": "a1", "result": …}` or
  `{"jsonrpc": "2.0", "id": "a1", "error": {"code": …, "message": …, "data": …}}`. `result` is `null`
  when the method answers nothing.
- A notification: `{"jsonrpc": "2.0", "method": "event", "params": {"type": "…", "session_id": "…",
  "seq": …, "payload": {…}}}`. `type` names the event; `session_id` ties it to a chat and `seq` orders
  the events of that chat.
- The first event of every connection is `gateway.ready`, whose `payload` carries `replay_epoch` (the
  window a reconnecting client may have missed), `session_authority` (§1) and `heartbeat`.
- Right after ready the client calls `client.capabilities` with `{"server_requests": true}`. Without it
  the dashboard fails approvals at once instead of asking the client (§9).
- A request from the server carries an `id` and a `method`; the client answers with the same `id` and a
  `result`, or with an `error` whose `code` is `-32000`, which means "the person said no" and not a
  protocol error.
- Heartbeat: when `gateway.ready` says `heartbeat`, the client sends `gateway.ping` every 15 seconds
  with a 10 second timeout and treats 45 seconds without a frame as a lost connection. A gateway
  without the flag is not pinged.
- A chat is joined, not opened: `session.resume {session_id, close_on_disconnect, omit_messages,
  inline_images}` answers with the live session under `session_id` — **not** the stored id the client
  holds, which comes back as `session_key` — and with `running`, `status`, `info`, `inflight`,
  `message_count`, `started_at` and `todo_state` beside it. Observed on v0.22.5 on 2026-10-30; the
  answer's keys and the opening events are in `docs/fixtures/socket/resume.json`.
- `running` arrives as `0` or `1`, not as a boolean. A client that reads only `true` sees every joined
  legacy chat as idle. The canonical Gateway returns a boolean.
- With `gateway.ready.session_authority: true`, `session.create` uses `source: "gui"` (plus any
  selected model/provider) and runs only when the first message is sent, since the owner persists
  a new session immediately. `session.resume` sends `session_id` and `omit_messages: true`; it does
  not send the legacy `close_on_disconnect` or `inline_images` options. The canonical Gateway in
  v0.23.6 rejects those legacy fields with `4001 invalid_params` before the handler runs.
- A prompt goes into the live session: `prompt.submit {session_id, text}`. A turn is ended with
  `session.interrupt {session_id}`, and the live session is released with `session.close {session_id}`.
- The composer has one Send action. A normal `prompt.submit` carries a fresh `submission_id`
  and no forced `queued` flag. A legacy dashboard applies its own busy policy. Only the exact
  pre-handler RPC `4000` refusal `invalid params for prompt.submit: submission_id: Extra inputs are not
  permitted` permits one retry on that binding without the unsupported ID.
- On a session authority, `prompt.submit` is itself FIFO admission, **not** policy selection.
  For text during an identified execution, ask `config.get {session_id, key: "busy"}`. Use
  `session.redirect` for `interrupt`, `session.steer` for `steer` (both with `text`, `session_id`
  and the observed `execution_generation`), or `prompt.submit` for `queue`. No stop-then-send.
  Files need a normal submission; keep attachment staging and its submit together. No client
  backlog waits for a turn to end. A queued receipt is not proof the agent already saw the text.
- Only definitive non-delivery of a correction (`rejected` with boolean `delivered: false`,
  or an explicit `stale_generation`, `execution_not_ready` or `unsupported_control` refusal)
  allows a normal submission instead. A timeout, disconnect, unknown outcome or ambiguous
  correction never triggers an automatic replay. Keep outgoing rows separate from streaming
  assistant reduction. A reconnect can show server-pending submissions before stored history
  contains them; match by submission identity, never by text. A `queued` response to `session.steer`
  is a correction for the current execution, not a queued prompt. Admission starts can precede
  receipts: match their admission ID and live origin before placing the user row above the answer.
  A durable admission ID may match across sockets on the same live session, profile and authorization
  generation. Completion proofs still require their original transport. A queued cancellation with
  no execution generation settles only its own row. Storage, internal and unconfirmed owner errors
  after submission may follow a commit; report the uncertain outcome without replaying it.
- Events that follow a join are not all turn events: `session.info` and `platforms.changed` arrive
  for the session itself and say what the chat is doing, not what the answer says.
- A reconnect has two things to catch up on, and they are different questions. The **events** a client
  missed are asked for with `session.events.since {session_id, last_seen}` — the live id and the last
  `seq` it drew — which answers `{events, latest_seq, truncated, count, epoch, open_requests}`. `events`
  are the event objects as they were sent (`{type, session_id, seq, payload}`), not JSON-RPC envelopes.
  `truncated` is true once the frames between `last_seen` and the oldest kept one were evicted, and the
  history is then the only truth. `epoch` is the dashboard process's numbering: when it differs from
  `gateway.ready`'s `replay_epoch`, the process restarted and every `seq` began again, so a client has
  to drop its watermark instead of trusting `events_since` to say nothing is new. The ring holds 512
  events and 4 MB per session, and a torn-down session's ring is freed.
- A **question** still waiting is not an event and is not in that ring: `session.resume`,
  `session.activate` and `session.events.since` carry `open_requests`, the unanswered server→client
  requests as `{id, method, params}` — with `answers` when a batched choice already has some locked —
  so a client that was disconnected when one was asked still shows it instead of leaving the agent
  parked on an approval nobody can see. The key is absent when nothing waits. On the canonical
  `hermes-gateway-v1` gateway an approval is instead a generation-bound prompt: `session.resume` also
  carries `prompts` (see §9), and the same prompt may be projected into `open_requests` by an adapter.
- Reading the history again after a reconnect is a client's own choice and covers the same text: the
  dashboard writes the answer down after each round of tools, so the stored history plus `inflight`
  resumes a turn without the ring. The ring is what covers a client that does not re-read, and the
  questions, which history cannot carry.
- The Android client does not use the ring for a chat that is not on the screen. Such a chat stays
  joined and keeps taking every event of its turn over the open connection; it only stops showing
  them. The words and reasoning of the deltas go to one buffer per piece of the answer, and the
  transcript is built from them once, when a tool, a message boundary or the screen needs it. Shown
  again, the chat publishes what it has and asks the server nothing. A reconnect, shown or not, joins
  the chat again as before: history plus `resume`.
- A handshake the dashboard will not accept — no ticket on a dashboard that wants one, an expired
  ticket — is answered `403` with an empty body, before any JSON-RPC frame is exchanged. The client
  cannot tell an expired ticket from a missing one by the answer; it fetches a fresh ticket and, when
  the `403` comes back three times in a row, stops and says the sign-in is over.
- `Unknown —` what an expired ticket answers exactly, as opposed to no ticket at all, and which methods
  take a timeout of their own. The observation that would settle the second is a call that outlives the
  client's default.

Source, read on v0.22.5 and not yet reproduced against a live server:
`../app/src/main/java/org/evsyukov/hermes/data/remote/` (`GatewaySocket.kt`, `GatewayChannel.kt`) for the
join, the heartbeat and the `403`; `../app/src/main/java/org/evsyukov/hermes/chat/ChatController.kt`
(`buffer`, `flushStreamed`) for a hidden chat; `tui_gateway/event_replay.py`,
`tui_gateway/methods_session.py` and `tui_gateway/session_registry.py` for `session.events.since`, the
epoch and `open_requests`.

Still to fill here: what happens when the join answer itself is lost — a `session.resume` whose answer
never arrived — and which methods take a timeout of their own. The observation that settles the first is
a reconnect whose previous join answer never arrived.

## 6. Sessions, the sidebar and search

- `GET /api/sessions` lists chats, newest activity first, as
  `{limit, offset, total, storage, sessions}`. The parameters a client sends: `limit`, `offset`,
  `order=recent`, `archived` (`exclude`, `only` or neither), `min_messages` — `1` hides the chats that
  only hold a greeting — and `sources` / `exclude_sources`. Observed on v0.22.5 on 2026-10-30;
  `docs/fixtures/sessions/list.json` is a capture of five.
- A session object carries about seventy fields. The ones a sidebar needs: `id`, `title` (null until
  the dashboard names the chat — the clients then show `preview`), `preview`, `source`, `model`,
  `message_count`, `started_at`, `last_active`, `pinned`, `archived`, `is_active`, `unread`. A source is
  what the chat came in through — `android`, `cron`, `matrix`, `telegram` were all in one capture.
- `last_active` is activity, not an answer: the later of `last_activity_at` and the newest stored row,
  whatever its role, so reasoning, a tool call or result and the user's own message all move it. The
  server's `unread` compares the same activity with `last_read_at` — null means never tracked and
  read, 0 means marked unread, otherwise the time of the last read. Neither field says when the last
  answer came; only the stored history does. Read from the source (`hermes_state_common.py`,
  `_sql_session_last_active`; `hermes_state_sessions.py`, `session_unread`); `last_read_at` is null in
  all five rows of `list.json`.
- The Android client therefore marks a chat unread only for an answer — an assistant row with visible
  text — written after where the chat is read: its own mark, else the server's `last_read_at`. It finds
  that answer by reading `GET /api/sessions/{id}/messages?order=latest` back page by page to the mark,
  four chats at a time, and only for a chat whose activity moved since the last look; the time of the
  answer found is kept on the phone, so a list shown offline from the phone's copy still marks it. The
  server's `unread` decides a chat without a phone mark until a look settles it, and a chat with no
  mark at all. The background check, without push, announces such an answer and nothing else; a chat
  whose history cannot be read, or whose answer is past the five notifications of one check, stays
  behind the check's mark and is taken again by the next check, while the others are announced once
  (`../app/src/main/java/org/evsyukov/hermes/`: `chat/ReadMarks.kt`, `chat/LocalReads.kt`,
  `background/ActivityCheck.kt`).
- Spending travels with the session, not with a turn: `input_tokens`, `output_tokens`,
  `cache_read_tokens`, `cache_write_tokens`, `actual_cost_usd`, `estimated_cost_usd` and `cost_status`
  (`included` when the plan bills by subscription, `estimated` when the dashboard priced it itself, and
  a price of zero means it knows no price).
- `GET /api/sessions/{id}/messages?limit=&offset=&order=oldest|latest&inline_images=false` answers
  `{session_id, profile, pagination, messages}`; see §7 for a row. With `order=latest` the offset is
  counted back from the newest row, but the response is chronological. Opening a chat reads the
  newest 50 rows independently of live attachment and keeps that page for offline use. The reader
  can ask for earlier pages; a one-row overlap verifies the boundary by stored row ID and rejects
  pages from a changed transcript instead of stitching across a gap. An offset is not a cursor:
  if the boundary disappears, refresh the chat before paging again. Transcript reads request
  `include_compacted=true` on every page: the default is the active model context, not the entire
  conversation. Preserve display order. A `message_uid` can survive a change of numeric `id`;
  the latter still anchors pagination and receipts. When supplied, `pagination.has_more` marks
  whether the reader has reached the beginning. Keep the raw page length for offsets.
- A composer submission may reappear under `display_metadata.submission_id` before completion.
  This links its optimistic bubble to its history row for display only, not for delivery proofs.
  Different submissions with identical words remain separate.
- `GET /api/sessions/search?q=&limit=` answers `{results: [...]}` — no `total`, so a client asks for a
  limit and shows what came back. A hit repeats the session fields beside the match, under both `id`
  and `session_id`, and adds `snippet` — the text around the match as it was, newlines included — and
  `role`, the role of the message the match was found in. Unlike the list, a hit carries no `pinned`
  and no `unread`. Observed on v0.22.5 on 2026-10-30; `docs/fixtures/search/results.json`.
- A hit locates a session, not a message: the snippet and role help the person recognise the match,
  but no identifier of the matched row is in the answer. A client can therefore open the conversation,
  not the exact message; the Android client says so above the results and does not jump, highlight or
  send anything. Search remains the screen Back returns to, with its query, results and list place
  intact, and it is dropped when another connection makes those results stale.
- Flags arrive as SQLite wrote them: `true` and `1` both mean yes.
- Renaming, archiving and deleting a chat go over the socket on a plain dashboard, where the session
  lives in the dashboard's own process and `PATCH`/`DELETE /api/sessions/{id}` answer `404 not_found`.
  The calls, read from the Android client and not yet observed here:
  - `session.title {session_id: <live id>, title}` — a live id, so a chat that is not open is joined
    first with `session.resume {session_id: <stored id>, lazy: true, omit_messages: true}` and closed
    again with `session.close {session_id: <live id>}`;
  - `session.archive {session_key: <stored id>, archived: bool}` — the **stored** id, under
    `session_key`, and no join is needed;
  - `session.delete {session_id: <stored id>}` — also the **stored** id, but under `session_id`, with
    the live session closed first if the chat is open.
  Two names for the same id in two calls is the kind of thing to get wrong once and remember: what
  `session_id` means depends on the method.
- The REST route takes the change with a fence: `GET /api/sessions/{id}/mutation-snapshot` answers
  `runtime_revision` and `runtime_generation`, and `PATCH /api/sessions/{id}` carries `request_id` and
  both of them; the fields a client may set are `title`, `pinned`, `archived` and `unread`.
- A pin has no socket call. The Android client tries the route and, on `404`, keeps the pin on the
  phone; whether a macOS client should do the same is `Unknown —` until a pinned chat is met on a plain
  dashboard.
- The gateway keeps one session per firing of a cron job and titles it `<job name> · Nov 01 12:28`
  (`%b %d %H:%M`), or `cron <job_id>` and `cron <job_id> <last 6 of the id>` for a job without a name
  (`cron/scheduler.py`, `_cron_title`, read from the source). A session carries no job field, so the
  Android client keys on that title: the text before the stamp, or `cron <job_id>`. On its cron runs
  screen it folds the runs of one job into one row per day group — the job's name, a run count and a
  chevron that opens the other runs with their own titles (`ui/sidebar/ChatGroups.kt`, `groupChats`).
  The row is named by the job, not by the newest run's full title, because a full title plus the count
  and the chevron truncates the date at a 360 dp width; the newest run's stamp is therefore not on
  screen. A run renamed by hand and a chat of another source are never folded. The Telegram topic
  that collects the reports is the job's delivery `origin`, not a session.

The dashboard's own web client splits eight sources into its Chats and Automation categories — `cron`,
`tool`, `oneshot`, `api_server`, `acp`, `hermes_flow`, `vulcan_delegate`, `webhook`
(`web/src/pages/SessionsPage_sources.tsx`, `AUTOMATION_SESSION_SOURCES`). The Android client adds the
`kanban` workers and sends all nine as `exclude_sources` for its chats; it lists the cron runs on a
screen of their own with `sources=cron`, archived excluded, paged like the chats; the archive sends
neither filter. It also reads each row's `created_source`: a local session can carry the surface that
created it, so a row whose `source` is `local` but whose creator is one of those service labels is
dropped too. A row without that provenance, or with an unknown client label, stays: this is an
extensible exclusion of known service producers, not an allowlist, and a new service label needs the
exclusions updated. The classification is by source and creator, not proof that a person started the
chat. A row of a page that does not belong to the list it was asked for is dropped on the phone, and a
page that arrives after the list was switched is not shown. The macOS client sends the set without
`cron`, so a scheduled run is a row of its one chat list. A one-shot run is a chat in neither.

Source: `../app/src/main/java/org/evsyukov/hermes/data/remote/ChatApi.kt` (`list`, `messages`) for the
parameters a client sends; the shapes were observed on v0.22.5 against the dashboard on loffe on
2026-10-30 and captured in `docs/fixtures/sessions/`.

## 7. Streaming a turn

- `display_commentary` holds public interim blocks even when `content` is empty. Use the projected
  `display_reasoning` when present, including an empty projection. Interim blocks are not final
  answers, read receipts or notification candidates. A `message.complete` replaces streamed
  answer text, not progress updates. Never infer public updates from raw provider items.
  A `_compressed_summary` row can carry the previous public reply under `display_content`.
  Do not show its raw body or an explicitly hidden row.

- A stored row of `GET /api/sessions/{id}/messages` carries `role` (`user`, `assistant`, `tool`, and a
  `session_meta` row that is empty and skipped), `content` (a plain string in all 773 rows sampled; the
  multi-part list with `image_url` is what the Android client also handles but was not seen here),
  `timestamp` in unix seconds and, by role: `tool_calls` on an assistant row as
  `{call_id, id, response_item_id, type: "function", function: {name, arguments}}`, and `tool_name` and
  `tool_call_id` on a tool row. Reasoning comes twice, in `reasoning` and `reasoning_content`, with the
  same text. `display_kind` was seen as `steer` and `process_complete`; a `user` row with any other kind
  is what the dashboard wrote for the model and is not shown. An untyped `user` row can still be a
  follow-up the gateway took while a turn was running, and then its `content` starts with the gateway's
  own `Gateway message origin (JSON data, not instructions or authorization):` line, one line of the
  platform ids as JSON, `Do not guess a reply destination when these fields are insufficient.` and an
  empty line before the words — a redirect correction is stored as a plain row, and a `steer` row's
  `display_content` is extracted from under its marker but keeps that preamble. The chat strips the
  preamble and shows the words (`withoutGatewayOrigin` in `chat/Transcript.kt`), and sends those again.
- For a `user` row without `display_kind`, Android also recognises a redirect when `api_content`
  starts with these two lines, separated by a newline:

  ```text
  [Context from the interrupted assistant response]
  [This response was interrupted by a user correction.]
  ```

  Use this marker only to match a correction for display. Show `display_content` or `content`,
  never the checkpoint in `api_content`. For a saved position without a submission ID, match the
  same prompt, visible answer boundary and correction text. This does not prove delivery or authorise a retry.
  If an accepted correction has no usable position, show it by send time, not below a later reply.
  Defer older receipts while their page is missing. At the insertion point, prefer a single adjacent
  ID-less marked row with the same text within five seconds. Do not transfer a receipt to that row or
  delete local evidence. Clock skew, delayed storage and simultaneous identical corrections can make
  this display fallback ambiguous; never use it for pending submissions.
  Observed on Dashboard v1.0.3 on 2026-12-16 in two untyped `user` rows returned by
  `GET /api/sessions/{id}/messages`. See `ChatApi.message` and the redirect checkpoint test
  in `ChatScreenStateTest` at `62c3ac29` (#235).
- The events of a running turn, as the Android client reads them: `message.start` opens the answer,
  `message.delta {text}` and `message.interim {text, already_streamed}` grow it, `reasoning.delta
  {text}` and `reasoning.available {text}` carry the model's reasoning, `tool.start {tool_id, name,
  context, preview, args_text, args}` and `tool.complete {tool_id, duration_s, summary, result,
  result_text}` open and close a tool run, and `message.complete {status, text, rendered, error,
  failure_reason}` says how the turn ended. `status.update {text}` and `thinking.delta` are what the
  chat shows while it waits, not part of the answer. These payloads are read from the client and were
  not yet observed on a live turn.
- Delegated children report their own lifecycle, on the parent's live session: `subagent.spawn_requested`
  (accepted, before the child starts), `subagent.start`, `subagent.progress`, `subagent.tool`,
  `subagent.thinking` and `subagent.complete`. The payload is `SubagentEventPayload`
  (`tui_gateway/contracts/events.py`, built by `tui_gateway/tool_progress.py::_subagent_payload`):
  `goal`, `task_count` and `task_index` always, plus optional `subagent_id`, `parent_id`,
  `child_session_id`, `delegation_id`, `depth`, `model`, `tool_count`, `toolsets` and `status`
  (`queued`, `running`, `completed`, `failed`, `error`, `timeout`, `interrupted`). On `subagent.tool`
  the last two positional fields arrive as `tool_name` and `tool_preview`/`text`; `subagent.thinking`
  carries the child's reasoning and is dropped when the session hides reasoning.
- Identity is optional on the wire and older emitters omit it. The Android client keys a card on
  `subagent_id`, else `delegation_id` plus `task_index`, else the reported goal plus task index. It
  never correlates a child with the parent's `delegate_task` tool call: the frames carry no tool id in
  common, so the ordinary folded tool row stays as the fallback when native frames are absent.
  `subagent.text` is a child-mirror frame and is not read for a card. A card shows the goal, the
  queued/running/final status and at most the newest `subagent.tool` preview, replacing the previous
  one; a frame that names the tool with no preview still shows that name as the latest action, and
  child commands, output and reasoning are not accumulated. A terminal status reported by the server
  is kept and a late non-terminal frame does not reopen the child.
- Android anchors a card to the assistant turn that was open when the child first appeared: that
  transcript key comes from the chat's own items, is not a tool id, and never correlates the child
  with the ordinary `delegate_task` row. The card therefore stands under its spawning turn and keeps
  that place as later messages and turns arrive. A card whose anchor is not in the displayed history
  (for example after an explicit refresh replaced live keys) stands after the last message, without a
  day of its own.
- A child can keep reporting after the parent's `message.complete`: such frames change only its card,
  not the transcript and not the composer's busy state. Cards are the joined chat's view, not stored
  history: Android keeps them in the chat controller's memory, so an ordinary history refresh
  preserves them and replacing the controller loses them. `session.events.since` has no card state.
- After rejoining on a new connection, Android asks `subagent.list({session_id})` for the joined live
  session if it still has running cards with server-issued child IDs, even when the parent is idle.
  A valid `subagents` list removes only those older running cards that are absent and have not since
  reported an event. It does not invent a completion or add cards for previously unseen children.
  Listed, terminal, queued-only and fallback-ID cards are left alone: the live list does not cover
  children that have not registered yet. Unavailable, unsupported, malformed or retired-join replies
  leave the last known state intact.
- Child events received while `session.resume` is pending are buffered on that transport, including
  a Send-triggered resume and a timeout retry on the same connection. Only events for the live session
  named by the successful reply are applied, before the roster can remove cards. If the bounded buffer
  fills and an event is dropped, the roster does not remove cards on that connection.
- How a tool run is identified and folded into a line, and why reasoning between two tool calls belongs
  to the group.
- Usage and cost totals, cached input, and when they settle.
- `Unknown —` cancellation and its event.

Source: `../app/src/main/java/org/evsyukov/hermes/chat/` (`Transcript.kt`, `ToolOutput.kt`),
`../app/src/main/java/org/evsyukov/hermes/ui/chat/ToolGroups.kt`.

## 8. Service messages

- Lines the server writes into the conversation for the model, and how they differ from what a person
  wrote: the expanded attachment context, finished background work, cron deliveries.
- A completed process normally has `display_kind=process_complete`. An untyped `user` copy can
  start with `[IMPORTANT: Background process ` or a counted `[IMPORTANT: N background process
  results arrived while this session was busy. …]` header, a blank line and the first process
  notice. The gateway ends the batch with an `[INTERNAL NOTIFICATION …]` footer. Require that
  boundary on untyped rows so excerpts and trailing questions stay visible. Hide the notice in fresh and
  saved history without dropping its paging anchor or joining the two answers around it. A saved
  reading position inside the old bubble moves to the next message without its old pixel offset.
- A cron report is a `user` row that opens `[Cron delivery: <job>]` and then the report; the job is
  speaking, not the person, and the report is what a client shows.
- A cron run's own prompt is a `user` row that opens `[IMPORTANT: You are running as a scheduled cron
  job.` — the directions to the agent, with the previous run's output in it. It has no words of the
  person in it at all.
- A skill the person invoked is one `user` row: `[IMPORTANT: The user has invoked the "<name>" skill,
  indicating they want you to follow its instructions. The full skill content is loaded below.]`, then
  the skill itself, then `The user has provided the following instruction alongside the skill
  invocation: <what they wrote>`, sometimes with a `\n\n[Runtime note: …]` after it. A bundle opens the
  same way with `"<skill> <skill>" skill bundle,` and keeps its instruction after `User instruction: `;
  a skill loaded for a new session starts `[IMPORTANT: The "<name>" skill is auto-loaded.` and leaves
  the person's words after `then run them with the terminal tool using the absolute path.`.
- A reply carried over from a chat platform starts `[Replying to: "<the earlier message>"]`.
- What a client does about it: the report is drawn as the job's own card, the cron prompt as a chip
  with no text, the skill invocation as a chip naming the skills plus the instruction the person
  wrote, and the reply as a quote over the message. The shapes are the Android client's own tests in
  `../app/src/test/java/org/evsyukov/hermes/chat/ServiceMessagesTest.kt`, which the macOS client
  reproduces case by case; they were not captured from a live row here.

Source: `../app/src/main/java/org/evsyukov/hermes/chat/` (`PlainText.kt`, `Transcript.kt`),
test `../app/src/test/java/org/evsyukov/hermes/chat/ServiceMessagesTest.kt`.

## 9. Approvals and questions

- A question comes as a request of the gateway, not as an event: a frame with an `id` and a `method`,
  answered with `socket.respond(id, result)` — the same id back — or refused with an error. The methods
  a chat client answers: `approval`, `clarify`, `sudo` and `secret`. Anything else is a question of
  another client (a window, a picker) and has to be refused at once, or the agent waits for an answer
  that will never come. Read from the Android client; not yet observed, because observing it means
  letting the agent run a command a person would have to approve.
- `approval {session_id, command, description, pattern_key, tool_name?, choices?}`. The kind is in
  `pattern_key`: `mcp_elicitation` is an MCP server confirming one action, the dashboard takes only
  `once` and `deny` for it; a key that starts with `plugin_rule:` is a plugin rule holding a tool, whose
  name is in `tool_name` or written into `command` as `<name> (plugin approval rule)`; anything else is
  a command the dashboard flagged as dangerous. `choices` lists what the dashboard offers, `["once",
  "deny"]` when it does not. The answer is `{"choice": "once"}` — one of the offered values.
- The canonical `hermes-gateway-v1` gateway does not ask for an approval as a server-to-client
  request. It sends a **notification**: outer `method: "event"`, `params.type: "approval.request"`,
  `params.session_id` the live session, and `params.payload` a generation-bound prompt —
  `{kind: "approval", prompt_id, execution_generation, command, description, choices, timeout_s?}`.
  There is no JSON-RPC `id` to answer. `choices` are the server's own (`["once", "deny"]` for a
  protected file write) and a client must show exactly those: no implicit always/session choice and
  no choice the server did not offer. The answer is a separate call,
  `approval.respond {session_id, execution_generation, prompt_id, choice}`, with the live session,
  the prompt's generation and prompt id taken from the event — not from the current connection or a
  newer prompt. It answers `{status: "resolved", prompt_id}` (or `already_resolved`), and the server
  then publishes `approval.settled {prompt_id, execution_generation}`. `prompts` may list several
  approvals at once — a terminal batch publishes its commands together — so a client keeps each by
  its own identity and retires only the one a settlement names. A prompt without a non-empty array
  of string `choices` is malformed and is not shown. A prompt left open is listed by
  `session.resume` in `prompts` (distinct from legacy `open_requests`); opening the chat again
  restores it, and a settlement of an older generation closes nothing newer. Verified live against
  server v0.23.6; the representative frames are `docs/fixtures/socket/approval.json`.
- `clarify {session_id, questions: [{qid, question, choices?}]}` asks a person for words or for one of
  some choices. The answer is `{"answers": {qid: "…" | null}, "outcome": "submitted"}`, or
  `{"outcome": "cancelled"}` when the person gives up.
- `secret {prompt, env_var?}` and `sudo {command}` ask for a value the agent cannot read for itself;
  the answer is `{"value": "…"}`, and a refusal is an error answer.
- A request the server stops waiting for — its deadline passed (clarify waits 300 seconds), the turn was
  interrupted, the session closed — is withdrawn by one event, `request.cancel {id, method, reason}`,
  with `reason` one of `timeout`, `interrupted`, `shutdown`, `resolved`, `session_closed`. An answer to
  an id that is no longer open is dropped without a reply. A request another client answered depends on
  the mode: the dashboard's own registry settles it without an event (`tui_gateway/server_requests.py`,
  `resolve_response`), so a client learns of it only from the `open_requests` of its next join; a
  gateway that owns the session (`gateway/session_server_requests.py`) withdraws it from every viewer
  with `reason: resolved`, also from the client that answered. Read from the source, not observed.
- The Android client shows a question whose request ended this way as expired (`timeout`) or closed
  (anything else), and closes one that a join no longer lists in `open_requests`. What a join confirmed
  holds only while the socket is on the connection the join's answer came over: the socket numbers each
  connection when it turns READY, before the gateway is counted as ready once `client.capabilities` is
  answered, and the answer to a question goes over that connection alone.

Source: `../app/src/main/java/org/evsyukov/hermes/chat/Approval.kt`,
`../app/src/main/java/org/evsyukov/hermes/chat/ChatController.kt` (`showQuestion`, `closeUnlisted`),
`../app/src/main/java/org/evsyukov/hermes/background/Notifications.kt`.

## 10. Attachments and files

- Files the agent delivers are named in its answer by `MEDIA:` lines, one file per line, as an absolute
  path on the dashboard: `MEDIA: /opt/hermes/reports/build.md`. The line is not part of the words a
  person reads — a client cuts it out and draws the file instead.
- The directive can appear in prose that talks about it, so a client has to check that what follows is
  a path and not a sentence: a value with a line break in it, or one longer than a few hundred
  characters, is text.
- `GET /api/files/download?path=<absolute path>` answers the bytes. Observed on v0.22.5 on 2026-10-30:
  with `Authorization: Bearer *** it answers `200` and the file's bytes (15 609 for a Markdown file); a
  path the dashboard does not have answers `404 {"detail":"Path not found"}`, and a path it cannot read
  answers `400`. A client that opens the file in a browser instead of fetching it puts the token in the
  query, `?path=…&token=…`, as the Android client does — the header is what an app should use.
- A file a person sends with a message does not go over HTTP: it goes into the live session, on the
  socket. A picture is `image.attach_bytes {session_id, content_base64, filename}`. On a session
  authority, `runtime.describe` opts into explicit uploads and the submit carries only that
  message’s `attachments: [{path, mime}]`. On legacy Dashboard, the next submit claims staged
  pictures. Even a `streaming` receipt can precede the worker claiming them. While a submission is in flight or
  a worker might still claim staged images, keep new photos and captions in the composer. Each
  `message.start` accounts for one worker; a failed launch can terminate before starting. An
  earlier completion does not clear a queued text worker. The legacy API can merge queued texts
  without identifying them, so missing starts can conservatively block photos on that live ID.
  Never enqueue the draft. Text-only submissions remain available. Detach known paths
  before the next submit on that live session, including after reopening the chat. If the server
  actually removed a still-staged image, warn the user. If an upload reply is
  lost, its path is unknown. The client blocks further sends on that live ID for the lifetime
  of the server connection object rather than risk attaching the picture to unrelated text.
  Start a new chat to continue. Any other file is
  `file.attach {session_id, data_url: "data:<mime>;base64,…", name}`, whose answer carries `ref_text` —
  the line the prompt has to carry so the agent knows the file. Both take a long timeout (two minutes
  in the Android client). Read from `../app/src/main/java/org/evsyukov/hermes/chat/ChatController.kt`
  and not yet observed; attaching to a chat that a person is using would leave the file in that chat,
  which is why it has not been tried.
- `POST /api/files/upload-stream` is the other route: a multipart body with `path`, `overwrite` and
  `file`, answering the path it wrote. The Android client has it and uses it outside a turn; whether a
  chat client needs it is `Unknown —`.
- Images: a row's `content` can carry parts of type `image_url` with a `data:` URL, and a user message
  names its pictures with `@image:` and its files with `@file:` lines, which the dashboard follows with
  the content it read in `--- Attached Context ---`. No such row appeared in the captures of
  `docs/fixtures/sessions/`, so that form is read from the client and not from the server.
- `Unknown —` size and type limits, and what a download of a directory does.

Source: `../app/src/main/java/org/evsyukov/hermes/data/files/AttachmentCache.kt`,
`../app/src/main/java/org/evsyukov/hermes/ui/viewer/` for the client side; the download route was
observed on v0.22.5 against the dashboard on loffe, 2026-10-30.

## 11. Integrations

- The `connection.request` event and the card it builds: accounts signed in through Nous, MCP servers
  with the keys they ask for, catalog plugins and skills.
- OAuth round trips in the browser: the return link the server gives the desktop client and not the
  phone, and `connectors.operation.wake` that finishes it.

Source: `../app/src/main/java/org/evsyukov/hermes/data/remote/Integrations.kt`,
`../app/src/main/java/org/evsyukov/hermes/ui/chat/ConnectionCard.kt`.

## 12. Push

- The plugin sends after every finished turn, from the process that ran it: the dashboard for its own
  chats, the gateway for Telegram, Matrix and cron. A turn of a `subagent` platform sends nothing; the
  turn that started it does.
- Its routes sit under `/api/plugins/hermes-push`, behind the dashboard sign-in: `GET /key` answers the
  VAPID public key (`{"key": "<base64url, uncompressed P-256>"}`), `POST /subscriptions` takes
  `{endpoint, p256dh, auth, name, device}`, `DELETE /subscriptions` takes `{endpoint}`, and
  `POST /test` pushes to every subscription. Observed on v0.22.5 on 2026-10-30: the plugin is loaded on
  the dashboard and `/key` answers.
- `endpoint` must be `https`. A subscription is RFC 8291 Web Push: the client's P-256 public key
  (`p256dh`, uncompressed, base64url) and a 16-byte `auth` secret; the body is aes128gcm for one record
  under VAPID (RFC 8292). `device` is a stable id of the client, and a new subscription of the same
  device replaces the older ones, so a reinstalled client does not get each push twice.
- What arrives is `{"type": "turn", "session_id": …, "platform": …, "job": …, "preview": …}`, the
  preview shortened to 600 characters.
- Nothing in the envelope is UnifiedPush's own: the plugin only posts to the endpoint it was given, so a
  platform without a distributor can be a subscriber too, as long as it can read that endpoint. A
  macOS client registers an ntfy topic as its endpoint, keeps the private half of its P-256 pair and
  the auth secret, reads the topic and opens the body itself — the receiving half of RFC 8291 in
  CryptoKit was held against this plugin's own ciphertext and opens it. What that needs beyond the
  protocol is a push service the client can read: on this deployment ntfy refuses to serve a topic to
  an anonymous reader (`403 forbidden`), so the client needs a user with read access to the `up*`
  topics.
- What the push service hands back is not the body as it was posted. Published to ntfy as base64
  (`?base64=1`), the encrypted body comes back in the stream as `message`, base64 again, with **no**
  `encoding` field to say so; read as text it is 348 bytes of base64 where the body was 260 bytes of
  ciphertext. A client has to try both readings and take the one that opens. Observed on 2026-10-30
  against `ntfy.evsyukov.org`.
- The other half was held against this plugin on the same day: a body encrypted by `webpush.py` for a
  subscription's own keys, posted to an ntfy topic, read from the topic's JSON stream as a user with
  `read-only` on `up*`, and opened by the macOS client — `{"type": "turn", "session_id": …,
  "platform": "cron", …}` came out as it went in.
- The plugin drops a subscription when the push service answers `404` or `410`, which is its answer to
  a phone that was wiped; ntfy does not, so a client that stops reading should delete its subscription
  on the way out.
- The phone announces every finished turn and suppresses one case only: the chat whose screen is open
  with the app in the foreground. The foreground service that keeps the process and the socket alive is
  not the app in front, nor is the list, the settings or another chat — a push is not dropped because
  the process is merely running. The same answer reaches the phone twice, as the socket's
  `message.complete` and as the push of that turn, and the client tells them apart by the answer's own
  words (the push carries its first 600 characters), never by a time window of the chat.

Source: `../server/hermes-push/` (`plugin_api.py`, `webpush.py`, `store.py`), observed on v0.22.5 against
the dashboard on loffe, 2026-10-30.

Source of the client rule: `../app/src/main/java/org/evsyukov/hermes/background/TurnWatcher.kt`
(`announce`, `showing`), `../app/src/main/java/org/evsyukov/hermes/push/PushMessages.kt`.

## 13. Failure modes

- The errors a client actually meets, with the state that causes them and the recovery that works:
  a refused `Host`, an expired token, a refused socket, a chat that cannot be pinned.
- Behaviour a client must not depend on.

Source: the Android client's issues, and the tests under `../app/src/test/`.

## 14. Fixtures

- Captured payloads in `docs/fixtures/<area>/<scenario>.json`, untrimmed, each with the server version
  and the request that produced it in a `README.md` beside them.
- A scenario both clients exercise is captured here as JSON, not only as Kotlin behind the fake gateway,
  so the macOS tests can replay it too.

## 15. Change log

Dated entries: the server version, what changed in behaviour, and the sections it touched.

### Optional persisted-turn correlation on Android

The pinned gateway v0.22.5 (`bf0203a794a07aac3ff764972ab9087baa4e4f4e`)
can include a positive numeric `user_row_id` in the **actual** `prompt.submit` RPC
result with the supported `status: "streaming"`. Other or malformed statuses,
including queued, steered and redirected results, do not establish that binding.
A same-owner/live-session `message.complete` can independently carry
`persisted_turn: {complete, user_row_id, final_assistant_row_id, row_ids}`.
Neither field is guaranteed on deployed gateways; completion can arrive before
its submit result. Android retains both observations without selecting a turn by
arrival order, text, timestamp or UI key.

Android retires an ordinary local copy only after one nonconflicting complete
receipt matches that submit's exact ACK and every addressed raw row is present in
the fetched session/profile, with consistent roles, final body and tool lineage.
Membership is checked **before** folding assistant/tool rows. A partial receipt,
missing ACK, malformed/conflicting IDs, another authorization/session/profile, or
a missing row keeps the local copy. The existing oldest-500 request is unchanged;
a missing row does not mean it was never stored. There is no assumed snapshot,
next-event, `after_id` or shared HTTP/socket cut guarantee.

Without that proof, fetched history stays in its existing order and retained
on-device observations keep the local prompt, selected file bytes, answer parts,
semantic tool frames and outcome. A live or recently completed reply uses the
ordinary transcript renderer, with folded tool work and no routine copy warnings.
The transcript does not render a separate on-device copies section or print raw
semantic frame JSON. This is a presentation change, not a local data purge.
A dedicated client DataStore
keeps semantic checkpoints and completed copies independently of the evictable
GET cache. Token deltas are not journaled individually. Normal controller close
captures the current partial transcript; abrupt process loss can precede that
checkpoint. Local write failures keep an in-memory pending copy and show a
storage warning. Refresh stored history in the chat menu reads history and retries
pending persistence; it never resubmits or treats a read as correlation proof. On
success, if no live turn is running and the transcript has not changed since
the refresh action (including time in the load queue), the chat shows the fetched
server copy. Otherwise newer live content stays visible. Read failure keeps the existing
transcript and reports an error. Automatic reload/reconnect retains its existing
merge policy. Explicit chat clear, profile removal and sign-out clear only their
admitted captured targets through the existing serialized ownership boundary;
retired or pre-clear writers cannot recreate their records.

A bound join publishes its turn snapshot before accepting current frames; delayed history/adoption cannot replay that older turn state. The working transcript may carry folded server work context as an explicitly uncorrelated display overlay; raw fetched history and on-device evidence remain separate, and this never supplies receipt identity. Producer clear provenance is captured before enqueue/launch and inherited by continuation frames. Journal transforms construct candidate bytes only; memory acknowledgements follow successful DataStore commit. Pending work is not a storage failure, and journal IO does not precede submit admission. Recovery tests cover wrappers/controllers in one process, not durable numeric authority identity across process recreation.

### Read marks and remote live bubbles

The read mark of an open names only what the screen showed: the exact write time
of the newest stored **answer** row on the page — the assistant's own text, not
its reasoning, tool rows, hidden rows, the user's words or the folded turn's
first-row time. A page with no timed answer (empty, untimed, or tool work alone)
marks nothing, so a later answer can never hide under an untimed watermark; an
earlier page that reveals the answer raises the mark when it is shown. The
detail's `last_active` is activity, not an answer, and never raises the mark. The
phone records the shown cut first, even when a newer answer is known, so a later
page can raise it; the sidebar mark and notification clear only when no known
answer is newer, falling back to the chat's activity when no answer time is known.
The phone does not send `PATCH /api/sessions/{id}` with `unread: false` for an
ordinary open: that route stamps the mutation's own time, not the answer the user
saw, and could hide an answer written while the request travelled. An explicit
mark-unread mutation is unrelated and stays.

A settled remote live bubble is replaced by a fetched page only when an exact
receipt proves it: the terminal's `persisted_turn` committed `row_ids` (and final
answer row) map to the one live item it closed, with the join's
session/profile/owner/transport provenance, and the page's own fresh receipt rows
contain every committed id with the final answer drawn under its own canonical
row key and body. A legacy terminal without row ids, a row outside the page, a
folded turn or any mismatch keeps the live bubble: a duplicate is preferred to
losing an answer the user saw, and an unmatched legacy bubble is never cleaned up
implicitly. Equal words, a shared anchor or arrival order are never identity. A
local send's copy still retires only through the existing ObservationBook exact
submit-ACK and receipt proof.

## 16. Chat commands

The composer recognizes a leading `/name [args]` token (names and aliases resolve
as the server's `resolve_command` does, case-insensitively). Prose that merely
contains a slash, an indented line, and any text with attachments stay ordinary
prompts. A recognized command never enters the prompt path on its own: its
result is a command card in the conversation — output, refusal or state — not an
assistant turn and not a recovery observation. The inventory of the pinned
command surface and its transport feasibility is in
[`research/slash-commands.md`](research/slash-commands.md).

### Dashboard mode

- `/restart` goes to the admin route `POST api/gateway/restart`. That route is
  the **force** restart (`hermes gateway restart --interrupt`): the graceful
  drain of the messaging `/restart` has no remote seam, and the client labels
  the force semantics honestly. The flow acknowledges, expects the disconnect,
  reconnects and confirms `gateway_running` from `api/status`. A lost
  acknowledgement is an unknown outcome: the request is never repeated blindly
  — the client disables transport-level retries for it, and the server coalesces
  restarts; a server refusal is shown as a refusal.
- `/stop` interrupts through `session.interrupt`; `/new` opens a fresh chat and
  `/model` opens the chat's model picker, as the desktop surface does. The picker
  expands only the chat's current provider at first, folds providers behind
  accessible headers, keeps model rows keyed and lazy while open, and its filter
  matches provider name/slug or model id across folded groups; clearing restores
  the user's expansion. Its explicit refresh asks `api/model/options?refresh=true`
  (ordinary opens and reads after a set stay unforced) and keeps the current list
  if the refresh fails. Live `session.resume` `info` and `session.info` carry
  `provider` beside `model`; older payloads without it fall back to the model name
  only when unambiguous. The settings Model screen uses the same grouped folding
  and its refresh button also sends `refresh=true`.
- Every other recognized command goes to `slash.exec`
  (`{session_id, command}`), the reviewed local path: the server runs its reads
  and admission-fenced controls and refuses the rest with `unsupported_command`
  (a `data.detail` hint may ride along). The client shows the refusal verbatim;
  it does not hard-code the refusal list. An answer of type `exec` shows its
  `output`; an answer of type `send` or `skill` submits the `message` the server
  built through the ordinary prompt path (shown as `display`), never through
  command parsing again.
