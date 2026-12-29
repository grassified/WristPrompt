package io.github.grassified.wristprompt.anthropic

import android.content.Context
import android.database.DatabaseErrorHandler
import android.database.sqlite.SQLiteDatabase
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import io.github.grassified.wristprompt.images.digest
import io.github.grassified.wristprompt.storage.ConversationStorageException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import java.io.File
import java.io.RandomAccessFile
import java.security.KeyStore
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey

/** No dependency on legacy history, credentials, UI or transport. All operations see one SQLite snapshot. */
internal class NativeConversationStore(context: Context) {
    private val directory = context.noBackupFilesDir

    companion object {
        private const val NAME = "anthropic-native.db"
        private const val ALIAS = "io.github.grassified.wristprompt.anthropic.history.v1"
        private const val CATALOG = "CREATE TABLE catalog(id INTEGER PRIMARY KEY CHECK(id=1),payload BLOB NOT NULL)"
        private const val EXCHANGES = "CREATE TABLE exchanges(slot INTEGER NOT NULL,position INTEGER NOT NULL," +
            "payload BLOB NOT NULL,PRIMARY KEY(slot,position)) WITHOUT ROWID"
        private val mutex = Mutex()
    }

    suspend fun list(scope: NativeHistoryScope): List<NativeSummary> = access {
        catalog.entries.filter { !it.deleted && scope.includes(it.scope) }.map { it.summary() }
    }

    suspend fun load(scope: ReplayScope): NativeConversation? = access {
        val slot = catalog.slot(scope)
        val entry = catalog.entries.getOrNull(slot) ?: return@access null
        require(entry.scope == scope)
        if (entry.deleted) null else NativeConversation(entry.summary(), read(slot, entry))
    }

    suspend fun append(scope: ReplayScope, revision: Long, candidate: AnthropicTurn.Replay,
        initialTitle: String? = null): NativeSummary = access {
        val slot = catalog.slot(scope).let { if (it < 0) catalog.entries.size else it }
        val previous = catalog.entries.getOrNull(slot)
        if (previous != null) {
            previous.requireLive(scope, revision)
            read(slot, previous)
        }
        val (next, record) = archive.append(scope, slot, previous, revision, initialTitle, candidate)
        val sealed = archive.seal(catalog.replace(slot, next))
        db.execSQL("INSERT INTO exchanges VALUES(?,?,?)", arrayOf(slot, next.hashes.lastIndex, record))
        publish(sealed)
        next.summary()
    }

    suspend fun rename(scope: ReplayScope, revision: Long, title: String): NativeSummary = access {
        val slot = catalog.slot(scope)
        val next = live(slot, scope, revision).rename(title)
        publish(archive.seal(catalog.replace(slot, next)))
        next.summary()
    }

    suspend fun delete(scope: ReplayScope, revision: Long): Unit = access {
        val slot = catalog.slot(scope)
        val entry = live(slot, scope, revision)
        val sealed = archive.seal(catalog.replace(slot, entry.tombstone()))
        check(db.delete("exchanges", "slot=?", arrayOf(slot.toString())) == entry.hashes.size)
        publish(sealed)
    }

    private suspend fun <T> access(block: Transaction.() -> T): T = withContext(Dispatchers.IO) {
        mutex.withLock {
            try {
                // Serialize first provisioning across processes too. Never recreate either missing half.
                RandomAccessFile(File(directory, "$NAME.lock"), "rw").use { file ->
                    file.channel.lock().use {
                        val path = File(directory, NAME)
                        val fresh = !path.exists()
                        if (fresh) require(checkNotNull(directory.list()).none { it.startsWith("$NAME-") })
                        else require(path.length() in 1..32L * 1024 * 1024)
                        val archive = NativeArchive(key(fresh))
                        val params = SQLiteDatabase.OpenParams.Builder()
                            .setOpenFlags(if (fresh) SQLiteDatabase.CREATE_IF_NECESSARY else SQLiteDatabase.OPEN_READWRITE)
                            .setErrorHandler(DatabaseErrorHandler { throw ConversationStorageException() })
                            .setJournalMode("DELETE").setSynchronousMode("FULL").build()
                        SQLiteDatabase.openDatabase(path, params).use { db ->
                            if (fresh) db.transaction {
                                db.execSQL(CATALOG)
                                db.execSQL(EXCHANGES)
                                db.execSQL("INSERT INTO catalog VALUES(1,?)", arrayOf(archive.seal(NativeCatalog(emptyList(), 1))))
                                db.version = 1
                            }
                            val context = currentCoroutineContext()
                            db.transaction {
                                context.ensureActive()
                                require(db.version == 1)
                                checkSchema(db)
                                val result = Transaction(db, archive).block()
                                context.ensureActive()
                                result
                            }
                        }
                    }
                }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                throw ConversationStorageException()
            }
        }
    }

    private fun key(fresh: Boolean): SecretKey {
        val store = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        if (!fresh) return checkNotNull(store.getKey(ALIAS, null) as? SecretKey)
        require(!store.containsAlias(ALIAS))
        return KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore").run {
            init(KeyGenParameterSpec.Builder(ALIAS, KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT)
                .setKeySize(256).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE)
                .setRandomizedEncryptionRequired(true).build())
            generateKey()
        }
    }

    private fun <T> SQLiteDatabase.transaction(block: () -> T): T {
        beginTransaction()
        try {
            val result = block()
            setTransactionSuccessful()
            return result
        } finally { endTransaction() }
    }

    private fun checkSchema(db: SQLiteDatabase) {
        db.rawQuery("SELECT sql IN (?,?) FROM sqlite_master WHERE name!='android_metadata' LIMIT 3",
            arrayOf(CATALOG, EXCHANGES)).use { rows ->
            require(rows.count == 2)
            while (rows.moveToNext()) require(rows.getInt(0) == 1)
        }
    }

    private class Transaction(val db: SQLiteDatabase, val archive: NativeArchive) {
        // Bound projections before CursorWindow allocation, including corrupt values of the wrong SQLite type.
        private fun bounded(limit: Int) =
            "CASE WHEN typeof(payload)='blob' AND length(payload) BETWEEN 30 AND $limit THEN payload END"

        val catalog = db.rawQuery("SELECT id=1,${bounded(NativeArchive.MAX_CATALOG)} FROM catalog LIMIT 2", null).use {
            require(it.count == 1 && it.moveToFirst() && it.getInt(0) == 1 && !it.isNull(1))
            archive.open(it.getBlob(1))
        }

        init {
            // A single bounded scan also rejects missing tails, orphan rows and partial catalog rollbacks.
            val expected = catalog.entries.sumOf { it.hashes.size }
            db.rawQuery("SELECT CASE WHEN typeof(slot)='integer' THEN slot END," +
                "CASE WHEN typeof(position)='integer' THEN position END,${bounded(NativeArchive.MAX_EXCHANGE)} " +
                "FROM exchanges ORDER BY slot,position LIMIT ${expected + 1}", null).use { rows ->
                catalog.entries.forEachIndexed { slot, entry ->
                    var bytes = 0
                    entry.hashes.forEachIndexed { position, hash ->
                        require(rows.moveToNext() && !rows.isNull(0) && !rows.isNull(1) && !rows.isNull(2))
                        require(rows.getLong(0) == slot.toLong() && rows.getLong(1) == position.toLong())
                        val record = rows.getBlob(2)
                        require(digest(record) == hash)
                        bytes += record.size
                    }
                    require(bytes == entry.bytes)
                }
                require(!rows.moveToNext())
            }
        }

        fun read(slot: Int, entry: NativeEntry): List<NativeExchange> = db.rawQuery(
            "SELECT ${bounded(NativeArchive.MAX_EXCHANGE)} FROM exchanges WHERE slot=? ORDER BY position LIMIT 17",
            arrayOf(slot.toString())).use { rows ->
            buildList {
                while (rows.moveToNext()) add(archive.restore(entry.scope, slot, size, rows.getBlob(0)))
                require(size == entry.hashes.size)
            }
        }

        fun live(slot: Int, scope: ReplayScope, revision: Long): NativeEntry {
            val entry = catalog.entries[slot]
            entry.requireLive(scope, revision)
            read(slot, entry)
            return entry
        }

        fun publish(sealed: ByteArray) {
            db.compileStatement("UPDATE catalog SET payload=? WHERE id=1").use {
                it.bindBlob(1, sealed)
                check(it.executeUpdateDelete() == 1)
            }
        }
    }
}
