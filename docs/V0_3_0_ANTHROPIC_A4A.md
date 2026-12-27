# A4a · Native Anthropic images and whole-exchange replay

Wear protocol only. [A3b](V0_3_0_ANTHROPIC_A3B.md) still uses the original
single-turn string request. Production discovery and Send remain disabled.
No selection, persistence, continuation, activation or release gate changes.

## Request contract

[Messages](https://platform.claude.com/docs/en/api/messages/create) accepts
a string or an ordered content array. Following the
[Vision guide](https://platform.claude.com/docs/en/build-with-claude/vision),
AnthropicBlockRequest sends one user array with text blocks and image blocks.
Each image source has type base64, media_type image/jpeg and standard padded
Base64 data without a URL prefix or line breaks. Keep the reviewed order,
including interleaved text. Never sort, strip, transcode again or retry.
[A3a](V0_3_0_ANTHROPIC_A3A.md) headers, version and terminal rules apply.

Local Wear limits apply before resolving attachments.

- 1–64 blocks, 1–4,096 output tokens. Each text block must be nonblank,
  valid Unicode and at most 16,384 UTF-16 units. Total user text ≤64 KiB UTF-8.
- Up to six distinct live UUIDs. Use AndroidImages.normalize output only.
  ImageLimits caps JPEGs at 1,280 px per edge and 768 KiB, thumbnails at
  160 px and 24 KiB. Require the archive's independently resolved scope,
  ID, revision, dimensions, byte counts and both SHA-256 digests to agree.
  AndroidImages.validate checks both JPEGs on snapshot copies.
- Escaped JSON with empty data fields ≤128 KiB. Add 4 × ceil(bytes / 3)
  per JPEG. Reject the entire request above 4 MiB including JSON. This
  conservative local ceiling excludes four maximum-size images. Verify
  the final UTF-8 length. Only the ephemeral request contains image data.

## Replay v1

One record holds one complete exchange. Only the matching block request's
clean end_turn result can encode. An in-memory identity binds completion
without retaining the HTTP body in the result. Legacy string history,
partial output and display projections cannot supply completion. Assistant
text stays in 1–64 ordered nonblank blocks totaling ≤65,536 UTF-16 units.
Reject unsupported blocks or limits intact, even after a successful stream.

The 512 KiB record starts with 64 lowercase SHA-256 hex characters over
the remaining payload, separated by LF. Payload is canonical UTF-8 JSON
with defaults included. It binds version 1, anthropic, ANTHROPIC_API_KEY,
billing policy 1, API 2026-10-21, credential owner UUID, positive generation,
workspace, exact model, conversation UUID, maxTokens and end_turn. User
blocks store text or LibraryImage metadata. Assistant strings preserve
boundaries. Decode under an independently supplied scope, check bounded
JSON and canonical bytes against current constants and revalidate every
attachment. Unknown, duplicate, absent or altered fields fail closed.
The checksum detects corruption. It provides no authentication.

## Consumer contract for A4b and A5

A clean stream establishes display success only. A4b must keep the original
prepared request and its terminal result together and recheck operation,
route, target and lease before accepting the answer. Only the stream parser
issues a verified completion. Pass the original pair to the codec. A rebuilt
request, even byte-identical, cannot authorize replay. Preserve the full
answer for display if a valid stream exceeds 64 blocks, contains a blank
block or exceeds 512 KiB after escaping and framing. Explain that the turn
cannot be saved or continued and offer New Chat. Do not retry the request.

A5 must treat failed encoding or attachment checks as exclusion of the
**whole pair**. Do not commit a user row, partial answer, replay entry or
attachment references. Release any provisional copies safely. Never split,
flatten, trim, reconstruct from the transcript or silently skip the rejected
turn in a continuation. Require verified canonical bytes and independently
validated archive ownership at commit and restore. A failed decode blocks
continuation with that history.

## Remaining work

- Before storage, authenticate the record and its conversation position,
  protect sensitive text and metadata, reserve private archive copies before
  committing references, and atomically bind completion to current ownership.
  Keep display data separate. Define schema upgrades, quotas, crash recovery,
  orphan collection, deletion and corruption tests. Library removal must
  leave committed copies intact. Never resolve from the current selection.
- A4b needs authoritative image-input evidence for the exact discovered
  model and API version. Unknown or stale evidence blocks image Send.
  Names, prefixes and discovery alone confer no eligibility. Require explicit
  billing and image review, an independent Send action, current target,
  workspace and lease checks through dispatch and commit, and working Stop.
  Recheck cumulative limits across all turns before any later continuation.
- JVM fixtures use synthetic JPEGs, ImageIO and intercepted HTTP. Android
  bitmap decoding, watch memory pressure, physical behavior and live provider
  compatibility remain unverified. Activation requires separate approval.
