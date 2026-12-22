# WristPrompt v0.2.1 · prerelease candidate

Phone and Wear use version 0.2.1 (5). The planned prerelease goes directly from
v0.1.2 to v0.2.1, superseding the unpublished v0.2.0 candidate.
Publication remains blocked pending the mandatory gates and owner approval.

For v0.2.1 only, live OpenRouter, physical-device testing, actual TalkBack
use and paired Data Layer acceptance are deferred and unverified.
Production-signed in-place upgrade acceptance remains mandatory.

## On the watch

- Mark favorite models to move them up the picker without changing the
  selected model. Search saved chat titles locally within the active account
  and route. Search does not inspect message bodies or send a request.
- Open sent photos from the transcript to zoom and pan. Wear screens improve
  rotary focus, Back navigation, picker labels and spacing at larger text sizes.
- Review recent failure categories under Settings & About → Diagnostics.
  The list stays in memory. Copying a report puts categories on the system
  clipboard. Clearing the list leaves any copied text there.

## Providers and billing

ChatGPT Plan and OpenAI API keys keep separate credentials and billing.
Provider-aware storage migrates legacy OpenAI history and preserves eligible
completed turns for continuation. Switching routes does not authorize fallback.

OpenRouter key setup, model browsing and endpoint inspection are available.
**OpenRouter Send remains disabled.** Text and photo-input streaming, Stop
and local completed-turn replay are implemented behind that gate. Saving a
key or choosing an endpoint cannot enable chat.

Large catalogs can still scroll unevenly. Emulator evidence does not establish
physical accessibility, battery life or paired setup reliability. See the
[acceptance audit](RELEASE_AUDIT_v0.2.1.md) for limitations and required approvals.

[GPL-3.0-only](../LICENSE) with the [exact-version linking permission](../LICENSE_EXCEPTION.md)
and [third-party notices](../THIRD_PARTY_NOTICES.md).
