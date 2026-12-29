package io.github.grassified.wristprompt.anthropic

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.security.keystore.KeyInfo
import io.github.grassified.wristprompt.storage.ConversationStorageException
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.io.File
import java.security.KeyStore
import javax.crypto.SecretKey
import javax.crypto.SecretKeyFactory

/** Run only on one fresh disposable Wear AVD. No account, provider, library or network use. */
class NativeStorageInstrumentation : Instrumentation() {
    private val alias = "io.github.grassified.wristprompt.anthropic.history.v1"
    private val scope = ReplayScope("12345678-1234-4234-8234-123456789abc", 3, "wrkspc_A5aPrivate",
        "claude-test", "12345678-1234-4234-8234-123456789abd")
    private val other = scope.copy(conversation = "12345678-1234-4234-8234-123456789abe")
    private val question = "A5aPrivateQuestion"
    private val answer = "A5aPrivateAnswer"
    private val title = "A5aPrivateTitle"
    private val history = NativeHistoryScope(scope.owner, scope.generation, scope.workspace, scope.model)
    private val dir get() = targetContext.noBackupFilesDir
    private val path get() = File(dir, "anthropic-native.db")
    private val marker get() = File(dir, "A5aPrivatePid")
    private val ready get() = File(dir, "A5aPrivateInterruptReady")
    private val journal get() = File(dir, path.name + "-journal")
    private val pid get() = Process.myPid().toString()
    private lateinit var store: NativeConversationStore
    private var step = "guard"
    private var checkpoint: String? = null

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
            store = NativeConversationStore(targetContext)
            runBlocking {
                when (checkpoint) {
                    "prepare" -> prepare()
                    "interrupt" -> interrupt()
                    "reopen" -> reopen()
                    "verify" -> verify()
                    else -> error("checkpoint")
                }
            }
            result.putString("stream", "PASS A5a $checkpoint\n")
            finish(Activity.RESULT_OK, result)
        } catch (_: Exception) {
            result.putString("stream", "FAIL A5a $step\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    private fun candidate(binding: ReplayScope, text: String, target: NativeAppendTarget? = null): AnthropicTurn.Replay {
        val request = AnthropicBlockRequest(binding, listOf(AnthropicUserBlock.Text(text)), 128,
            AnthropicAttachments { _, _ -> error("unexpected") }, target)
        fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
        val wire = event("message_start",
            ""","message":{"type":"message","role":"assistant","id":"msg_a","model":"claude-test","content":[],"stop_reason":null}""") +
            event("content_block_start", ""","index":0,"content_block":{"type":"text","text":"$answer"}""") +
            event("content_block_stop", ""","index":0""") +
            event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + event("message_stop")
        val stream = AnthropicStream(request, Job())
        check(stream.feed(wire.encodeToByteArray()))
        return AnthropicTurn.Replay.verifyText(request, stream.finish())
    }

    private suspend fun rejects(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        check(failure is ConversationStorageException && failure.cause == null)
    }

    private fun inspect() {
        for (file in checkNotNull(dir.listFiles()).filter { it.name.startsWith(path.name) }) {
            check(file.length() <= 12 * 1024 * 1024)
            val raw = file.readBytes().toString(Charsets.ISO_8859_1)
            for (token in listOf(question, answer, title, scope.workspace, scope.owner, scope.model)) {
                for (charset in listOf(Charsets.UTF_8, Charsets.UTF_16LE, Charsets.UTF_16BE)) {
                    check(!raw.contains(token.toByteArray(charset).toString(Charsets.ISO_8859_1)))
                }
            }
        }
    }

    private fun keys() = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }

    private suspend fun prepare() {
        check(!marker.exists() && !ready.exists() && !path.exists() && !keys().containsAlias(alias))
        step = "missing key"
        val sentinel = ByteArray(128) { 1 }
        path.writeBytes(sentinel)
        rejects { store.list(history) }
        check(!keys().containsAlias(alias) && path.readBytes().contentEquals(sentinel))
        check(path.renameTo(File(dir, "A5aPrivateSentinel")))
        step = "append"
        val first = candidate(scope, question)
        store.append(scope, 0, first, title)
        rejects { store.append(scope, 1, first) }
        val target = checkNotNull(store.load(scope)).appendTarget
        val second = candidate(scope, question + "2", target)
        store.append(scope, 1, second)
        rejects { store.append(scope, 2, second) }
        rejects { store.append(scope, 2, candidate(scope, question, target)) }
        store.append(other, 0, candidate(other, question), title)
        step = "key"
        val key = keys().getKey(alias, null) as SecretKey
        val info = SecretKeyFactory.getInstance("AES", "AndroidKeyStore").getKeySpec(key, KeyInfo::class.java) as KeyInfo
        check(info.keySize == 256 && info.blockModes.contentEquals(arrayOf("GCM")) && key.encoded == null)
        step = "isolation"
        val foreign = scope.copy(owner = other.conversation)
        check(store.list(NativeHistoryScope(foreign.owner, 3, scope.workspace, scope.model)).isEmpty())
        rejects { store.load(foreign) }
        rejects { store.rename(foreign, 2, title) }
        rejects { store.delete(foreign, 2) }
        rejects { store.append(scope, 2, candidate(other, question)) }
        val pending = candidate(scope, question, checkNotNull(store.load(scope)).appendTarget)
        check(store.rename(scope, 2, title + "2").revision == 3L)
        rejects { store.append(scope, 3, pending) }
        rejects { store.rename(scope, 2, title) }
        rejects { store.append(scope, 2, candidate(scope, question)) }
        rejects { store.delete(scope, 2) }
        inspect()
        marker.writeText(pid)
    }

    private fun database() = SQLiteDatabase.openDatabase(path, SQLiteDatabase.OpenParams.Builder()
        .setJournalMode("DELETE").setErrorHandler { error("corrupt") }.build())

    private fun interrupt() {
        check(marker.readText() != pid && !ready.exists())
        step = "journal"
        database().use { db ->
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM exchanges")
                db.execSQL("UPDATE catalog SET payload=zeroblob(4194304)")
                check(journal.length() > 512)
                inspect()
                marker.writeText(pid)
                ready.writeText(pid)
                sendStatus(1, Bundle().apply { putString("stream", "A5a interruption ready\n") })
                // The host force-stops only this disposable app while the transaction remains open.
                Thread.sleep(60_000)
                error("host timeout")
            } finally {
                // Normal rollback (including host timeout) must never count as a crash.
                try { ready.delete() } finally { db.endTransaction() }
            }
        }
    }

    private suspend fun reopen() {
        step = "interruption evidence"
        val interrupted = marker.readText()
        check(interrupted != pid && ready.readText() == interrupted && journal.length() > 512)
        // Consume before SQLite can recover the journal. A second reopen cannot reuse the evidence.
        check(ready.delete())
        step = "restart"
        val restored = checkNotNull(store.load(scope))
        check(restored.summary.revision == 3L && restored.summary.title == title + "2")
        check(restored.exchanges.map { (it.user.single() as AnthropicUserBlock.Text).text } == listOf(question, question + "2"))
        check(restored.exchanges.all { it.assistant.single().text == answer })
        check(store.list(history).size == 2)
        step = "tamper"
        fun payload(sql: String) = database().use { db ->
            db.rawQuery("SELECT payload FROM $sql", null).use { check(it.moveToFirst()); it.getBlob(0) }
        }
        val target = "exchanges WHERE slot=0 AND position=0"
        val original = payload(target)
        suspend fun damage(table: String, where: String, bad: ByteArray, good: ByteArray) {
            fun write(value: ByteArray) = database().use { it.execSQL("UPDATE $table SET payload=? $where", arrayOf(value)) }
            write(bad)
            rejects { store.load(scope) }
            rejects { store.list(history) }
            rejects { store.delete(scope, 3) }
            check(payload("$table $where").contentEquals(bad))
            write(good)
        }
        for (bad in listOf(payload("exchanges WHERE slot=1 AND position=0"),
            payload("exchanges WHERE slot=0 AND position=1"), original.copyOf().also { it[14]++ },
            ByteArray(NativeArchive.MAX_EXCHANGE + 1))) {
            damage("exchanges", "WHERE slot=0 AND position=0", bad, original)
        }
        val catalog = payload("catalog")
        damage("catalog", "", catalog.copyOf().also { it[0]++ }, catalog)
        step = "schema"
        for (version in listOf(0, 2)) {
            database().use { it.version = version }
            rejects { store.load(scope) }
            database().use { check(it.version == version); it.version = 1 }
        }
        step = "quota"
        for (i in 2 until 16) {
            val target = checkNotNull(store.load(scope)).appendTarget
            store.append(scope, i + 1L, candidate(scope, question + i, target))
        }
        val full = checkNotNull(store.load(scope)).appendTarget
        rejects { store.append(scope, 17, candidate(scope, question, full)) }
        check(store.load(scope)?.exchanges?.size == 16)
        step = "tombstone"
        store.delete(scope, 17)
        check(store.load(scope) == null && store.list(history).single().scope == other)
        rejects { store.append(scope, 0, candidate(scope, question), title) }
        rejects { store.append(scope, 17, candidate(scope, question)) }
        check(store.load(other)?.summary?.revision == 1L)
        inspect()
        marker.writeText(pid)
    }

    private suspend fun verify() {
        check(marker.readText() != pid)
        step = "durable deletion"
        check(store.list(history).single().scope == other && store.load(scope) == null)
        rejects { store.append(scope, 0, candidate(scope, question), title) }
        step = "concurrent writers"
        val writers = List(2) { NativeConversationStore(targetContext) }
        val results = coroutineScope {
            writers.map { writer -> async { runCatching { writer.rename(other, 1, title + "3") } } }.map { it.await() }
        }
        check(results.single { it.isSuccess }.getOrThrow().revision == 2L)
        check(results.single { it.isFailure }.exceptionOrNull() is ConversationStorageException)
        step = "missing tail"
        database().use { it.execSQL("DELETE FROM exchanges WHERE slot=1") }
        rejects { store.load(other) }
        rejects { store.append(other, 2, candidate(other, question)) }
        step = "invalid database"
        val saved = File(dir, "A5aPrivateDamaged")
        check(!saved.exists() && path.renameTo(saved))
        val invalid = ByteArray(4096) { 42 }
        path.writeBytes(invalid)
        rejects { store.list(history) }
        check(path.readBytes().contentEquals(invalid))
    }
}
