# v0.2.0 G0 | OpenRouter Chat Completions streaming

This document records the original milestone. See the current
[provider-restricted text policy](V0_2_0_OPENROUTER_TEXT.md) for the superseding
routing decision.

## Protocol reviewed on 2026-12-01

The [Chat Completions reference](https://openrouter.ai/docs/api/api-reference/chat/create-a-chat-completion)
defines the streaming option on Chat Completions. The
[streaming guide](https://openrouter.ai/docs/api_reference/streaming#the-final-usage-chunk-chat-completions)
and [OpenRouter's Chat Completions walkthrough](https://learn.openrouter.ai/courses/first-request/stream-it)
describe its SSE payloads. The [errors guide](https://openrouter.ai/docs/api_reference/errors-and-debugging#streaming-error-formats)
distinguishes HTTP failures from an error received inside an HTTP 200 stream.

| Wire shape | G0 interpretation |
| --- | --- |
| SSE comments such as `: OPENROUTER PROCESSING` | Keepalive. Data fields form one event at the next blank line. |
| `chat.completion.chunk` with `id`, `model`, one choice at index 0, optional assistant role and `delta.content` | Validate identity and append only string content. Absent or null finish reason leaves the stream open. |
| Choice with `finish_reason: "stop"` | Finish text. The choice may carry a last text delta. |
| One content-free, index-0 choice with a `usage` object, repeating `stop` and the prior `native_finish_reason` | OpenRouter's documented separate accounting frame. It may follow the stop once. |
| One content-free stop choice carrying `usage` in the same chunk | The combined form illustrated in OpenRouter's walkthrough. |
| `data: [DONE]` | Final marker. G0 still checks the rest of the body and requires a clean EOF before returning success. |
| Top-level `error: {code, message, metadata?}` in SSE, normally accompanied by choice `finish_reason: "error"` | Provider failure, including before any text. OpenRouter’s general Chat Completions error guide also describes errors inside a choice. G0 handles the same structured error there defensively. A malformed error fails closed. Remote message and metadata never leave the decoder. Pre-stream HTTP errors are signaled by the caller without parsing their body. |

G0 requires identity on success-path chunks even when illustrative snippets omit
envelope fields. The model must exactly match the caller's expected response model.
The first chunk fixes the generation ID. A reported provider must remain consistent
where supplied and is descriptive. The usage payload is bounded and discarded.
G0 accepts an unambiguous stop and marker without accounting. Missing or null usage and tool counters provide no evidence about tool activity. Positive documented server tool counters and deferred tool accounting block completion. The documented
OpenRouter accounting shape has one choice. An empty `choices` array fails
closed. A second ordinary stop, unmatched accounting repeat, extra data or error
after the marker, missing marker, truncation, content filtering, unknown finish
reason, tools, reasoning output, refusals, and other unsupported output cannot
produce a completed result.

## Framing and limits

The decoder takes arbitrary byte slices and checks UTF-8 before interpreting
complete lines. It handles LF, CRLF, lone CR, an initial BOM, and multiline
data. A blank line ending in CR dispatches immediately when the frame can also fit a following LF. At the exact frame limit, the decoder waits to distinguish CR from CRLF. SSE IDs and retry fields have no effect. A frame without its terminating
blank line cannot dispatch. After `[DONE]`, further data or an unfinished frame
fails the stream. [SSE framing standard](https://html.spec.whatwg.org/multipage/server-sent-events.html#parsing-an-event-stream)

| Scope | Limit |
| --- | --- |
| Line, excluding its ending | 32 KiB |
| Frame, including line endings | 64 KiB |
| Total response body, including comments and framing | 4 MiB |
| Dispatched SSE data events | 8,192 |
| JSON | 24 nested objects/arrays, 4,096 values, 8,192 UTF-16 units per decoded string |
| Identity fields | 256 UTF-16 units each |
| Accumulated output | 65,536 UTF-16 units |

Only the current line/frame and accumulated display text are buffered across
feeds. One bounded JSON event is inspected at a time. Duplicate member names,
malformed escapes and lone surrogates fail before interpretation. A rejected
feed tells the caller to abort the body. Earlier valid text remains ephemeral.

## Integration boundary

The session supplies bytes and reports clean EOF, transport failure, HTTP failure
or cancellation. A future transport must check HTTP status and media type before
feeding bytes and use a read deadline while waiting for EOF. The decoder checks
the supplied owning Job while processing bytes and before completion. The same
Job must cancel the actual call. The session rechecks cancellation and ownership
at terminal delivery and before commit. Upstream cancellation and billing
depend on the chosen provider.
[OpenRouter cancellation contract](https://openrouter.ai/docs/api_reference/streaming#stream-cancellation)

Only a completed result can be considered by a future OpenRouter replay codec. Display progress and incomplete results stay in memory.
G0 has no request, credentials, routing, storage, or UI integration. A later
milestone must verify F2 account-scoped exact-upstream eligibility, use the
existing session's owning Job and actual call cancellation, revalidate route and
owner before the existing commit boundary, and prove a separately versioned
OpenRouter replay codec round-trips completed exchanges. Reopened data must match
provider, billing route, owner, model, upstream policy and replay format.
