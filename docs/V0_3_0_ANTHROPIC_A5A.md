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

## Completion and position

GCM authenticates the position chosen by the writer. On its own, it cannot
tell whether a writer encrypted the same completion again at the next position.
The stream verifies the original request by identity. That request now fixes
the local append precondition **before** a completion exists. Both replay
factories carry that same precondition. Wrapping the result again cannot
change it, and rebuilding the request loses the stream identity.

- A request without a target can only create a new conversation at position
  zero with revision zero. This is the only case produced by A4b.
- For subsequent positions a verified load supplies an immutable snapshot
  of scope, revision and the ordered ciphertext digests. The prefix length
  fixes the next position. Append checks the request's snapshot against the
  authenticated live catalog in the same transaction as publication. A newer
  revision argument cannot rebase a stale completion, even after a rename.
  Different histories at equal revision and length fail too.
- One completion can publish at most once along an intact history. Competing
  requests for the same position cannot both win. Independently completed
  turns can have identical canonical content. There is no content deduplication,
  persistent inference receipt or guarantee against restoring an old snapshot.

The process mutex covers all store instances. Cooperating processes must use
the same lock file and no-backup directory. The file lock spans key and
database opening through transaction completion and database close. Waiting
on the file lock and platform calls can delay cancellation. The store checks
cancellation before the operation and again before marking the transaction
successful. An observed cancellation there rolls back the operation. Initial
key and empty database provisioning are separate. Cancellation after the
last check, commit errors or loss of the return value can leave an uncertain
outcome. Reload and reconcile before another action. Neither matching text
nor an advanced revision proves which competing operation committed.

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

Each new conversation consumes one permanent slot across all owners and
generations. Deleting every conversation still leaves 128 slots occupied
once that many identities have been created. Further creation then fails,
even with free bytes and no live conversations. Existing live slots can
still be updated within quota. There is no automatic recycling or reset.
A future retention design must preserve protection against stale writers.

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

Require PASS for prepare, reopen and verify. The interrupt process must end
by force-stop while its transaction is open. Before the first database open,
reopen checks a separate readiness file tied to the interrupted PID and a
journal larger than 512 bytes, then consumes readiness. Skipping interrupt,
timing out through normal rollback or repeating reopen must fail.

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

## Before A5c

The append target is a local write precondition. It adds nothing to the
single-turn request body and cannot demonstrate which history the provider
received. Later integration must derive the target and actual request from
one verified load, bind the exact ordered history used on the wire to that
operation and recheck cumulative limits. Preserve the original request and
terminal result through a single commit decision shared with Stop. Recheck
the active operation, credential lease, billing route, scope and model at
dispatch and commit. Resolve ambiguous outcomes without automatic inference
or storage retries. Never silently skip a rejected exchange, reconstruct
from display text or treat a local commit as proof of provider delivery.
