# A4b · Native Anthropic image input on Wear

Production discovery and Send remain compiled off. This extends the
[A3b session](V0_3_0_ANTHROPIC_A3B.md) with [A4a blocks and replay checks](V0_3_0_ANTHROPIC_A4A.md).
No change to other providers, database, version metadata or v0.2.1 gates.

## Evidence and review

[Models](https://platform.claude.com/docs/en/api/models/list) exposes
`capabilities.image_input.supported`. Accept only literal JSON true on
the exact row returned for [API version](https://platform.claude.com/docs/en/api/versioning)
2026-10-21. Missing, false or ill-typed capability fields leave the row
usable for text. Malformed envelopes and ambiguous JSON still fail A2.
Bind the row to the verified workspace, credential owner, generation,
lease epoch and latest discovery. Refresh retires previous evidence.
The picker displays discovered names and selection state only.

Choose photos from the existing library. Review shows the ordered
thumbnails, model ID, workspace and direct billing warning. Approval
returns to the composer. Only Send starts preparation. A draft edit or
photo change requires fresh photo review. Changed or missing files block
the whole request. Remove them explicitly or select again. Text is required.
A matching billing agreement alone never authorizes a new set of photos.

## One foreground turn

- Both text and image turns use a single [Messages](https://platform.claude.com/docs/en/api/messages/create)
  user array. Following [Vision](https://platform.claude.com/docs/en/build-with-claude/vision),
  send the normalized JPEGs in selection order as raw padded Base64,
  followed by the question. No URL, recompression, history or automatic retry.
- InferenceSession owns preparation under the generation mutex. Preflight
  includes JSON escaping and Base64 expansion before loading files. Enforce
  six images, 4 MiB total request and 1,024 output tokens. Off Main, match
  the selected IDs and revisions with the live records, verify sizes,
  dimensions and both digests, then decode the JPEGs and thumbnails with
  AndroidImages. The library supplies fresh arrays. A4a works on copies.
- Recheck the selection, approval, route revision, discovery and lease
  through dispatch. Stop cancels the job and interrupts preparation or the
  OkHttp call. A platform decode may finish before cancellation takes effect.
  Stop cannot reverse server processing or charges. A preflight failure
  preserves the draft. At HTTP handoff, verify the pinned records and
  both file digests under the library lock. Stop and handoff compete for
  one decision. Release the lock before network IO. If blocked, retain
  the draft and selection and require fresh photo approval. After handoff,
  the turn owns its snapshot even if sync changes the source. A missing
  reply cannot prove non-delivery. Exclude the whole interrupted turn
  and never retry automatically.
- Encode only the original request and its verified completion. Check
  canonical decoding against the private files. Revalidate ownership at
  the UI commit. Keep at most one whole candidate in memory. An encoding
  or validation failure after clean completion keeps the full answer
  visible with display-only guidance and New Chat. No partial pair,
  archive, conversation writer, continuation or process restoration.
  New Chat, target retirement and ViewModel teardown release the candidate.

## Synthetic verification

With JDK 17 and the project SDK, run the following.

```sh
./gradlew --offline :wear:testDebugUnitTest :wear:assembleDebug :wear:assembleRelease :wear:lintDebug
python3 tools/check_scenario_isolation.py
python3 -m unittest discover -s tools -p 'test_*.py'
python3 tools/check_markdown_links.py
git diff --check
```

For a disposable Wear AVD only, install the debug APK and launch
`io.github.grassified.wristprompt/.anthropic.DebugAnthropicSessionActivity`.
Refresh, select Cedar Fixture, return and deliver the fixed draft using
the [A3b command](V0_3_0_ANTHROPIC_A3B.md). Tap Ask, Photos, Select
photo 1 and Use selection. Check the thumbnail. Tap Review, inspect
billing and the photo, approve, then tap Send and Latest. Both HTTP
paths terminate in application interceptors before DNS. The isolated
cache library contains only a generated fixture. No user library is read.

**VERIFIED ON EMULATOR** · One API 36 x86_64 Wear large round AVD,
454 × 454. The debug fixture normalized a solid-color 1,280 × 960
bitmap. Off-main Android validation succeeded. Approval exposed Send.
The interceptor checked the JPEG Base64 against the library and returned
“Cedar verified JPEG.” The transcript offered New Chat. The disposable
AVD was removed. This run preceded final wording and guard refinements.

| adb dumpsys meminfo sample | Total PSS (KiB) |
| --- | ---: |
| Draft before picker | 86,846 |
| After approval | 90,124 |
| Three samples after Send | 88,264 / 88,756 / 87,860 |

These are process snapshots. The compressible fixture and intercepted
response do not establish peak allocation, six-photo device headroom,
sustained performance, battery cost, physical accessibility, pairing
or live API behavior. JVM tests cover limits, races, exact wire data
and replay rejection separately.

## Before A5

Define authenticated, encrypted whole records bound to provider, billing
policy, owner, generation, workspace, model, API version, conversation
and position. Reserve immutable private attachments before atomic commit.
Require independently verified ownership and canonical replay at commit
and restore. Preserve committed copies across library deletion. Specify
quotas, migrations, crash recovery, orphan collection, deletion and
corruption tests. Block incompatible history intact and recompute all
cumulative limits before any continuation. Never rebuild a missing
exchange from display text. Activation and live acceptance remain separate.
