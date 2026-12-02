package io.github.grassified.wristprompt.storage

import android.content.Context
import android.content.res.AssetManager
import io.github.grassified.wristprompt.images.AndroidImages
import io.github.grassified.wristprompt.images.ImageFileStore
import io.github.grassified.wristprompt.images.ImageLimits
import io.github.grassified.wristprompt.openai.ApiFailure
import io.github.grassified.wristprompt.openai.ApiProblem
import io.github.grassified.wristprompt.openai.ChatConversation
import io.github.grassified.wristprompt.openai.ConversationImages
import io.github.grassified.wristprompt.openai.ResponseEvent
import io.github.grassified.wristprompt.openai.StreamResult
import java.io.File
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withTimeout

internal object OpenRouterArchiveFixture {
    suspend fun verify(context: Context, assets: AssetManager, phase: (String) -> Unit) = coroutineScope {
        check(context.isDeviceProtectedStorage)
        context.deleteDatabase("conversations.db")
        val fixture = File(context.noBackupFilesDir, "h2-archive-fixture")
        fixture.deleteRecursively()
        val root = File(fixture, "replay").apply { check(mkdirs()) }
        val library = ImageFileStore(File(fixture, "library"))
        val jpeg = assets.open("openai-v0.1.2/conversation_images_v1/20000000-0000-4000-8000-000000000001/" +
            "30000000-0000-4000-8000-000000000001-1-image.jpg").use { it.readBytes() }
        val ids = library.importBatch(2) { AndroidImages.normalize(jpeg) }.records.map { it.id }.reversed()
        var archive = ConversationImages(root, library)
        var store = SqliteConversationStore(context)
        try {
            val owner = store.owner("a".repeat(64))
            val scope = HistoryScope(owner, io.github.grassified.wristprompt.auth.InferenceRoute.OPENROUTER_API_KEY)
            val chat = ChatConversation().apply { draft("Synthetic image send") }
            fun reservation() = ConversationEntry(owner = owner, route = OpenRouterReplayCodec.route,
                model = "openai/gpt-4.1", title = "Synthetic image send", updated = 1, snapshot = chat.snapshot(),
                provider = OpenRouterReplayCodec.PROVIDER, replayFormat = OpenRouterReplayCodec.FORMAT,
                openRouterBinding = OpenRouterReplayBinding("openai"))
            val input = chat.preview(ids)
            fun directory(entry: ConversationEntry) = File(root, entry.id)
            fun mark(entry: ConversationEntry, token: String) {
                check(directory(entry).mkdir())
                check(File(directory(entry), "first-send-$token").createNewFile())
            }
            phase("archive-unknown-ownership")
            // Unknown files continue to count against the same directory limit.
            val unowned = List(98) { File(root, ImageLimits.newId()).apply {
                check(mkdir())
                File(this, "first-send-${ImageLimits.newId()}").writeText("")
                File(this, "catalog.json").writeText("leave intact")
            } }
            val wrongMarker = reservation()
            val correctToken = ImageLimits.newId()
            store.reserveSentArchive(wrongMarker, correctToken)
            mark(wrongMarker, ImageLimits.newId())
            File(directory(wrongMarker), "catalog.json").writeText("leave intact")

            phase("archive-first-send-cancellation")
            repeat(3) {
                val attempt = reservation()
                val entered = CompletableDeferred<Unit>()
                val job = launch {
                    archive.firstSend(store, attempt.id) { token ->
                        archive.prepare(store, attempt, ids, input, token)
                        entered.complete(Unit)
                        awaitCancellation()
                    }
                }
                withTimeout(5000) { entered.await() }
                archive.recover(store)
                check(directory(attempt).isDirectory && store.load(attempt.key) == null)
                job.cancelAndJoin()
                check(!directory(attempt).exists() && store.list(scope).isEmpty())
            }

            phase("archive-first-send-failure")
            repeat(3) {
                val attempt = reservation()
                val error = runCatching {
                    archive.firstSend(store, attempt.id) { token ->
                        archive.prepare(store, attempt, ids, input, token)
                        throw ApiFailure(ApiProblem.NETWORK)
                    }
                }.exceptionOrNull()
                check((error as? ApiFailure)?.problem == ApiProblem.NETWORK)
                check(!directory(attempt).exists() && store.list(scope).isEmpty())
            }

            phase("archive-restart-capacity")
            // Simulate the durable state left when the process dies after retaining JPEGs.
            val interrupted = reservation()
            val interruptedToken = ImageLimits.newId()
            store.reserveSentArchive(interrupted, interruptedToken)
            mark(interrupted, interruptedToken)
            archive.prepare(store, interrupted, ids, input)
            val replacement = reservation()
            val full = runCatching {
                archive.firstSend(store, replacement.id) { token -> archive.prepare(store, replacement, ids, input, token) }
            }.exceptionOrNull()
            check((full as? ApiFailure)?.problem == ApiProblem.IMAGE_LIMIT && !directory(replacement).exists())
            // Also exercise restart after revocation and before deletion.
            check(store.revokeSentArchive(interrupted.id, interruptedToken))
            store.close()
            store = SqliteConversationStore(context)
            archive = ConversationImages(root, library)
            archive.recover(store)
            check(!directory(interrupted).exists() && store.list(scope).isEmpty())
            check(unowned.all { File(it, "catalog.json").readText() == "leave intact" })
            check(File(directory(wrongMarker), "catalog.json").readText() == "leave intact")

            phase("archive-completed-ownership")
            val exchange = ChatConversation().apply {
                draft("Synthetic image send")
                checkNotNull(begin(ids))
                complete(StreamResult().apply { accept(ResponseEvent.Completed("Synthetic response")); end() })
            }.snapshot()
            val stale = runCatching { store.saveWithSentArchive(interrupted.copy(snapshot = exchange), interruptedToken) }
            check(stale.exceptionOrNull() is ConversationStorageException)
            val saved = archive.firstSend(store, replacement.id) { token ->
                archive.prepare(store, replacement, ids, input, token)
                val wrongOwner = store.owner("b".repeat(64))
                check(runCatching { store.saveWithSentArchive(replacement.copy(owner = wrongOwner, snapshot = exchange), token) }
                    .exceptionOrNull() is ConversationStorageException)
                store.saveWithSentArchive(replacement.copy(snapshot = exchange), token)
            }
            archive.recover(store)
            check(store.list(scope).single().key == saved.key && store.load(saved.key)?.snapshot == exchange)
            ids.forEach { check(archive.thumbnail(store, saved.key, exchange.messages.first().id, it).isNotEmpty()) }
            store.delete(saved.key, saved.revision)
            archive.recover(store)
            check(!directory(saved).exists())
        } finally {
            store.close()
        }
    }
}
