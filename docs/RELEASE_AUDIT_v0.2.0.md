# v0.2.0 release candidate audit

Publication gate: BLOCKED

Implementation baseline `0380d8a73c903f341aa72bedadbdde38d022ecd8`.
Both apps use package `io.github.grassified.wristprompt`, versionName
`0.2.0` and versionCode `4`. Release tags v0.1.0 through v0.1.2 use codes
1 through 3. Candidate preparation has owner authorization. Publication and
OpenRouter activation each require separate approval.

## Completed implementation and retained evidence

- Provider-aware storage and legacy OpenAI migration, isolated OpenRouter key
  setup, and explicit route selection are merged. Model catalog and endpoint
  inspection are read-only. Wear implements provider-restricted streaming
  text and photo-input chat, Stop, and completed-only replay using a private
  image archive. The production factory sets `inferenceAccepted = false`.
  See [provider architecture](V0_2_0_PROVIDER_ARCHITECTURE.md) and
  [OpenRouter route and activation policy](V0_2_0_OPENROUTER_TEXT.md).
- **VERIFIED AUTOMATICALLY** on the implementation baseline. Exact-main CI
  passed. I4a also inspected the unsigned Wear release DEX and confirmed the
  factory passes false to the inference acceptance gate. Retained OpenRouter
  synthetic evidence covers text selection, streaming, Stop, failure,
  restart and explicit continuation, plus completed-only replay. I4a reused
  I2 synthetic image-archive evidence from `75b9695c0cd48a9925e651a95b492871aa23e757`.
  [Baseline CI](https://github.com/grassified/WristPrompt/actions/runs/50006838795) ·
  [Image integration](https://github.com/grassified/WristPrompt/pull/55)
- **VERIFIED ON EMULATOR**, I4a retained report
  `evidence/I4a/emulator-upgrade-acceptance.md` (owner workspace, 2026-12-17).
  Disposable phone API 35 and round Wear API 36 x86_64 upgraded in place
  from tagged v0.1.2 (`32a1221c6261ce49734231d38d9e3d5a74f7dbcb`)
  to the implementation baseline under one ephemeral certificate. Both builds
  used versionCode 3. App UID and first-install time were preserved. The Wear
  database migrated from schema v1 to v2 with legacy transcript and replay
  bytes intact. Both OpenAI credentials decrypted after restart. Model choices,
  registration, presets, and private image files survived. Explicit OpenRouter
  switching blocked OpenAI credential fallback, and Send stayed gated after
  restart. No upgrade defects were confirmed. This evidence covers the pinned
  development baseline and disposable signer.

## Outstanding acceptance and approvals

| Gate | Status |
| --- | --- |
| Owner physical acceptance | **DEFERRED BY OWNER**. The exact candidate has no physical pass. Galaxy Watch 7 ARM64 runtime, accessibility, rotary, clipboard and sustained use remain pending where applicable. |
| Production-signed in-place upgrade | **OUTSTANDING**. Requires exact candidate APKs with the permanent signing identity and a retained production v0.1.2 install. |
| Live OpenRouter acceptance | **OUTSTANDING**. Authenticated metadata, routing and billing, text/image streaming, Stop and continuation require separately authorized live evidence. |
| Paired Data Layer connectivity | **OUTSTANDING**. Requires actual discovery, delivery and receipt on a matched phone/Wear pair. |
| OpenRouter activation | **OUTSTANDING**. Requires explicit approval and its own acceptance gate. Production Send is disabled. |
| Publication | **BLOCKED**. Resolve the applicable roadmap gates and obtain explicit release approval. |

## Candidate and protected release checks

The release PR records the exact candidate head and hosted CI result. Any later
release requires reviewed PR CI and new CI on exact final main. Follow the
[release roadmap](ROADMAP_v0.2.0.md#release-gates-and-next-approval) and
[signing procedure](RELEASE_SIGNING.md) for the privately accepted pair,
protected release environment, immutable annotated tag and published artifact
verification. The production certificate SHA-256 is
`b19254e99ea1aefc1ce3b4b533e765f65ac4d9425d742a8fa1dbc57523077a6f`.
Verify both signed APKs, matching version and package, checksums, supported ABIs
and embedded notices before treating the pair as distributable.

The [canonical license](../LICENSE), [linking permission](../LICENSE_EXCEPTION.md)
and [third-party notices](../THIRD_PARTY_NOTICES.md) apply to this candidate.
The existing signing and publication workflow safeguards govern any later release.
