# A3b · Native Anthropic session integration

**Production discovery and Send remain disabled.** The application receives
no native route from the compile-time factory. The route selector omits it
and the repository rejects both selection and restoration without that
capability. An unreadable selection blocks dispatch. There is no runtime
override or fallback. The [A2 catalog](V0_3_0_ANTHROPIC_A2.md) and
[A3a transport](V0_3_0_ANTHROPIC_A3A.md) retain their independent gates.
OpenRouter gates, OpenAI billing, version metadata and v0.2.1 release
requirements are unchanged.

## Ownership and consent

- ActiveRouteRepository owns the explicit ANTHROPIC_API_KEY selection and
  revision. CredentialRouter projects it as unavailable to OpenAI credential
  acquisition. Only the [A1 vault](V0_3_0_ANTHROPIC_A1.md) supplies the lease.
- The picker captures the route revision at discovery. Tap a discovered
  row to commit the selection. A restored preference alone cannot arm Send.
  The handoff retains the exact row, explicit workspace, owner, generation
  and epoch. Leaving drops the picker lease. Refresh, selection edits and
  workspace changes retire the old target. A route change or retired lease
  invalidates it even if the same provider or key returns.
- InferenceViewModel owns consent for one target and billing policy in memory.
  Review identifies the model and workspace and warns about direct API costs.
  Agree returns to the draft. Only a separate Send starts a request. New Chat
  clears the turn and retains consent for the same target. A new ViewModel,
  changed target or incompatible disclosure requires fresh consent.
- InferenceSession registers the operation under the existing generation
  mutex. The operation epoch, target, route revision, consent and lease guard
  dispatch, including the OkHttp interceptor. Preview publication on Main
  checks the current epoch under the vault lock without reading storage per
  delta. Terminal acceptance rereads the vault and serializes the UI commit
  with route and credential changes. Neither lock spans HTTP.
- Stop cancels the owning job and the actual OkHttp call, including a read
  blocked after message_stop. Normal route changes require idle or Stop.
  Superseded callbacks cannot publish to another turn. Stop cannot guarantee
  reversal of upstream processing or charges.

## Single-turn boundary

Use the existing text composer and transcript. The request contains just the
reviewed user text, with a fixed local budget of 1,024 output tokens. No prior
turns, system insertion, attachments, thinking controls, image generation,
automatic retry or continuation. Each terminal turn requires New Chat.
Only a verified completion retains ordered native blocks in memory alongside
the display transcript. Failed and stopped turns exclude the user message,
keep bounded available text for display only and show local guidance.
Retiring the target clears the turn. No conversation writer, replay conversion,
database migration or process restoration is involved.

## Closed validation

Run the Wear unit suite, debug and unsigned release builds, lint and
`python3 tools/check_scenario_isolation.py`. AnthropicSessionTest uses
synthetic credentials, fail-on-access foreign vaults and conversation storage,
and intercepted HTTP. It exercises consent, duplicate actions, blocked EOF,
late Stop, ownership changes and vault failure at consumer acceptance.

On a verified disposable Wear AVD with the debug APK installed, launch
`io.github.grassified.wristprompt/.anthropic.DebugAnthropicSessionActivity`.
Refresh models, tap the only model and go back. Deliver a fixed draft with
the following command.

```sh
adb -s "$WEAR_SERIAL" shell am start -f 0x20000000 \
  -n io.github.grassified.wristprompt/.anthropic.DebugAnthropicSessionActivity \
  --ez draft-fixture true
```

Tap Ask, Review and Agree for this session. Verify Send and the retained
draft, then tap Send. Verify the synthetic answer and New Chat. The fixture
uses memory-only stores and both HTTP paths terminate before DNS.
This scenario does not verify keyboard entry, real transport, billing,
matched-device delivery, accessibility or physical behavior.

## Before A4

Specify a versioned native codec and ownership policy for whole completed
exchanges. Require exact provider, billing, owner, workspace, model and policy
compatibility before persistence or replay. Preserve original ordered blocks
and reject incompatible, incomplete and unsupported content intact. Never
reconstruct native history from display text or other providers' payloads.
Define storage, recovery, deletion and corruption tests before changing the
schema. Live checks, activation and release acceptance remain separate gates.
