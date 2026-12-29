# A5a · Encrypted native Anthropic history on Wear

This is a storage foundation only. No composer, history UI, inference commit,
continuation or startup path calls NativeConversationStore. Production discovery
and Send remain off. The [A4b session](V0_3_0_ANTHROPIC_A4B.md) still holds
its candidate in memory. OpenAI and OpenRouter retain their existing
`conversations.db` schema and behavior. Version and v0.2.1 gates are unchanged.

## Threat model

Protect chat content, titles, credential scope, workspace, model and UUIDs
from disclosure in copied app files, SQLite journals and backups. Reject
modified, missing, added, reordered or substituted rows before use. An observer
can still see the namespace, file sizes, update timing, numeric slots, exchange
positions and ciphertext lengths. There is no padding or secure flash erasure.
Old ciphertext can survive in free pages or copies.

The trusted boundaries are the app process, caller-supplied current scope,
[Android Keystore](https://developer.android.com/privacy-and-security/keystore)
and platform SQLite. This does not protect against an attacker using the
running app or its key, process memory inspection, denial of service or a
consistent rollback of authenticated state. In particular, an earlier catalog
with identical exchange rows can roll back a rename. Revisions detect competing
writers. There is no external monotonic counter. No hardware backing claim.

## Storage contract v1

- Use `anthropic-native.db` in
  [noBackupFilesDir](https://developer.android.com/reference/android/content/Context#getNoBackupFilesDir())
  with a dedicated AES-256-GCM key under
  `io.github.grassified.wristprompt.anthropic.history.v1`. GcmRecord v1
  uses a fresh provider-generated 12-byte IV and a 16-byte authentication
  tag per encryption. Only ciphertext and structural integers reach SQL.
  Never pass credentials, display transcripts or image data to this store.
  Failures expose a fixed storage error without raw causes or payload logging.
- Both record kinds authenticate a domain containing archive v1, anthropic,
  ANTHROPIC_API_KEY, billing policy 1 and API 2026-10-21. The encrypted
  catalog authenticates every permanent slot, owner, generation, workspace,
  exact model, conversation UUID, title, revision, total sealed bytes and
  ordered list of SHA-256 digests of sealed exchanges. Count comes from the
  list. An empty list with empty title and zero bytes denotes a tombstone.
  Exchange AAD additionally includes the slot, zero-based position and
  serialized ReplayScope. A checksum alone never grants write authority.
- Append accepts only AnthropicTurn.Replay. The original block request and
  its stream-issued completion must pass the [A4a codec](V0_3_0_ANTHROPIC_A4A.md).
  Commit and restore validate canonical bytes against the independent scope.
  Reject the entire pair on any image reference, snapshot, malformed block,
  incompatible version or limit failure. Preserve text block order. Never
  construct replay from display text or save a partial pair.
- List filters by owner, generation, workspace and exact model. Load requires
  the entire ReplayScope. Every operation checks the catalog and all row
  positions, lengths and digests. Load and mutations of an existing slot
  also decrypt and validate its complete history. A damaged row can block
  the entire archive. There is no partial result or automatic repair.
- A process mutex and file lock serialize provisioning and access. Each
  operation uses a SQLite transaction with DELETE journaling and FULL sync.
  A fresh UUID requires revision zero and an initial title. Append only at
  the next position. Later mutations require exact scope and current live
  revision. Append, rename and delete advance revision with overflow checks.
  Delete removes exchange rows and publishes a permanent tombstone atomically.
  A late completion cannot reuse that slot or UUID. A lost result may follow
  a successful commit. Reload before deciding what happened, never auto-retry.

## Bounds and recovery

| Scope | Ceiling |
| --- | --- |
| Canonical exchange | 512 KiB plus 29 bytes for GCM framing |
| Conversation | 16 complete exchanges and 2 MiB sealed exchange bytes |
| Title | 120 UTF-16 units, valid Unicode and nonblank |
| Archive | 32 live conversations, 128 permanent slots including deletions |
| Total sealed exchange data | 8 MiB |
| Sealed catalog | 256 KiB |
| Main database file on open | 32 MiB |

The logical quotas exclude SQLite pages and temporary journal space. Reserve
no disk space in advance. Reject overflow without eviction or truncation.
SQL bounds blob projections before CursorWindow transfer and caps rows at
the authenticated count plus one. A full scan trades bounded I/O for detection
of orphans and truncation. Watch latency at capacity remains unmeasured.

Only a fresh namespace can provision a new key. Missing keys, missing database
with a surviving key, incomplete provisioning, invalid ciphertext and unknown
schemas fail closed. SQLite may roll back a hot journal on open. A custom
[corruption handler](https://developer.android.com/reference/android/database/DatabaseErrorHandler)
prevents automatic deletion. No downgrade, migration, key replacement,
compaction or reset is provided. An interrupted first initialization can
require separate recovery. Losing the key makes data unrecoverable. Loss of
both database and key can be indistinguishable from a fresh install.

## Synthetic verification

Run the JVM and app checks from [AGENTS.md](../AGENTS.md). Build the opt-in
runner with `./gradlew --offline -Pwristprompt.nativeStorageAcceptance=true :wear:assembleDebug :wear:assembleDebugAndroidTest`.
Install the two debug APKs only on a fresh disposable Wear AVD. Set
ANDROID_SERIAL to that AVD and verify its name. The test intentionally
damages its own native database. Never run on an owner installation.

```sh
pkg=io.github.grassified.wristprompt
runner=$pkg.test/$pkg.anthropic.NativeStorageInstrumentation
adb shell am instrument -w -e checkpoint prepare "$runner"
adb shell am instrument -w -e checkpoint interrupt "$runner"
# In a second terminal with the same ANDROID_SERIAL, only after
# "A5a interruption ready", within 60 seconds
adb shell am force-stop io.github.grassified.wristprompt
# After the interrupted runner exits
adb shell am instrument -w -e checkpoint reopen "$runner"
adb shell am instrument -w -e checkpoint verify "$runner"
```

**VERIFIED ON EMULATOR** · One disposable API 36 x86_64 Wear large round
AVD. Checked Keystore key properties, missing-key refusal with a sentinel
file, native SQLite restart, force-stop during an uncommitted test transaction,
scope and revision rejection, tampering, schema refusal, capacity, deletion
and competing writers. The test scanned files including the open journal
for fixture strings. A separate logcat marker check found no matches.
The interruption uses direct SQLite writes to simulate an incomplete change.
This does not establish reboot, hardware key loss, physical performance,
battery cost or live provider behavior.

## Before A5b

Require authenticated reservations for immutable private attachment copies.
Bind each to the exact owner, route, generation, workspace, model, conversation,
position and block. Verify identity, revision, dimensions, sizes and digests
before atomic publication and on restore. Define attachment and cumulative
quotas, crash and cancellation rollback, orphan collection, tombstone cleanup
and migration tests. Library changes must never invalidate committed copies.
Keep rejecting image turns intact until these checks exist. Later integration
must independently recheck the current operation, lease and billing target.
