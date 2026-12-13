# Hermes for Android

An Android client for the [Hermes Agent](https://github.com/NousResearch/hermes-agent) dashboard
(`hermes dashboard`, tested against v0.22.5). The chat works like the ChatGPT app: chats in a
drawer, a new chat from the pencil button or by pulling the chat up past its last message.

## What it does

- Chats stream over the dashboard's JSON-RPC socket (`/api/ws`): Markdown, reasoning, tool runs
  folded into one line, files the agent delivers (`MEDIA:` lines), approvals and questions of
  the agent. Under the chat title, next to the model, the chat shows the tokens it has spent
  (cached input included) and their cost, as the server totals them after each turn; a name too
  long to leave room beside it moves the totals to a second line rather than off the screen. Answers,
  reasoning and the prose tools return (subagent summaries, skills, pages) render as Markdown; terminal output and diffs stay as printed. What the server writes to the
  model on its own, such as a finished background process, is not shown. Notifications carry
  the text without Markdown syntax. The socket connects while the app checks the server at start,
  and a message sent before it is up says that the app is connecting.
- The drawer lists chats by date, with pinned chats, the cron runs and the archive. A chat that came
  in from elsewhere names its source on its row (Telegram, Matrix). Cron runs are not among the
  chats: they have a screen of their own in the drawer, where the runs of one job under one date
  heading fold into a single row named by the job, with a count and a chevron that opens the other
  runs. Search uses the server's full-text index.
- The message field has the attach button, the text and send; while a turn runs, send queues the
  message, or stops the turn when the field is empty. There is no dictation button: the keyboard's
  own voice input still types into the field, and an answer can still be read aloud. The words being
  written, the files picked and the place in the chat stay while another screen is open over it.
- Hermes chat commands work in the field: type `/help`, `/status`, `/new`, `/stop`, `/title <name>`
  and the rest of the server's command surface. A command runs on the server's own command path and
  shows its output, refusal or state as a card in the chat — it is never sent to the model as a
  prompt, and text that merely contains a slash stays an ordinary message. `/restart` restarts the
  gateway from the chat: it is the force restart (active runs are interrupted), the app waits for
  the gateway to come back and confirms it, and a lost acknowledgement is never blindly repeated.
  On the stock API channel only the commands that channel supports are offered (`/new`, `/stop`,
  `/title`, `/approve`, `/deny`, `/help`); the rest are reported as unavailable there.
- Attachments: photos, camera, any file. Pictures, PDF, Markdown, text and code, audio and
  video open inside the app.
- Hermes is in the Android share sheet. A link, text, pictures or files shared from another app
  open in a new chat of the active server: the text in the field, the files as attachments. Three
  buttons above the field send it at once: Summarize, Find related, Create a task; the agent picks
  the connected service for the result. A message of one's own can go instead.
- A question of the agent is a card in the chat, under the answer that asked it: its choices, a field for
  one's own words for each question, Answer and Cancel question. Only these two buttons answer it;
  scrolling, swiping, Back or leaving the chat do not. The words and choices on a card stay while another
  screen or another chat is open, and an answered, cancelled, expired or closed card keeps its questions
  with the answer given in its place in the chat; the phone keeps both in memory for as long as the app
  stays on that server. A reader of older messages is not moved to a new question: a button over the chat
  says that the agent waits and leads to it. After a reconnect the chat shows again the questions the
  server still waits on, once each, closes those it no longer does, and never opens again one the server
  has ended.
- When the agent needs an integration, a card under its answer connects it: accounts through
  Nous (sign-in in the browser, several accounts of one service by name), MCP servers with the
  keys they ask for, and plugins and skills of the catalog with their source, scan and advanced
  choices. The server gives the phone no link back from the browser, so the app asks the server
  to check the account when the user returns to it. A card that waits while its chat is not on the
  screen — the app in the background, another screen or another chat in front — raises a notification.
- The server section shows status and changes the gateway, model, `config.yaml` (by schema or as
  raw YAML), `.env` secrets, cron jobs, skills, toolsets and channels, and shows logs and usage.
  Steps that break or delete something ask first. Choosing the default model saves it to
  `config.yaml` and needs no gateway restart: a chat started afterwards uses it, and an open chat
  that has not picked a model of its own takes it at its next turn.
- Integrations, in the server section, list the accounts connected through Nous and the MCP
  servers. An account shows its state, the reason it failed and the tools of its service, marked
  as reading, changing or deleting data; it connects, reconnects and disconnects from the phone.
  A server shows where it comes from, what it starts or calls, its sign-in, the tools the agent
  may use and its last test; a remote one signs in with OAuth in the browser. Servers of the
  catalog Nous approved install with the keys they ask for, after the app shows what they clone,
  build and start.
- A turn keeps running after the app is left: a foreground service holds the socket, and the
  answer arrives as a notification. Every finished turn of every chat is announced, and the one
  exception is the chat whose screen is open in front of the user: the list, the settings and another
  chat do not count, and neither does the service that keeps the app alive. The same answer comes
  twice — over the socket and then as the push of that turn — and is one notification; a later answer
  is always a new one. Approvals, questions of the agent and cards notify on the same rule as answers:
  only the chat on the screen asks itself instead. Approvals can be answered from the
  notification.
- A chat that is not on the screen — the app in the background, or the settings or another screen
  over it — keeps its connection, its notifications and every word of its answer, but does not
  rebuild the answer for each word that streams nor redraw it: the words wait in a buffer and join
  the answer at the next tool, message boundary or when the chat is shown. Shown again, it shows
  everything at once and asks the server nothing. The open drawer does not hide the chat, as it does
  not for the notifications. The screens take new state only while the app is in front. This saves
  work on the phone; it does not change what the network delivers, and no battery measurement backs a
  figure.
- Android posts reply notifications when they are enabled in the app and allowed by the system.
  No server plugin, UnifiedPush distributor or permanent connection is required. Without a live
  connection or push, updates arrive on the background check schedule, subject to Android's battery
  and network restrictions. The optional `server/hermes-push` plugin and a UnifiedPush distributor
  such as ntfy can signal an earlier check after a finished reply; the app fetches notification text
  from the server itself. See `server/hermes-push/README.md` for setup, including self-hosted ntfy.
  While the permanent connection is on, Settings shows whether battery optimization is on for the
  app and opens the system list to change it. Push needs no exemption: the distributor holds the
  connection.
- Opened conversations stay in private app storage. The phone shows saved messages offline,
  refreshes the newest page first and fills in missing history automatically. The offline screen
  lists saved chats. Deleting a chat, signing out or removing a server removes its local history.
  Clearing the temporary cache does not. The cache limit (500 MB by default under Settings → Data)
  covers temporary responses, not saved messages. Attachment downloads are cached separately.
  On upgrade, open a chat online once to populate its history. Old temporary responses are not
  trusted as transcripts because they cannot identify the original endpoint and account.
- English interface with a Russian translation; Android 13+ lets the app use its own language.

## Reaching the server

Each server has its own route:

| Route | When |
|---|---|
| Direct | The phone reaches the dashboard: public address, the Tailscale app, home Wi-Fi |
| Tailscale (built in) | The app joins the tailnet itself through `tsnet`; no VPN slot, another VPN keeps running |
| SOCKS5, HTTP | A proxy that reaches the server, with an optional login |

The built-in node takes a Tailscale or Headscale control URL and an optional pre-auth key;
without a key it shows a login link.

A server can also be set up from a link, which fills the form without typing keys on the phone:

```
org.evsyukov.hermes://add-server?url=hermes.example.org&route=tailscale&control=https://hs.example.org&key=<pre-auth key>
```

`route` is `direct`, `tailscale`, `socks5` or `http`; a proxy takes `host`, `port`, `user`, `password`.

## Sign-in

The app uses the dashboard's `native_pkce` flow. The dashboard accepts only a loopback redirect,
so the app listens on `127.0.0.1` while the sign-in page is open.

- A directly reachable server signs in through a Custom Tab, where passkeys work.
- A server behind a proxy or the built-in tailnet signs in inside a WebView whose traffic takes
  the server's route. Passkeys work there only after the identity provider publishes
  `/.well-known/assetlinks.json` with the app's signing certificate; otherwise use the login code
  of the identity provider, or sign in once through the browser.

## Installing

Signed APKs for arm64 phones with Android 12 or later are on the
[releases page](https://github.com/juev/hermes/releases).

## Building

```bash
./scripts/build-tailnet.sh        # optional: app/libs/tailnet.aar, needs Go and the NDK
./gradlew :app:assembleDebug
./gradlew :app:testDebugUnitTest
```

The native build needs JDK 21, Python 3 and the NDK revision in
`scripts/android-ndk-version`. Install it with
`sdkmanager "ndk;$(cat scripts/android-ndk-version)"` and set `ANDROID_HOME` to your SDK.
Put the Go version from `tailnet/go.mod` on `PATH`; the script builds `gomobile` and
`gobind` with that Go executable and records their compiler versions and hashes.
An inherited NDK override must point to that SDK's pinned NDK directory;
missing tools or a conflicting override fail before native generation.

The script checks the generated AAR immediately. CI also checks every native library
in the debug and release APKs; release checks the renamed APK before uploading it.
These checks require the arm64 tailnet library, valid ELF LOAD alignment of at least
16 KiB, and uncompressed APK libraries at 16 KiB ZIP offsets. APK checks also run
the selected real `zipalign -c -P 16 -v 4`. Toolchain details, hashes, segment results
and zipalign output are retained under `build/native-evidence/` on success or failure.
For a separate artifact, run:

```bash
python3 scripts/validate-native-artifact.py app/libs/tailnet.aar --report aar-report.json
python3 scripts/validate-native-artifact.py app/build/outputs/apk/debug/app-debug.apk \
  --zipalign "$ANDROID_HOME/build-tools/37.0.0/zipalign" --report apk-report.json
python3 -m unittest discover -s scripts/tests -v
```

Choose an installed SDK build-tools `zipalign` path. Report files must be new;
existing files and aliases are rejected. The validator uses bounded archive and ELF
parsing without extracting member paths; unsupported formats, including ZIP64,
fail closed. Static alignment checks leave device startup and tailnet connectivity
to the runtime gate.

Without `tailnet.aar` the app builds and the built-in Tailscale reports itself unavailable.
Next to the node the script writes the licenses of its Go modules, and AboutLibraries collects
those of the Maven libraries; both appear under Settings → Licenses. A library under any license
but Apache-2.0 fails the build until its copyright notice is added in `app/aboutlibraries/licenses`.
A release is signed from `HERMES_KEYSTORE`, `HERMES_KEYSTORE_PASSWORD`, `HERMES_KEY_ALIAS` and
`HERMES_KEY_PASSWORD`. A tag `v1.2.3` makes CI build the signed APK and publish it as a release;
a tag with a suffix, `v1.2.3-rc1`, becomes a pre-release. The version code comes from the tag:
`v1.2.3-rc4` gives 1020304 and `v1.2.3` gives 1020399, above all of its candidates, so an updater
sees every release as new. A tag of any other shape fails the build.

## Known limits

- Without the hermes-push plugin, news needs a permanent connection or waits for the periodic
  check (15 minutes at least); the dashboard has no push of its own.
- On a plain `hermes dashboard` the REST session routes refuse sessions that live in the dashboard
  process, so the app renames, archives and deletes them over the socket. Pinning has no socket
  method, so such a chat is pinned on the phone only: other devices and the desktop do not see
  that pin.
- The dashboard in gateway mode (`session_authority`) is handled for the common calls only.
- A message whose submission answer is lost is kept and marked "Delivery not confirmed". The
  dashboard's `prompt.submit` has no client message id and no idempotency key, so the app never
  resends it on its own; what that means for retries and history is in
  [docs/delivery.md](docs/delivery.md).

## License

[MIT](LICENSE).
