package io.github.grassified.wristprompt.auth

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.os.Build
import android.os.Bundle
import android.os.Process
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.bridge.BridgeProtocolException
import io.github.grassified.wristprompt.bridge.WearPeer
import io.github.grassified.wristprompt.storage.EncryptedRecord
import io.github.grassified.wristprompt.storage.SecureStorageException
import java.io.File
import java.security.KeyStore
import kotlinx.coroutines.runBlocking

/** Separate invocations on a fresh disposable Wear AVD. Only synthetic slots are touched. */
class AnthropicKeyInstrumentation : Instrumentation() {
    private var checkpoint: String? = null
    private val now = 1_000_000L
    private val secret = "synthetic-A1-opaque!"
    private val name = "synthetic_a1_" + AnthropicKeyRepository.RECORD_NAME

    override fun onCreate(arguments: Bundle?) {
        super.onCreate(arguments)
        checkpoint = arguments?.getString("checkpoint")
        start()
    }

    override fun onStart() {
        val result = Bundle()
        try {
            check(Build.HARDWARE.startsWith("ranchu"))
            check(targetContext.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
            runBlocking { verify() }
            result.putString("stream", "PASS: Wear A1 $checkpoint\n")
            finish(Activity.RESULT_OK, result)
        } catch (_: Exception) {
            result.putString("stream", "FAIL: Wear A1 (redacted)\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private suspend fun verify() {
        val directory = targetContext.noBackupFilesDir
        val start = File(directory, "synthetic_a1_start")
        val process = File(directory, "synthetic_a1_pid")
        val ciphertext = File(directory, "$name.enc")
        val pid = Process.myPid().toString()
        val keys = AnthropicKeyRepository(EncryptedRecord(targetContext, name)) { now }
        val host = if (checkpoint == "prepare") BridgeProtocol.newHostId()
            else AnthropicKeyProtocol.start(start.readBytes(), "watch", "phone", now).hostId
        val bridge = AnthropicKeySetupBridge(keys, { host }, { "watch" }, { listOf(WearPeer("phone", true)) }) { node, path, bytes ->
            check(path == AnthropicKeyProtocol.START_PATH)
            val binding = AnthropicKeyProtocol.start(bytes, "watch", node, now)
            start.writeBytes(bytes) // No key in the setup request.
            ProfileProtocol.encode(AnthropicKeyReady(binding))
        }
        when (checkpoint) {
            "prepare" -> {
                check(!start.exists() && !process.exists() && !ciphertext.exists())
                check(bridge.request() && keys.credential() == null)
                process.writeText(pid)
            }
            "commit", "retry" -> {
                check(process.readText() != pid)
                val binding = AnthropicKeyProtocol.start(start.readBytes(), "watch", "phone", now)
                val payload = ProfileProtocol.encode(AnthropicKeyTransfer(binding, secret))
                val previous = ciphertext.readBytes()
                check((keys.credential() != null) == (checkpoint == "retry"))
                val ack = AnthropicKeyProtocol.decode<AnthropicKeyAck>(bridge.receive("phone", payload))
                val lease = checkNotNull(keys.credential())
                check(ack.committed == binding && lease.key == secret && lease.generation == 1L)
                val stored = ciphertext.readBytes()
                check(!stored.decodeToString().contains(secret))
                check(previous.contentEquals(stored) == (checkpoint == "retry"))
                if (checkpoint == "commit") {
                    process.writeText(pid)
                } else {
                    val alias = "io.github.grassified.wristprompt.$name.v1"
                    val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
                    check(store.containsAlias(alias))
                    keys.remove()
                    check(!keys.current(lease) && keys.credential() == null)
                    check(runCatching { bridge.receive("phone", payload) }.exceptionOrNull() is BridgeProtocolException)
                    val other = "synthetic_a1_foreign"
                    EncryptedRecord(targetContext, other).write(byteArrayOf(1))
                    ciphertext.writeBytes(File(directory, "$other.enc").readBytes())
                    check(runCatching { keys.credential() }.exceptionOrNull() is SecureStorageException)
                    keys.load()
                    check(keys.state.value.storageError)
                }
                payload.fill(0)
            }
            else -> error("Unknown checkpoint")
        }
    }
}
