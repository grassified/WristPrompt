# A5b · Encrypted native attachment archive

Only the isolated Wear archive accepts completed image turns. The
[A4b session](V0_3_0_ANTHROPIC_A4B.md) still holds its candidate in memory.
No inference, startup, history UI or continuation path calls this store.
Production discovery and Send stay disabled. Legacy databases, version
metadata and v0.2.1 release gates are unchanged.

## Upgrade and publication

New installations create schema 2 in `anthropic-native.db`. Existing
[A5a](V0_3_0_ANTHROPIC_A5A.md) installations retain their no-backup directory,
Keystore alias and AES-256-GCM key. Within the first operation's transaction,
check the exact v1 schema, authenticate the canonical v1 catalog, verify all
exchange commitments and decode every live text exchange under its recorded
scope. Create the attachments table, seal the same directory under catalog
domain 2 and advance SQLite user_version. V1 entries omit the empty photo
list. No exchange is re-encrypted. Preserve permanent slot order, titles,
scopes, revisions, ciphertext hashes, byte totals and tombstones. Failure
before commit rolls the upgrade back too. Reject unsupported schemas, mixed
versions and downgrade. A5a cannot read v2.

- Only an original request and its stream-issued completion can produce
  replay. Revalidate the [A4a canonical record](V0_3_0_ANTHROPIC_A4A.md)
  and every private snapshot. After request preflight, the turn takes its
  own copies of both input arrays before validating and encoding them.
  Later mutations by the caller cannot invalidate or replace replay.
  Check the exact scope, pinned non-deleted image metadata,
  lengths, dimensions, both SHA-256 digests and Android decoding of both
  JPEGs. Recheck copies after validation. A missing or invalid block rejects
  the whole exchange.
- Preserve A5a's creation and append rules. The request captures the revision
  and ordered exchange and attachment commitments before completion.
  Revalidate the complete existing conversation before mutation. A newer
  revision argument cannot rebase a stale or duplicate completion.
- Each JPEG occurrence has its own row keyed by slot, exchange position and
  actual user block index. Seal the exact normalized image followed by its
  thumbnail in one GcmRecord with a fresh 12-byte IV and a 16-byte tag.
  The authenticated byte counts define the split. No Base64, recompression,
  shared files, library lookup or cross-turn deduplication.
- Attachment AAD includes the A5a provider, route, policy and API domain,
  attachment format 2, slot, both positions, sealed exchange digest, complete
  ReplayScope and serialized LibraryImage including defaults. This binds
  owner, generation, workspace, model, conversation, image UUID, revision,
  dimensions, byte counts and both digests. The encrypted catalog commits
  to each ordered occurrence, sealed length and ciphertext SHA-256.
- Insert the exchange and all attachments and replace the catalog in one
  transaction. Every operation checks the two ordered row sets against
  the authenticated directory. SQL limits rows to the expected count plus
  one and bounds BLOB projections before CursorWindow transfer. Load
  authenticates and decodes every block of the requested conversation.
  The caller gets defensive copies by block index. Missing, extra, corrupt
  or substituted rows can block the entire archive. Never repair from
  display text or a mutable library.

## Quotas and recovery

| Limit | Ceiling |
| --- | --- |
| Each normalized JPEG and thumbnail | 768 KiB at 1,280 px and 24 KiB at 160 px per edge |
| Sealed attachment row | 792 KiB plus 29 bytes |
| One turn | Six distinct image IDs, A4a 4 MiB wire and 512 KiB canonical limits |
| One conversation | 12 occurrences, 4 MiB sealed attachments, 16 exchanges, 2 MiB sealed exchanges |
| Entire archive | 48 occurrences, 8 MiB sealed attachments and 8 MiB sealed exchanges |
| Directory and file | 32 live slots, 128 permanent slots, 256 KiB sealed catalog, 32 MiB database on open and during writes |

Count repeated IDs in separate turns at full cost. The combined 16 MiB
payload budget excludes the catalog, SQLite pages and journal space.
These logical ceilings do not guarantee that every permitted combination
fits. Overflow and free pages count toward the database size. A desktop
SQLite allocation probe with 64 KiB pages, 510 exchange blobs of 16,440
bytes, 48 attachment blobs of 174,762 bytes and a 64 KiB catalog took
46.125 MiB without the physical cap. This synthetic probe
used desktop SQLite. Set and check the 32 MiB SQLite
maximum on each open so a write can fail before it would prevent reopening.
A full disk or page limit can also prevent migration or cleanup. Existing
oversized files still fail closed. There is no reservation, eviction or trimming.

Delete validates the
live scope and revision, removes exactly that slot's rows and advances its
permanent tombstone atomically. Other conversations and library files are
independent. There are no external staging files to sweep. Reject unexplained
orphans and leave the database intact. No secure erasure guarantee.

A5a locking, DELETE journaling, FULL sync and the final cancellation check
still apply. Check cancellation during scans, decoding and encryption and
between inserts. Platform calls and lock waits can delay it. Cancellation
observed before marking success rolls back the transaction. SQLite can
recover an interrupted transaction at reopen. A late cancellation, commit
error or lost response can leave the outcome uncertain. Reload and reconcile
without retry. Initial key provisioning remains separate. Key loss,
interrupted provisioning and consistent rollback of authenticated state
remain outside automatic recovery. File size, timing, structural positions,
attachment counts and ciphertext lengths remain visible.

## Synthetic acceptance

Run the Wear unit, debug and unsigned release builds, debug lint and
scenario isolation checks in [AGENTS.md](../AGENTS.md). For migration,
build the opt-in APK pair at A5a commit
`b68c6860de8114ce506629426772b57fc06772d7` and again at A5b.

```sh
./gradlew --offline -Pwristprompt.nativeStorageAcceptance=true :wear:assembleDebug :wear:assembleDebugAndroidTest
```

Use only one fresh disposable Wear emulator. Pin ANDROID_SERIAL and check
`adb emu avd name` first. These tests deliberately corrupt their own database.
Install the A5a debug and test APKs, run prepare, then upgrade both in place
with the matching A5b debug pair using `adb install -r`. Keep the data intact.

```sh
pkg=io.github.grassified.wristprompt
runner=$pkg.test/$pkg.anthropic.NativeStorageInstrumentation
adb shell am instrument -w -e checkpoint prepare "$runner"
# Upgrade both APKs here
adb shell am instrument -w -e checkpoint migrate "$runner"
adb shell am instrument -w -e checkpoint photos "$runner"
adb shell am instrument -w -e checkpoint interrupt "$runner"
# In a second terminal on the same verified AVD only after
# "A5b interruption ready" and within 60 seconds
adb shell am force-stop io.github.grassified.wristprompt
# Wait for the interrupted runner to exit
adb shell am instrument -w -e checkpoint reopen "$runner"
adb shell am instrument -w -e checkpoint verify "$runner"
```

Require PASS at every stage except interrupt. Require process death after
readiness. Before opening SQLite, reopen must find a new PID, the one-use
marker matching the interrupted PID and a journal larger than 512 bytes.
Normal rollback removes readiness. Skipped and repeated recovery must fail.

**VERIFIED ON EMULATOR** · One disposable API 36 x86_64 Wear AVD. A5a
prepare checked Keystore properties and created two live conversations.
The migration fixture added a v1 tombstone and checked failed-operation
rollback before upgrade. Photos committed repeated IDs in two conversations.
Force-stop interrupted direct SQL changes to all three tables. A 34,312-byte
journal and matching PID evidence survived. Reopen recovered exact JPEG
and thumbnail bytes, tested tampering, missing and extra rows, quotas and
slot deletion. Verify checked the surviving conversation after restart.
Both negative recovery controls failed as expected. No fixture markers
matched the logcat check. The AVD was removed. This exercise covers process
death during a simulated transaction. Power loss, reboot, peak watch memory,
physical performance and live delivery remain unverified.

### Focused finalization

JVM regression tests mutate both caller arrays after preparation and again
in a separate case after verification. Both stages preserve the original
bytes. On a fresh disposable API 36 Wear AVD using the A5b APK pair, run
the checkpoints `prepare`, `photos` and `allocation` in order. The last
checkpoint deletes attachment rows inside a test transaction and attempts
a 32 MiB catalog write with the store's page limit. Require SQLiteFullException,
rollback and exact restored bytes in both conversations. These checks passed.
The migration and process interruption evidence above comes from the
earlier A5b run.

## Before A5c

Derive the actual ordered request history and append target from one verified
load. Bind the exact history used on the wire to the operation. Recompute
cumulative provider limits and image eligibility, check current lease, scope,
model and billing route through dispatch and commit, and arbitrate Stop and
publication once. Surface rejected or ambiguous turns without silently
skipping images, reconstructing history or automatically retrying. A local
commit cannot establish provider delivery. Activation remains separate.
