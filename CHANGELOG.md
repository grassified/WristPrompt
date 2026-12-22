# Changelog

## [0.2.1] - Prerelease candidate

- Supersede the unpublished 0.2.0 candidate with a direct prerelease after 0.1.2.
- Include the provider-aware migration and isolated routes from the 0.2.0
  candidate. OpenRouter setup and browsing are available. Send remains disabled.
- Add model favorites, local chat-title search, sent-image zoom and pan,
  Wear accessibility improvements and in-memory failure review.
- Check offscreen reauthorization status with bounded scrolling in the
  phone-absence harness. Large-catalog scrolling remains uneven.
- [Release notes](docs/RELEASE_NOTES_v0.2.1.md) · [Acceptance and open gates](docs/RELEASE_AUDIT_v0.2.1.md)

## [0.2.0] - Release candidate

- Isolate provider credentials, route selection and conversation ownership.
  Migrate legacy OpenAI history to provider-aware storage and preserve
  completed-turn replay.
- Add OpenRouter key setup, model catalog and provider endpoint inspection.
  Text and photo-input chat, streaming, Stop and local replay are implemented
  behind a closed production Send gate.
- Verified a disposable-signature in-place emulator upgrade from v0.1.2 to
  the development baseline. Owner physical acceptance is deferred.
  See the [candidate audit](docs/RELEASE_AUDIT_v0.2.0.md) for open gates.

## [0.1.2] - 2026-11-07 (prerelease)

- Offline Unicode/LaTeX rendering with bounded exact-source fallback and source/copy controls.
- Preserve Markdown, code/currency, tables, streaming and real Stop.
- Approximately 10 MB universal Wear increase; RaTeX 0.1.15 and Noto Sans Math.
- Physical math acceptance deferred/non-blocking; see [release notes](docs/RELEASE_NOTES_v0.1.2.md) and [#40](https://github.com/grassified/WristPrompt/issues/40).

## [0.1.1] - 2026-11-03 (prerelease)

- Labelled stacked Markdown table records with local exact fallback; surrounding
  Markdown and source content remain intact.
- Ordered sent-photo thumbnails in completed conversations, including restore;
  unavailable conversation copies show a safe placeholder.
- GitHub Actions validates both apps, tooling, scenario isolation and local links.
- Production signing identity, matched-APK verification, embedded license notices
  and a controlled prerelease workflow. Only approved production-signed APKs and
  checksums may be published; GitHub records the actual publication result.
- #1/#32 are verified automatically/on emulator, not yet physically on the owner
  Galaxy Watch 7. Owner physical acceptance is explicitly deferred/non-blocking;
  both issues remain open. #11 remains optional and open.
- Added a provider-isolation-first v0.2.0 roadmap; no new providers implemented.


## [0.1.0] - 2026-11-02

First early-access source/developer release. Core acceptance: **READY WITH
NON-BLOCKING DEBT**. No production-signed installable binaries are included.

### Added

- Continue with ChatGPT and explicit API-key billing with protected credential handoff.
- Account-specific model discovery and watch-direct Responses streaming.
- Durable local chat history: reopen, continue, rename and delete.
- Real transport Stop and completed-only replay, including validated opaque continuation items.
- Phone-managed prompt presets and watch synchronization/insertion.
- Managed Photo Picker library, paired synchronization and multi-image prompts.
- Provider-native Thinking controls with exact supported strings and safe Default omission.
- API-key image generation, durable generated-image ownership and fullscreen zoom/pan viewer.
- Account/settings/sanitized diagnostics, developer guides and security/privacy documentation.
- GPL-3.0-only licensing with a narrow exact-version linking exception and third-party notices.

### Improved

- Round-screen, maximum-font, rotary, Markdown/code and explicit Latest reader behavior.
- Atomic persistence, recovery, cancellation, ownership and failure-path hardening.
- Integrated automated/emulator gates and owner physical core acceptance on Galaxy Watch 7.

### Known limitations

- #1: physical structured-table presentation remains absent; readable list fallback.
- #11: optional live API-key generation verification blocked by unavailable owner key;
  automated/emulator generation and viewer acceptance passed. SIWC generation unsupported.
- ChatGPT-plan Thinking intentionally exposes Default only; live API-key explicit effort
  was not physically tested (automated native contract coverage passed).
- Sent-image thumbnails are absent from completed transcripts.
- No cloud chat sync; unsent drafts/streaming state do not survive process death.
- TalkBack, funded API-key success and battery/runtime profiling are not physically verified.
