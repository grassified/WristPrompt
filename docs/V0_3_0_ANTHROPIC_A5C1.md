# A5c.1 · Native multi-turn Messages protocol

Wear protocol only. [A4b](V0_3_0_ANTHROPIC_A4B.md) still prepares one
foreground turn. Production discovery and Send remain disabled. No inference
path calls the archive. Version metadata, other providers and v0.2.1 gates
are unchanged.

## Provenance

[Create a Message](https://platform.claude.com/docs/en/api/messages/create)
accepts prior turns in the messages array. Adjacent turns with the same role
can be combined. Emit one user array and one assistant array per completed
exchange, then the new user array. Keep every text block, including whitespace
and boundaries. Use [Vision](https://platform.claude.com/docs/en/build-with-claude/vision)
image sources with raw padded Base64 JPEG data in original user block order.
Keep the existing API version, streaming headers and terminal rules.

1. Load once under the expected ReplayScope. Within the store transaction,
   NativeConversation.Directory opens the authenticated catalog and freezes
   the ordered commitments. Verify each exchange digest, slot, position,
   canonical replay, total bytes and every [A5b attachment](V0_3_0_ANTHROPIC_A5B.md).
   Only a complete load issues a NativeConversation. Attachment access returns
   copies. An old copy of a consistently rolled-back archive remains outside
   the [A5a threat model](V0_3_0_ANTHROPIC_A5A.md).
2. AnthropicTurn.prepareContinuation requires the snapshot and independent
   expected scope. Check owner, generation, workspace, conversation, exact
   model, native billing route and lease epoch. Pin the discovered model row.
   Any historical or new JPEG requires current image evidence, even for a
   text follow-up. Resolve history by exchange and actual user block index.
   Only new selections use the library. Repeated IDs in different exchanges
   can have different revisions and bytes.
3. The same snapshot supplies the wire prefix and append target. A unique
   request identity binds the SHA-256 of the final UTF-8 body and the target.
   Only the original request and its stream-issued clean end_turn result
   can pass the [A4a codec](V0_3_0_ANTHROPIC_A4A.md). Recheck body digest
   and image evidence. Rebuilding identical bytes cannot transfer completion.
4. Replay retains only the new pair, its private files and in-memory proof.
   Before append, check image evidence and compare the live slot, scope,
   revision, ordered exchange hashes, sealed byte total and ordered attachment
   commitments. A rename, deletion or competing append invalidates the target.
   Never rebase a completion. Codec v1 and SQLite schema v2 stay unchanged.
   Local provenance cannot establish provider receipt.

## Limits and failure behavior

Check before loading new files, copying historical JPEGs for encoding or
materializing Base64. The authenticated archive load itself validates all
stored bytes. Count each occurrence, including repeated IDs across turns.

| Local check | Limit |
| --- | --- |
| User input | 1–64 blocks per turn, distinct IDs within a turn, 16,384 UTF-16 units per text block, 64 KiB UTF-8 user text across the request |
| Archived answer | 1–64 nonblank text blocks, 65,536 UTF-16 units per exchange |
| Images | Six across the request, 768 KiB normalized JPEG and 24 KiB thumbnail per occurrence |
| Request size | 128 KiB escaped JSON including all roles and assistant blocks with empty image data, 4 MiB including 4 × ceil(JPEG bytes / 3) per occurrence |
| New output | 1,024 tokens. Historical token settings remain local to each record |
| Storage | 512 KiB canonical exchange, 16 exchanges and 2 MiB sealed exchange data per conversation, 12 stored photos and 4 MiB sealed photo data per conversation |

Verify final UTF-8 length. Check remaining conversation and archive capacity
using exact new sealed photo lengths and the smallest possible completed
record for this input. Both archive payload budgets remain 8 MiB with
48 photos total. Storage capacity grants no wire exception. Existing larger
histories remain readable. Reject an oversized continuation intact.
The final answer size, catalog growth, competing writes and SQLite allocation
still require the existing append checks. Preflight reserves no space.

Check cancellation through preparation and between exchanges and images.
Platform decoding and individual encoding calls can delay cancellation.
Propagate cancellation and redact other preparation failures. No trimming,
omission, model change, fallback or automatic retry.

## Verification and A5c.2 prerequisites

Run the Wear checks in [AGENTS.md](../AGENTS.md). NativeMultiTurnTest uses
synthetic keys, generated images, authenticated in-memory rows and OkHttp
interceptors before DNS. The storage instrumentation fixture now rejects
image seven and exchange seventeen at preflight. The 12-photo storage bound
is tested independently. Compilation gives no device or live-route evidence.

Before persistent inference integration, bind the active operation to the
reviewed conversation, route, model, lease, image approval and original
request. Recheck them at dispatch and commit. Coordinate Stop and publication
through one decision. Reconcile ambiguous outcomes by verified reload without
automatic replay or retry. Preserve display-only answers when storage fails
and block continuation over missing exchanges. History UI, continuation
controls, physical acceptance and activation remain separate.
