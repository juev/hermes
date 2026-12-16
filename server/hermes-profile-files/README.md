# hermes-profile-files

Optional dashboard plugin for **Settings → Agent → Instructions and memory** in Hermes Android.
Install only on a trusted, authenticated, single-user dashboard. Its authenticated users can read
and change the serving profile’s instructions and personal memory, including what future chats
receive. No model, chat transcript, phone disk cache or notification service is involved.

## Enable on the server

1. Use a POSIX Hermes installation with dashboard plugin APIs and file locking. Copy this directory
   to `<HERMES_HOME>/plugins/hermes-profile-files` for the intended profile. This is separate from
   `hermes-push`. The Android app does not deploy it or pick another profile by name.
2. Before enabling, check the repositories containing `SOUL.md`, `memories/MEMORY.md` and
   `memories/USER.md`. **Save can publish personal data.** Use only trusted private upstreams,
   review local hooks and Git configuration, and make sure credentials and signing work
   non-interactively for the plugin process. The phone never receives Git credentials.
3. Run `hermes plugins validate <plugin-directory>` and `hermes plugins enable hermes-profile-files`
   in that profile. Reload the dashboard if it does not pick up the new routes. To remove access,
   run `hermes plugins disable hermes-profile-files` and reload the dashboard.

## Save behavior

The phone calls `GET` and `POST /api/plugins/hermes-profile-files/files/{name}` with only the
three basenames above. The server uses its own active home. A read returns `text` and `revision`;
a save supplies both, and returns a new `revision` and `sync`. Use UTF-8 up to 256 KiB per file.
The plugin edits raw files, not individual memory entries. Keep the `§` separators and the
configured memory budgets. Start a new chat to pick up changes.

Save checks the revision under the sibling `.lock` used by Hermes memory writers and replaces the
file atomically. Another editor that ignores the lock can still race with it. Copy your draft
before refreshing after a conflict. Leaving with unsaved edits requires confirmation. Drafts live
only in the open editor; changing accounts or losing the activity discards them.

- Missing Git, no repository, untracked file or no changes: no commit. No repository is created.
- A clean tracked file gets its own commit. Other staged files stay staged. A dirty target,
  detached checkout or commit failure leaves the saved text on disk for manual review.
- Push only that commit to the configured upstream branch when its remote tip matches the parent
  and there is a single matching fetch/push destination. No force, pull, tag or branch creation
  is requested. Without an upstream, on divergence or after a failed push, inspect the local
  commit and sync manually. A lost response is not proof of failure; reopen before retrying.
