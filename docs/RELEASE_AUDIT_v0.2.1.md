# v0.2.1 candidate acceptance

**Publication blocked.** Prerelease preparation only. Both apps use
`io.github.grassified.wristprompt`, versionName 0.2.1 and versionCode 5.
Tags v0.1.0–v0.1.2 used 1–3 and the v0.2.0 candidate used 4.
See [cumulative release notes](RELEASE_NOTES_v0.2.1.md).

## Retained evidence

The [v0.2.0 audit](RELEASE_AUDIT_v0.2.0.md) records I4a legacy migration,
credential isolation and route checks under disposable signing. OpenRouter
setup and catalog inspection are distinct from the implemented inference
path. Production Send remains disabled. P6 confirmed the false factory
argument in release DEX. No signing, credential or gate logic changed here.

P6 compared `5ced3f3` with `1e49bb6` on disposable x86_64 emulators.
The original owner-workspace report and samples remain in
`evidence/P6/acceptance.md` and adjacent files outside the checkout.

- **VERIFIED AUTOMATICALLY at P6** — 765 Wear, 104 mobile and 53 Python
  tests passed, along with lint, both variants and fixture isolation.
- **VERIFIED ON EMULATOR at P6** — 93 ready fixtures, eight process
  restart cases, six connectivity cases and seven SQLite checkpoints.
  Favorites persisted. Pending history search survived activity recreation
  with keyboard-to-list rotary handoff. Image navigation and failure review
  passed. Same-code (4) debug replacement preserved conversation, image and
  preset data. This does not verify a signed upgrade to code 5.
- Median Wear cold start moved from 1219 to 1235 ms, phone from 1604 to
  1598 ms. On round Wear API 36, 1000-model jank remained high at 45/173
  versus 45/174 frames (p95 65 ms both). History jank was 24/211 versus
  6/236 in one pass. The 900-second session had no recorded crashes or
  ANRs. PSS rose from 82449 to 94960 KiB, up 417 KiB from minute five.
  Longer-term memory growth and hardware performance remain unverified.

## Publication requirements

The owner approved preparing v0.2.1 as a direct prerelease after v0.1.2,
superseding the unpublished v0.2.0 candidate. This exception to the
[roadmap gates](ROADMAP_v0.2.0.md#release-gates-and-next-approval) applies
only to v0.2.1 with production OpenRouter Send disabled. Historical results
and requirements for future releases remain unchanged.

The following checks are deferred and **unverified** for this prerelease.
None counts as a pass or blocks publication under this exception.

- Live OpenRouter metadata, routing, billing, streaming, Stop and continuation
- Physical-device acceptance, including Galaxy Watch 7 runtime and sustained use
- Actual TalkBack interaction
- Paired Data Layer discovery, delivery and receipt

OpenRouter activation still requires [independent acceptance and explicit
authorization](V0_2_0_OPENROUTER_TEXT.md). Preparation grants no permission
to merge, sign, tag, activate or publish.

### Mandatory release gates

- Privately verify the production-signed matched pair upgrades v0.1.2 in
  place with OpenAI routes and data preserved. Disposable evidence cannot
  satisfy this requirement.
- Obtain separate final owner approval before publication. Use the protected
  publication workflow and verify signatures and artifact integrity against
  the approved certificate and recorded checksums.
- Require reviewed PR CI and fresh exact-final-main CI. Follow the
  [signing procedure](RELEASE_SIGNING.md) for private acceptance, permanent
  certificate, immutable annotated tag, protected environment and independent
  verification of both distributed APKs, hashes, versions, ABIs and notices.

## Candidate checks

Both debug APK manifests reported 0.2.1 (5). All 56 Python tests passed.
The P6 phone-absence failure came from an offscreen reauthorization label.
Only that screen now permits up to five swipes, requiring exact text.
The initial emulator run encountered the Wear startup overlay. After it
cleared, the complete runner passed all six cases on a fresh round API 36
AVD with the candidate installed. Ordinary billing and phone-blocker checks
remain on the first viewport. Hosted results belong to the exact PR head.
