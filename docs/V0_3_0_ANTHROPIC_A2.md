# Native Anthropic model discovery · A2

Production discovery is compiled off. The Account & Connection entry requires
both a configured A1 key and an enabled catalog. There is no runtime override,
inference route, automatic fetch, billing switch, Messages call or Send action.
OpenRouter Send and v0.2.1 release gates remain unchanged.

## Request and workspace contract

- [List Models](https://platform.claude.com/docs/en/api/models/list) uses
  GET https://api.anthropic.com/v1/models with anthropic-version 2026-10-21.
  The only parameters are limit=20 and, after page one, after_id from the
  verified last row. Keep service order. Do not interpret availability as
  permission to send, account credit or model capabilities.
- [Developer keys](https://platform.claude.com/docs/en/manage-claude/api-keys)
  permit Bearer authorization. Send that header alone for authentication.
  Organization keys require an explicit workspace. Single-workspace keys
  can also name their own workspace. Since A1 stores opaque keys, require
  an explicit Claude Console ID for both, including the default workspace.
  Local syntax accepts wrkspc_ followed by ASCII letters and digits up to
  128 characters total. No key classification, Admin API or workspace lookup.
- [Workspaces](https://platform.claude.com/docs/en/manage-claude/workspaces)
  documents the response identity. Each successful page must return exactly
  one anthropic-workspace-id matching the request. Reject missing, duplicate,
  combined or changed values and discard the whole catalog. Never infer the
  next workspace from a response.
- Limit each identity-encoded response to 256 KiB and 12 seconds. Stop at
  10 pages (200 models). Reject incomplete pagination, duplicate IDs, cursor
  mismatches, invalid UTF-8, duplicate JSON fields and ambiguous empty pages.
  Reuse A0 JSON limits and native ID syntax. Only type, id, display_name and
  pagination metadata are consumed. Ignore ancillary metadata. Future ID
  formats outside A0 or names exceeding 160 UTF-16 units fail closed.
- No redirects, retry, alternate destination or credential fallback.
  [HTTP errors](https://platform.claude.com/docs/en/api/errors) offer local
  guidance for key, billing, access, limits and connectivity. Refresh manually.

## Selection and ownership

Enter the workspace, explicitly refresh, then search by display name and tap
a discovered model. Manage favorites separately. Stable partition preserves
order within both groups. No first-row default. Only a previous explicit
selection present in the complete current catalog can be restored.

The A1 vault owns every request. Check its owner, generation, key and lease
epoch around each page and before accepting results. Rotation, removal and
storage uncertainty retire the epoch. Refresh, Stop, workspace change and
leaving the screen cancel the operation and HTTP call. Ignore stale controls
and keyboard results. Serialize preference edits with credential mutations.

Wear Preferences DataStore anthropic_models holds selected and favorite IDs
under native billing identity, random owner, generation and SHA-256 of the
workspace ID. No key, raw workspace ID, display name or catalog is persisted
there. Absent IDs remain dormant until rediscovered in the same scope. Retired
owners' preferences are unreachable but not purged. Re-enter the workspace
after leaving. OpenAI and OpenRouter stores and conversation scopes are separate.

## Synthetic validation

Run the following with JDK 17 and the project Android SDK.

```sh
./gradlew --offline :wear:testDebugUnitTest :wear:assembleDebug :wear:assembleRelease :wear:lintDebug
python3 tools/check_scenario_isolation.py
```

On a disposable Wear AVD, install the debug APK and launch
`io.github.grassified.wristprompt/.anthropic.DebugAnthropicCatalogActivity`.
This debug-only entry seeds a synthetic key and workspace, intercepts HTTP
before DNS and uses isolated preferences. Refresh models, select the second
row, favorite it in Manage favorites and return with Done. On API 36 the two
fixture pages appeared in order, initially unselected. Birch moved above
Alder and remained selected. Keyboard entry, accessibility, real transport,
paired handoff and physical behavior were not verified.

## Before A3

Review [API versioning](https://platform.claude.com/docs/en/api/versioning).
[A0 Messages](V0_3_0_ANTHROPIC_A0.md) still targets 2023-06-01. Discovery
does not establish compatibility with that version. Verify or migrate the
request, stream and terminal contracts before integrating inference. Require
explicit billing consent, a current workspace-bound model and lease checks
at dispatch and commit. Define versioned native block replay with exact
provider, owner, workspace, model and policy isolation. Preserve cancellation,
reject incompatible history intact and verify [A1](V0_3_0_ANTHROPIC_A1.md)
paired setup separately. Live discovery and Send need separate authorization.
