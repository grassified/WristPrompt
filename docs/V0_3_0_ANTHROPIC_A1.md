# Native Anthropic credentials · A1

A1 adds setup only. In **Account & Connection**, choose **Set up Anthropic key**
or **Replace Anthropic key**. In the phone's Anthropic section, enter a native
Developer API key and confirm transfer. Only the requesting watch stores it.
**Remove Anthropic key** clears the local key and pending setup. It does not
revoke the key in Claude Console. Existing conversations and billing selection
stay unchanged. Native Anthropic chat, catalog, replay persistence and Send
remain unavailable.

## Credential boundary

- Direct Anthropic API billing has its own identity, `ANTHROPIC_API_KEY`.
  This is a credential identity only. It is absent from the inference selector.
  No OAuth, OpenAI or OpenRouter vault is probed or migrated. An OpenRouter
  model slug does not identify a native credential.
- [Developer API keys](https://platform.claude.com/docs/en/manage-claude/api-keys)
  and the [API overview](https://platform.claude.com/docs/en/api/overview)
  describe secret header values. Examples do not define a fixed prefix, length
  or suffix grammar. WristPrompt accepts 1–1,024 visible ASCII characters
  unchanged as a local header and payload bound. No trimming, provider
  detection or validity check occurs. Users must choose the correct field.
- Wear reuses EncryptedRecord with no-backup file `anthropic_api_key.enc`
  and Android Keystore alias `io.github.grassified.wristprompt.anthropic_api_key.v1`.
  AES-256-GCM authenticates the alias as associated data. The canonical record
  checks provider, billing, schema 1, owner, generation and receipt consistency.
  Each commit generates a fresh random UUID owner even for the same key.
  Replacement preserves the current lease until commit. Removal writes a
  generation tombstone. The application singleton serializes mutations, reads
  the atomic write back and issues leases only from validated storage.
- Storage uncertainty blocks leases, changes and acknowledgments. **Recheck
  storage** reloads the durable record. Previous in-memory leases stay retired.
  An interrupted operation may already have committed. Missing Keystore keys or
  corrupt records never trigger plaintext fallback, automatic erasure or a
  different provider. A permanently unreadable vault requires separate recovery.

## Data Layer

Both peers must advertise the corresponding Anthropic v1 capability. Dedicated
`/wristprompt/v1/anthropic-key/start` and `/wristprompt/v1/anthropic-key/transfer`
RPCs use distinct canonical start, ready, transfer and committed messages capped
at 4 KiB. Every message binds the provider, billing identity, version, watch
and phone nodes, watch installation, random request and transfer IDs, prior
generation, issue time and two-minute deadline. Both sides check reachable peers
and local node identity. The shared clock policy permits up to 30 seconds of
future issue skew. A wrong or missing ready response never arms a transfer.

The masked field is unsaved and cleared on stop or disposal. The phone keeps
only an in-memory retry envelope, cleared on acknowledgment, supersession,
expiry or ViewModel disposal. Restart setup from the watch after phone process
loss. If an acknowledgment is lost, explicitly retry the same transfer before
expiry. The watch persists the key and binding together. Only canonical,
identical content for the latest fresh receipt gets the same acknowledgment
without a write. New setup or removal supersedes the receipt. A watch restart
can resume a ready transfer or recognize its committed retry.

## Evidence and remaining checks

Synthetic JVM coverage includes foreign vaults, malformed transfers, mixed
versions, wrong peers, missed and late acknowledgments, expiry, concurrent
rotation/removal, stale leases, storage faults and redaction.

On a fresh disposable API 36 Wear AVD, three separate process checkpoints
passed with Android Keystore and synthetic aliases. They cover pending recovery,
commit, unchanged ciphertext on retry, removal, replay rejection and foreign
ciphertext rejection. Discovery and transport were supplied by the fixture.
To repeat, build and install the debug and test APKs on a new disposable Wear
AVD only, with WEAR_SERIAL set to its verified serial.

```sh
./gradlew :wear:assembleDebug :wear:assembleDebugAndroidTest -Pwristprompt.anthropicKeyAcceptance=true
adb -s "$WEAR_SERIAL" install wear/build/outputs/apk/debug/wear-debug.apk
adb -s "$WEAR_SERIAL" install wear/build/outputs/apk/androidTest/debug/wear-debug-androidTest.apk
runner=io.github.grassified.wristprompt.test/io.github.grassified.wristprompt.auth.AnthropicKeyInstrumentation
for checkpoint in prepare commit retry; do
  adb -s "$WEAR_SERIAL" shell am instrument -w -e checkpoint "$checkpoint" "$runner"
done
```

Require PASS at each step and discard the AVD. Matched Data Layer delivery,
physical masked entry, hardware reboot and Keystore failure remain unverified.
No live authentication or paid request was performed.

## Before A2 integration

- Review the current native API contract, version, workspace requirements
  and key handling on user devices. Organization-scoped keys need explicit
  workspace selection. Never infer workspace or substitute another credential.
- Define explicit route and model selection, catalog eligibility and billing
  disclosure. Recheck route, owner, generation and lease at dispatch and
  commit. Cancel the actual transport on Stop or credential retirement.
- Implement and test a versioned, owner-bound native replay codec before
  storing exchanges. Follow the [A0 block and terminal rules](V0_3_0_ANTHROPIC_A0.md).
  Reject incompatible context intact. No automatic retry or fallback.
- Verify matched-device setup separately. Live checks and Send activation
  require separate authorization. OpenRouter Send and all v0.2.1 gates remain
  unchanged.
