# Native Anthropic Messages · A0

Offline Wear protocol only. No registered route, network client, key, catalog,
storage or Send. OpenRouter models with an `anthropic/` prefix remain OpenRouter
models. No release gate changes.

## Contract

- [API overview](https://platform.claude.com/docs/en/api/overview) and
  [Messages](https://platform.claude.com/docs/en/api/messages/create).
  Prepare JSON for POST `/v1/messages`, targeting `anthropic-version: 2023-06-01`.
  Pass an explicit native model ID, output budget, optional top-level system
  text and alternating user/assistant history followed by the current user.
  Model syntax does not establish availability, pricing or capability.
- Local limits are 32 prior pairs, 16,384 UTF-16 units per string, 64 KiB
  aggregate UTF-8 text, 128 KiB encoded request and 1–4,096 output tokens.
  Reject invalid or oversized input intact. Never trim or silently omit a turn.
- [Streaming](https://platform.claude.com/docs/en/build-with-claude/streaming).
  Only byte framing and strict JSON validation are shared with OpenRouter.
  Lines/frames/stream are capped at 32 KiB/64 KiB/4 MiB, with 8,192 events,
  24 nesting levels, 4,096 values and 8,192 UTF-16 units per JSON string.
  Require matching event and type, exact returned model, ordered text blocks,
  one end_turn reason, message_stop and clean EOF. Concatenate text in wire
  order for display up to 65,536 UTF-16 units. Unknown events, unsupported
  content, refusal, truncation and other stop reasons cannot commit.
  Aliases resolving to different IDs fail closed.
- [Errors](https://platform.claude.com/docs/en/api/errors). Check the dedicated
  key for 401, billing for 402, workspace permissions for 403 and rate or
  spend limits for 429. Handle native error events even after HTTP success.
  Check connectivity on interruption. Never retry, resume or switch routes
  automatically. Stop reading on rejected feed and finish once under the
  original Job. A future caller must also cancel the underlying HTTP call.

## Before integration

A1 needs an explicit native billing route and a separately reviewed credential
lifecycle. Use a dedicated encrypted no-backup record and Keystore alias,
independent owner scope and generation-bound lease, provider-tagged handoff
with downgrade rejection, and isolated rotation/removal. Revalidate selection,
generation and owner before dispatch and commit. Never probe another vault,
reuse OAuth, infer a key from a model slug or copy secrets into logs.

Define a versioned native replay codec before persistence. Bind complete
exchanges to provider, billing route, owner, exact model and compatible policy.
Preserve ordered native blocks separately from the display transcript.
A0's flattened output is insufficient to reconstruct block boundaries.
Exclude partial, cancelled, failed and unsupported exchanges. Reject incompatible
history before request preparation, including images, Responses items and
OpenRouter messages. Future thinking requires preserving the original signed
blocks and any required redacted blocks in scope. Never synthesize signatures.
Validate explicit catalog selection, cancellation races, replay isolation and
owner-authorized live behavior separately before enabling Send.
