# A3a · Native Anthropic text transport

Wear only. Both production factories return null. No route registration,
composer, shared session, storage, live inference or release gate changes.
The synthetic factories terminate requests in application interceptors before DNS.

## Wire contract

- The [migration guide](https://platform.claude.com/docs/en/api/migration-2026-10-21)
  supersedes the [A0](V0_3_0_ANTHROPIC_A0.md) version pin. Both
  [Messages](https://platform.claude.com/docs/en/api/messages/create) and
  [Models](https://platform.claude.com/docs/en/api/models/list) use
  `anthropic-version: 2026-10-21`. No Models pagination or text SSE rename
  is listed. Admin key scope changes do not apply to the opaque A1 vault.
  Removed sampling fields, assistant documents and user citations are absent
  by construction. Keep A0 text and output bounds, optional top-level system,
  alternating string messages, explicit max_tokens and stream=true.
- POST only to https://api.anthropic.com/v1/messages. Use the
  [A2](V0_3_0_ANTHROPIC_A2.md) Bearer and explicit workspace policy.
  A parsed catalog row binds exact model ID, workspace and vault epoch.
  Check the [A1](V0_3_0_ANTHROPIC_A1.md) owner, generation and key at
  dispatch and arbitrate terminal acceptance under the vault lock.
  Discovery proves neither capability nor consent.
- One-shot JSON body, one network exchange, no redirects, retry, fallback,
  resumption or beta headers. Connect and write timeouts are 10 seconds,
  read timeout 25 seconds and total timeout 90 seconds. Require HTTP 200,
  exactly one matching workspace header, identity encoding and UTF-8 SSE
  before processing any body bytes.
- [Streaming](https://platform.claude.com/docs/en/build-with-claude/streaming)
  uses matching named events and JSON types. Apply A0 framing and JSON limits.
  Accept ping and additive metadata. Require exact assistant model, ordered
  indexed text blocks, one end_turn across message deltas, message_stop and
  clean EOF. Reject model changes, nonempty citations, incomplete blocks,
  unsupported events or blocks, refusal, truncation and trailing data events.
  Completed carries native text blocks in order and their concatenation.
  Incomplete has no replay blocks. On read failure, retain bounded decoded text
  for display only, even after message_stop. Supersession and retirement discard
  partial text. Never rebuild boundaries from display text.

## Operation ownership and errors

Use one transport instance per foreground session. Stop cancels the calling
Job and propagates coroutine cancellation. Supersession and lease retirement
cancel the operation and return CANCELLED to a still-active caller. Cancellation
interrupts the actual OkHttp call while the reader is blocked. It cannot undo
server usage. Preview callbacks receive incremental strings on the IO reader
and must return promptly. Discard previews when their operation expires.

HTTP and stream failures expose local categories only. Check storage on vault
failure, the dedicated key on 401, billing on 402, workspace permissions on
403 and limits on 429. Wait on overload. Check connectivity on interruption.
Refresh discovery on model mismatch. Never surface provider messages, raw
exceptions or payloads. No failure authorizes another send.

## Before A3b

Require explicit billing consent and a current picker selection. Bind UI
events, Stop, previews and completion to the original operation. Revalidate
route, model, workspace and lease at the consumer's commit boundary. Define
versioned native replay with owner, billing, workspace, model and policy
isolation before persistence. Preserve whole completed exchanges and reject
incompatible history intact. A0 string history cannot replay multiple native
blocks losslessly. Keep unsupported capabilities disabled.

Synthetic JVM tests cover header and body construction, fragmented reads,
errors, blocked EOF cancellation and supersession during credential checks.
They do not establish TLS, provider behavior, paired delivery or physical
acceptance. Live verification and activation need separate authorization.
