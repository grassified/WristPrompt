# v0.2.0 OpenRouter text chat

The model picker shows OpenRouter's display names and selection state. A second
screen chooses one upstream provider for that model. Choices are in memory
and follow the current credential generation and route revision. Reopening a
saved chat can require choosing its original model and provider again.

## Request contract

The watch sends one HTTPS POST to `openrouter.ai/api/v1/chat/completions` with
the dedicated ordinary OpenRouter key. The request has one explicit concrete
model, approved text messages, streaming, a compatible `max_tokens` up to 1024,
and this provider object.

```json
{
  "only": ["selected-base-provider-slug"],
  "allow_fallbacks": false,
  "require_parameters": true,
  "data_collection": "deny"
}
```

Base slugs cover eligible variants and regions. Existing eligible tier endpoints
can be within that scope. The selected deployment, quantization, service tier
and region can vary. Account-wide restrictions and guardrails further narrow the
provider pool. A conflicting restriction can yield a no-route response.
[Provider routing](https://openrouter.ai/docs/guides/routing/provider-selection)
· [Guardrails](https://openrouter.ai/docs/guides/features/guardrails)
· [Service tiers](https://openrouter.ai/docs/guides/features/service-tiers)

Private endpoints can share a registered provider slug. The documented exception
that retains private endpoints when combining `order` with disabled fallbacks
is avoided by using the `only` filter. Private endpoints within the selected
scope can still be eligible for accounts that have them. BYOK can prefer
workspace provider keys, bill the upstream directly, or use shared capacity
according to workspace settings. The supported acceptance configuration uses
a standard workspace with shared capacity and excludes BYOK and private
deployments. [Private endpoints](https://openrouter.ai/docs/guides/routing/private-endpoints)
· [BYOK](https://openrouter.ai/docs/guides/overview/auth/byok)

OpenRouter's documented privacy filter is separate from ZDR, OpenRouter
handling and account observability. A response provider and billing field are
post-dispatch observations. The adapter rejects unsupported identity, model,
billing or tool activity when reported. A missing usage field provides no
evidence about activity. [Provider routing](https://openrouter.ai/docs/guides/routing/provider-selection)
· [OpenAPI](https://openrouter.ai/openapi.json)

The app submits no model fallback list, preset, alias or tool. It requests text
output, with local photos allowed under the image capability below. The app sends disable-only entries where the Chat
Completions schema defines an `enabled` flag. API presets require an explicit
reference. Workspace defaults can be locked against overrides. Alignment,
moderation, Jev Router, Switchyard Router and web fetch have no disable-only
form in the published schema. Live acceptance must establish a workspace
without these defaults, locked overrides or conditional processing before
enabling Send.
[Plugins](https://openrouter.ai/docs/guides/features/plugins/overview)
· [Presets](https://openrouter.ai/blog/tutorials/presets/)
· [Latest model aliases](https://openrouter.ai/docs/guides/features/latest-resolution)

## Discovery and replay

The authenticated registry and per-model metadata calls are bounded and use
the dedicated credential. Public candidate selection uses registry slugs and
exact unique provider names shared by the descriptive records. Endpoint tags
are display metadata. Candidate compatibility uses reported text modalities,
parameter support and limits. Request-time routing enforces account eligibility.
Errors return to the picker. The model-level `/models/user` endpoint is not a
prerequisite and ordinary-key access remains unverified.
[Registry](https://openrouter.ai/docs/api/api-reference/providers/list-all-providers)
· [Endpoint metadata](https://openrouter.ai/docs/api/api-reference/endpoints/list-all-endpoints-for-a-model)
· [User models](https://openrouter.ai/docs/api/api-reference/models/list-models-filtered-by-user-provider-preferences-privacy-settings-and-guardrails)

The session Job owns the one HTTP call and cancels it on Stop. A one-shot
request body and disabled retries, redirects and authentication follow-ups
prevent automatic inference duplicates. The adapter requires a validated stop,
terminal marker and clean EOF. Failure, cancellation and incomplete content
stay in the live display. SQLite v2 stores an independently versioned OpenRouter
replay envelope and the completed transcript in one commit. Continuation checks
the row's owner, billing route, exact model, upstream, policy and replay version
and the current credential generation and selection. On restart the app opens
saved text idle. Explicitly reopen the compatible chat to continue.
[Chat Completions](https://openrouter.ai/docs/api/api-reference/chat/create-a-chat-completion)
· [Streaming](https://openrouter.ai/docs/api_reference/streaming)

## Experimental activation

Distributable Send stays closed until separately authorized live acceptance
and policy approval. In an enabled acceptance build, the watch opens a policy
review from the composer. **Enable for this session** records consent and
returns to the draft. Only a subsequent explicit Send can submit the request.
Cancel leaves the draft intact and records no consent.

| Boundary | What the watch can establish |
| --- | --- |
| Request restrictions | The watch submits the exact concrete model, one selected base provider, no fallbacks, required parameter support, the data-collection filter and the documented plugin overrides above. |
| User-managed workspace | The user needs a dedicated standard workspace and ordinary capped key, shared-credit billing, no BYOK or private endpoints, and no locked or processing/routing defaults. The user checks logging and retention settings. Ordinary-key metadata and filtered model discovery cannot establish those conditions. Keep the workspace settings in force while using the experiment. |
| Post-dispatch evidence | Existing validation checks the returned model and checks provider, BYOK and tool activity when reported. Response fields and the OpenRouter Activity record can help check an attempt after it was sent. Missing fields cannot establish routing, billing or privacy. The data-collection filter gives no zero-retention guarantee. |

Consent lives in process memory and matches the credential generation, active
route revision and activation policy version. Key replacement or removal, a
route change, a policy revision or a process restart requires a fresh opt-in.
A confirmation opened for an old selection cannot grant consent to a newly
selected target. The activation policy version is independent of saved replay
compatibility.

## H1 image request and replay foundation

Chat Completions accepts an ordered user content array with a text part followed
by `image_url` parts. H1 builds JPEG data URLs with `detail: "low"` from validated
local copies. It retains the existing provider filter and applies the same text
budget, with an image token reserve. The cumulative image limit is six across
prior completed turns and the current turn, at up to 768 KiB per JPEG. The final
encoded request is bounded separately from the text envelope.

The initial documented pair is `openai/gpt-4.1` on the `openai` upstream, with
text and image input and text output required in current catalog metadata.
The Chat Completions endpoint listing has no per-provider modality contract.
Image prices and model-family names do not establish compatibility.
[OpenRouter OpenAPI](https://openrouter.ai/openapi.json)
· [GPT-4.1 providers](https://openrouter.ai/openai/gpt-4.1/providers)
· [OpenAI Chat Completions vision](https://developers.openai.com/api/docs/guides/images-vision?api-mode=chat)

Text-only replay retains its v1 envelope. The v2 envelope contains ordered local
IDs matched to the completed transcript and uses the same SQLite format key.
The private archive validates image integrity during materialization, and the
session rechecks the conversation revision before dispatch. H2 uses the native
photo picker and composer for ordered text and photos. Text-only follow-ups to
image chats still materialize the saved images. Preflight failures retain the
draft and its selected photos.

### H2 acceptance requirements

An abandoned first send can leave a private archive reservation before the
first conversation row is committed. These reservations count toward the shared
archive limits. H2 must verify repeated first-send cancellation, failure and
restart under capacity pressure, including eventual safe reclamation. Reclaim
only with positive ownership and lifecycle evidence that excludes live replay
and in-flight commits. A first image send records a SQLite reservation and
places a matching marker in its private archive. Successful completion consumes
the reservation in the same transaction that saves replay. Stop, failure and
startup recovery revoke and reclaim proven abandoned reservations. Archive
files without matching evidence are preserved, including older reservations
with no conversation row. Copies from attempts on existing chats remain subject
to that chat's explicit deletion.

Image replay v2 is forward-only. A reader that only understands v1 can load the
display transcript but cannot continue or delete a v2 conversation through the
app. Rolling back does not convert v2 rows or release their archive space.
Keep the database and private archive together during rollback. Restore a
v2-capable build to continue or delete those conversations. Text-only rows use
the existing v1 envelope and retain their rollback behavior.

## Disposable emulator fixture

Use a verified disposable round Wear AVD. Install the debug APK and start
`io.github.grassified.wristprompt/.openrouter.DebugOpenRouterTextActivity`. This
activity keeps a separate synthetic SQLite history and answers requests in
process. Use `--es fixture slow` on a fresh process to exercise Stop, or
`--es fixture error` to exercise the no-route error. After selecting the fixture
model and provider, deliver `-f 0x20000000 --ez draft-fixture true` to the same
activity to seed a fixed draft when the emulator keyboard is unavailable.
Open Ask, choose Review and read the activation policy. Cancel to check the
draft remains, then review again and choose Enable for this session. Verify
that the draft remains open until a separate tap on Send.
Restart the app without clearing its data to check history and explicit reopen.

The disposable 480×480 round Wear run used the fixed draft input. It
exercised the native picker and provider screen, first-send disclosure,
streaming, Stop, no-route errors, process restart, explicit reopen and
successful continuation. The SQLite v2 fixture held two completed exchanges
and excluded the cancelled and failed attempts. Virtual rotary input moved the
transcript at 1.5× text size.

For the image fixture, start the same activity with `--es fixture images`.
Choose Alder Image Fixture and Fixture Vision, seed text, and add photos with
the normal picker. The `images-slow` and `images-error` modes exercise Stop
and transport failure. Start again with `--ez omit-library true` to verify that
thumbnails and replay use the private archive. Seed the follow-up with
`--ez draft-fixture true --ez continuation true`. The fixture emits a distinct
reply when it receives image history with a follow-up. Run the storage
instrumentation with `-e checkpoint openrouter-archive` for recovery under
archive capacity and stale ownership.

## Live acceptance before enabling OpenRouter Send

1. Use a dedicated standard OpenRouter workspace and ordinary inference key
   with a low spending limit. Verify shared OpenRouter billing, no upstream
   keys or private deployments, and no locked plugin or indirect routing
   defaults in the workspace. Keep the key and raw Activity details private.
2. Test authenticated GETs of the provider registry and selected model's
   endpoint metadata. Record ordinary-key access status. Check whether
   `/models/user` is available to the ordinary key independently. Treat its
   result as model-level filtering. Confirm a 401 or 403 gives an explicit
   error and leaves the authenticated operation closed.
3. Select a concrete text model and one base provider slug from the registry.
   Confirm account restrictions that exclude the provider produce a no-route
   result without a second attempt. Inspect the selected model and provider
   on the watch before sending.
4. In an explicitly authorized acceptance build, send one benign short prompt.
   Confirm streaming and record the requested model, observed provider and
   model, provider attempts shown by Activity, and billing basis. Check usage
   for unsupported tool activity and verify the expected credit charge. Treat
   response identity as post-dispatch evidence.
5. Stop a separate benign stream. Confirm the watch stops reading, leaves any
   partial reply outside saved replay, and report any observed cost.
6. Restart the app. Reopen the completed conversation, select its original
   model and provider, continue explicitly, and verify context. Change model
   or provider and verify the old transcript opens read-only.
7. On the physical Wear device, repeat the ordinary-key setup and restart,
   model/provider selection, text, Stop, continuation, enlarged text and
   rotary checks. Verify the existing OpenAI route on the exact build.
