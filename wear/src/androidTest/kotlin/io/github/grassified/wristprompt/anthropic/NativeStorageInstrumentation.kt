package io.github.grassified.wristprompt.anthropic

import android.app.Activity
import android.app.Instrumentation
import android.content.pm.ApplicationInfo
import android.database.sqlite.SQLiteDatabase
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.Process
import android.security.keystore.KeyInfo
import io.github.grassified.wristprompt.auth.*
import io.github.grassified.wristprompt.bridge.BridgeProtocol
import io.github.grassified.wristprompt.images.AndroidImages
import io.github.grassified.wristprompt.storage.ConversationStorageException
import io.github.grassified.wristprompt.storage.SecretRecord
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.runBlocking
import java.io.ByteArrayOutputStream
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
                    "migrate" -> migrate()
                    "photos" -> photos()
                    "allocation" -> allocation()
                    "interrupt" -> interrupt()
                    "reopen" -> reopen()
                    "verify" -> verify()
                    else -> error("checkpoint")
                }
            }
            result.putString("stream", "PASS A5b $checkpoint\n")
            finish(Activity.RESULT_OK, result)
        } catch (_: Exception) {
            result.putString("stream", "FAIL A5b $step\n")
            finish(Activity.RESULT_CANCELED, result)
        }
    }

    // Reproduce the fixed A5a migration scope in memory. Discovery terminates before DNS.
    private val synthetic: Pair<AnthropicTarget, AnthropicKeyLease> by lazy {
        val pending = AnthropicKeyBinding("anthropic", "ANTHROPIC_API_KEY", 1, "watch", "phone",
            BridgeProtocol.newHostId(), BridgeProtocol.newRequestId(), BridgeProtocol.newRequestId(),
            scope.generation, 1, 1 + BridgeProtocol.REQUEST_LIFETIME_MS)
        val vault = """{"provider":"anthropic","billing":"ANTHROPIC_API_KEY","schema":1,""" +
            """"generation":${scope.generation},"key":"fixture","owner":"${scope.owner}",""" +
            """"pending":${ProfileProtocol.json.encodeToString(pending)},"ready":false,"committed":null}"""
        val keys = AnthropicKeyRepository(object : SecretRecord {
            override fun read() = vault.encodeToByteArray()
            override fun write(plaintext: ByteArray) = error("read only")
        })
        val catalog = AnthropicCatalog.synthetic(keys) { request, _ ->
            val data = """{"data":[{"type":"model","id":"claude-test","display_name":"Test",
                "capabilities":{"image_input":{"supported":true}}}],"has_more":false,
                "first_id":"claude-test","last_id":"claude-test"}"""
            Response.Builder().request(request).protocol(Protocol.HTTP_1_1).code(200).message("fixture")
                .header(WORKSPACE, scope.workspace).body(data.toResponseBody()).build()
        }
        runBlocking {
            val lease = checkNotNull(keys.credential())
            val model = catalog.load(lease, scope.workspace).single()
            AnthropicTarget(RouteSelection(InferenceRoute.ANTHROPIC_API_KEY, 1), scope.workspace, model, lease) to lease
        }
    }

    private fun continuation(history: NativeConversation) = NativeContinuation(history, synthetic.first, synthetic.second)

    private fun candidate(binding: ReplayScope, text: String, target: NativeConversation? = null): AnthropicTurn.Replay {
        val request = AnthropicBlockRequest(binding, listOf(AnthropicUserBlock.Text(text)), 1024,
            AnthropicAttachments { _, _ -> error("unexpected") }, target?.let(::continuation))
        return AnthropicTurn.Replay.verifyText(request, complete(request))
    }

    private fun complete(request: AnthropicBlockRequest): AnthropicResult {
        fun event(type: String, fields: String = "") = "event: $type\ndata: {\"type\":\"$type\"$fields}\n\n"
        val wire = event("message_start",
            ""","message":{"type":"message","role":"assistant","id":"msg_a","model":"claude-test","content":[],"stop_reason":null}""") +
            event("content_block_start", ""","index":0,"content_block":{"type":"text","text":"$answer"}""") +
            event("content_block_stop", ""","index":0""") +
            event("message_delta", ""","delta":{"stop_reason":"end_turn"}""") + event("message_stop")
        val stream = AnthropicStream(request, Job())
        check(stream.feed(wire.encodeToByteArray()))
        return stream.finish()
    }

    private suspend fun rejects(block: suspend () -> Unit) {
        val failure = runCatching { block() }.exceptionOrNull()
        check(failure is ConversationStorageException && failure.cause == null)
    }

    private fun inspect() {
        for (file in checkNotNull(dir.listFiles()).filter { it.name.startsWith(path.name) }) {
            check(file.length() <= 12 * 1024 * 1024)
            val raw = file.readBytes().toString(Charsets.ISO_8859_1)
            for (bytes in listOf(photo.image, photo.thumbnail)) {
                check(!raw.contains(bytes.toString(Charsets.ISO_8859_1)))
                check(!raw.contains(java.util.Base64.getEncoder().encodeToString(bytes)))
            }
            for (token in listOf(question, answer, title, scope.workspace, scope.owner, scope.model,
                image.id, image.imageDigest, image.thumbDigest)) {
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
        val target = checkNotNull(store.load(scope))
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
        val pending = candidate(scope, question, checkNotNull(store.load(scope)))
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

    private fun payload(sql: String) = database().use { db ->
        db.rawQuery("SELECT payload FROM $sql", null).use { check(it.moveToFirst()); it.getBlob(0) }
    }

    private suspend fun migrate() {
        step = "baseline"
        check(marker.readText() != pid && !ready.exists())
        database().use { check(it.version == 1) }
        val archive = NativeArchive(keys().getKey(alias, null) as SecretKey)
        val old = archive.open(payload("catalog"), 1)
        check(old.entries.size == 2 && old.entries[0].scope == scope && old.entries[1].scope == other)
        val retired = other.copy(generation = 1, conversation = "12345678-1234-4234-8234-123456789abf")
        val legacy = old.replace(2, NativeEntry(retired, "", 9, emptyList(), 0))
        val before = archive.seal(legacy)
        database().use { it.execSQL("UPDATE catalog SET payload=?", arrayOf(before)) }
        step = "migration rollback"
        rejects { store.rename(scope, 1, title) }
        database().use { db ->
            check(db.version == 1)
            check(db.compileStatement("SELECT count(*) FROM sqlite_master WHERE name='attachments'").simpleQueryForLong() == 0L)
        }
        check(before.contentEquals(payload("catalog")))
        step = "migration"
        check(store.load(scope)?.summary?.revision == 3L)
        database().use { check(it.version == 2) }
        val migrated = archive.open(payload("catalog"), 2)
        check(migrated.entries.size == 3)
        legacy.entries.forEachIndexed { index, entry ->
            val now = migrated.entries[index]
            check(now.scope == entry.scope && now.title == entry.title && now.revision == entry.revision)
            check(now.hashes == entry.hashes && now.bytes == entry.bytes && now.photos.isEmpty())
        }
        check(store.load(retired) == null)
        rejects { store.append(retired, 0, candidate(retired, question), title) }
        marker.writeText(pid)
    }

    private val photo by lazy {
        val bitmap = Bitmap.createBitmap(480, 320, Bitmap.Config.ARGB_8888)
        bitmap.eraseColor(0xff3388aa.toInt())
        val output = ByteArrayOutputStream()
        check(bitmap.compress(Bitmap.CompressFormat.PNG, 100, output))
        bitmap.recycle()
        AndroidImages.normalize(output.toByteArray())
    }
    private val image by lazy { photo.record("22345678-1234-4234-8234-123456789abc").copy(revision = 7) }

    private suspend fun withImage(binding: ReplayScope, target: NativeConversation): AnthropicTurn.Replay {
        val blocks = listOf(AnthropicUserBlock.Text(question), AnthropicUserBlock.Jpeg(image))
        val turn = AnthropicTurn.fromSnapshots(binding, blocks, 1024, listOf(NativeAttachment(binding, image, photo)),
            continuation(target), { true }) { record, content -> AndroidImages.validate(record, content) }
        return checkNotNull(AnthropicTurn.Replay.verify(turn, complete(turn.request)) { true })
    }

    private fun exact(exchange: NativeExchange) {
        check((exchange.user[1] as AnthropicUserBlock.Jpeg).record == image)
        val file = exchange.attachment(1)
        check(file.image.contentEquals(photo.image) && file.thumbnail.contentEquals(photo.thumbnail))
    }

    private suspend fun photos() {
        step = "image publication"
        check(marker.readText() != pid && !ready.exists())
        database().use { check(it.version == 2) }
        val target = checkNotNull(store.load(scope))
        val first = withImage(scope, target)
        val stale = withImage(scope, target)
        store.append(scope, 3, first)
        rejects { store.append(scope, 4, first) }
        rejects { store.append(scope, 4, stale) }
        store.append(scope, 4, withImage(scope, checkNotNull(store.load(scope))))
        store.append(other, 1, withImage(other, checkNotNull(store.load(other))))
        checkNotNull(store.load(scope)).exchanges.takeLast(2).forEach(::exact)
        inspect()
        marker.writeText(pid)
    }

    private suspend fun allocation() {
        step = "physical limit"
        check(marker.readText() != pid && !ready.exists())
        exact(checkNotNull(store.load(scope)).exchanges.last())
        // Exercise the connection limit independently of the much smaller per-row limits.
        database().use { db ->
            db.limitNativeSize()
            db.beginTransaction()
            try {
                db.execSQL("DELETE FROM attachments")
                val failure = runCatching {
                    db.execSQL("UPDATE catalog SET payload=zeroblob(33554432)")
                }.exceptionOrNull()
                check(failure is android.database.sqlite.SQLiteFullException)
            } finally {
                // SQLITE_FULL can already have rolled back the native transaction.
                try { db.endTransaction() } catch (_: android.database.sqlite.SQLiteException) {
                    check(!db.inTransaction())
                }
            }
        }
        check(path.length() <= 32L * 1024 * 1024)
        exact(checkNotNull(store.load(scope)).exchanges.last())
        exact(checkNotNull(store.load(other)).exchanges.last())
    }

    private fun interrupt() {
        check(marker.readText() != pid && !ready.exists())
        step = "journal"
        database().use { db ->
            db.beginTransaction()
            try {
                check(db.version == 2 && db.delete("attachments", null, null) == 3)
                db.execSQL("DELETE FROM exchanges")
                db.execSQL("UPDATE catalog SET payload=zeroblob(4194304)")
                check(journal.length() > 512)
                inspect()
                marker.writeText(pid)
                ready.writeText(pid)
                sendStatus(1, Bundle().apply { putString("stream", "A5b interruption ready\n") })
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
        check(restored.summary.revision == 5L && restored.summary.title == title + "2")
        check(restored.exchanges.size == 4)
        restored.exchanges.takeLast(2).forEach(::exact)
        exact(checkNotNull(store.load(other)).exchanges.last())
        check(restored.exchanges.take(2).map { (it.user.single() as AnthropicUserBlock.Text).text } == listOf(question, question + "2"))
        check(restored.exchanges.all { it.assistant.single().text == answer })
        check(store.list(history).size == 2)
        step = "tamper"
        val target = "exchanges WHERE slot=0 AND position=0"
        val original = payload(target)
        suspend fun damage(table: String, where: String, bad: ByteArray, good: ByteArray) {
            fun write(value: ByteArray) = database().use { it.execSQL("UPDATE $table SET payload=? $where", arrayOf(value)) }
            write(bad)
            rejects { store.load(scope) }
            rejects { store.list(history) }
            rejects { store.delete(scope, 5) }
            check(payload("$table $where").contentEquals(bad))
            write(good)
        }
        for (bad in listOf(payload("exchanges WHERE slot=1 AND position=0"),
            payload("exchanges WHERE slot=0 AND position=1"), original.copyOf().also { it[14]++ },
            ByteArray(NativeArchive.MAX_EXCHANGE + 1))) {
            damage("exchanges", "WHERE slot=0 AND position=0", bad, original)
        }
        step = "attachment tamper"
        val where = "WHERE slot=0 AND position=2 AND block=1"
        val good = payload("attachments $where")
        for (bad in listOf(payload("attachments WHERE slot=1"), payload("attachments WHERE slot=0 AND position=3"),
            good.copyOf().also { it[it.lastIndex]++ }, ByteArray(NativePhotoRef.MAX_BYTES + 1))) {
            damage("attachments", where, bad, good)
        }
        database().use { it.execSQL("DELETE FROM attachments $where") }
        rejects { store.load(scope) }
        rejects { store.delete(scope, 5) }
        database().use { it.execSQL("INSERT INTO attachments VALUES(0,2,1,?)", arrayOf(good)) }
        database().use { it.execSQL("INSERT INTO attachments VALUES(2,0,0,?)", arrayOf(good)) }
        rejects { store.list(history) }
        database().use { it.execSQL("DELETE FROM attachments WHERE slot=2") }
        val catalog = payload("catalog")
        damage("catalog", "", catalog.copyOf().also { it[0]++ }, catalog)
        step = "schema"
        for (version in listOf(0, 1, 3)) {
            database().use { it.version = version }
            rejects { store.load(scope) }
            database().use { check(it.version == version); it.version = 2 }
        }
        step = "quota"
        for (i in 4 until 8) {
            store.append(scope, i + 1L, withImage(scope, checkNotNull(store.load(scope))))
        }
        val six = checkNotNull(store.load(scope))
        check(runCatching { withImage(scope, six) }.exceptionOrNull() is IllegalArgumentException)
        check(store.load(scope)?.summary?.revision == 9L)
        for (i in 8 until 16) {
            val target = checkNotNull(store.load(scope))
            store.append(scope, i + 1L, candidate(scope, question + i, target))
        }
        val full = checkNotNull(store.load(scope))
        check(runCatching { candidate(scope, question, full) }.exceptionOrNull() is IllegalArgumentException)
        check(store.load(scope)?.exchanges?.size == 16)
        step = "tombstone"
        store.delete(scope, 17)
        check(store.load(scope) == null && store.list(history).single().scope == other)
        rejects { store.append(scope, 0, candidate(scope, question), title) }
        rejects { store.append(scope, 17, candidate(scope, question)) }
        check(store.load(other)?.summary?.revision == 2L)
        exact(checkNotNull(store.load(other)).exchanges.last())
        database().use { check(it.compileStatement("SELECT count(*) FROM attachments").simpleQueryForLong() == 1L) }
        inspect()
        marker.writeText(pid)
    }

    private suspend fun verify() {
        check(marker.readText() != pid)
        step = "durable deletion"
        check(store.list(history).single().scope == other && store.load(scope) == null)
        rejects { store.append(scope, 0, candidate(scope, question), title) }
        exact(checkNotNull(store.load(other)).exchanges.last())
        step = "concurrent writers"
        val writers = List(2) { NativeConversationStore(targetContext) }
        val results = coroutineScope {
            writers.map { writer -> async { runCatching { writer.rename(other, 2, title + "3") } } }.map { it.await() }
        }
        check(results.single { it.isSuccess }.getOrThrow().revision == 3L)
        check(results.single { it.isFailure }.exceptionOrNull() is ConversationStorageException)
        step = "missing tail"
        database().use { it.execSQL("DELETE FROM exchanges WHERE slot=1") }
        rejects { store.load(other) }
        rejects { store.append(other, 3, candidate(other, question)) }
        step = "invalid database"
        val saved = File(dir, "A5aPrivateDamaged")
        check(!saved.exists() && path.renameTo(saved))
        val invalid = ByteArray(4096) { 42 }
        path.writeBytes(invalid)
        rejects { store.list(history) }
        check(path.readBytes().contentEquals(invalid))
    }
}
