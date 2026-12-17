# WristPrompt v0.2.0 release candidate

**Candidate preparation only. Publication requires separate owner approval.**

The phone and Wear apps use versionName **0.2.0** and versionCode **4**.
The existing ChatGPT Plan and OpenAI API-key routes retain their separate
credentials and billing. Local conversations now carry provider and replay
metadata so the app can keep histories isolated by route and preserve legacy
OpenAI continuation.

OpenRouter key setup, model browsing and provider endpoint inspection are
implemented. The Wear app also implements provider-scoped text and photo-input
chat with streaming, Stop and completed-turn replay. **OpenRouter Send is
disabled in production.** The candidate ships with the inference acceptance
gate closed. In an enabled acceptance build, experimental consent is
process-local and scoped to the credential generation, active route revision
and activation policy version. The app rejects confirmation if the reviewed
target has become stale. Sending requires a separate tap.

A disposable-signature emulator upgrade from v0.1.2 to the development
baseline passed. The owner deferred physical acceptance. Production-signed
upgrade acceptance, live OpenRouter acceptance, paired Data Layer connectivity
and activation approval are outstanding. See the [release audit](RELEASE_AUDIT_v0.2.0.md).

WristPrompt is GPL-3.0-only with a [narrow exact-version linking permission](../LICENSE_EXCEPTION.md).
Third-party components retain their own licenses. See the
[third-party notices](../THIRD_PARTY_NOTICES.md) and [signing procedure](RELEASE_SIGNING.md).
