package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicBlockRequest.Companion.OUTPUT_TOKENS
import io.github.grassified.wristprompt.auth.AnthropicKeyLease
import io.github.grassified.wristprompt.images.*
import kotlinx.coroutines.*
import java.util.Collections

/** The picker captures metadata. Neither review nor Send can resolve a replacement by ID. */
internal class NativePhotos(val store: ImageFileStore, records: List<LibraryImage>) {
    val records: List<LibraryImage> = Collections.unmodifiableList(records.toList())
    val ids: List<String> = Collections.unmodifiableList(this.records.map { it.id })

    init {
        require(ids.size in 1..ImageLimits.MAX_BATCH && ids.distinct().size == ids.size)
    }

    fun available() = records.all { it in store.images.value }

    suspend fun snapshot(scope: ReplayScope, current: () -> Boolean): List<NativeAttachment> {
        require(store.load().records.containsAll(records))
        return records.map { record ->
            currentCoroutineContext().ensureActive()
            if (!current()) throw CancellationException()
            require(available())
            // content() returns fresh arrays under the library lock. No library references escape.
            val content = store.content(record.id)
            require(available())
            ImageWire.validateContent(record, content)
            NativeAttachment(scope, record, content)
        }
    }
}

internal class AnthropicTurn private constructor(
    val request: AnthropicBlockRequest,
    private val files: List<NativeAttachment>,
) {
    companion object {
        private inline fun <T> preflight(block: () -> T): T = try {
            block()
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: Exception) {
            throw IllegalArgumentException("Invalid native turn")
        }

        suspend fun prepare(target: AnthropicTarget, lease: AnthropicKeyLease, prompt: String,
            photos: NativePhotos?, current: () -> Boolean,
            validate: (LibraryImage, ImageContent) -> Unit) =
            prepareTurn(target, lease, prompt, photos, current, validate, null, null)

        // A failed or missing load must never degrade into a new conversation.
        suspend fun prepareContinuation(expected: ReplayScope, history: NativeConversation,
            target: AnthropicTarget, lease: AnthropicKeyLease, prompt: String, photos: NativePhotos?,
            current: () -> Boolean, validate: (LibraryImage, ImageContent) -> Unit) =
            prepareTurn(target, lease, prompt, photos, current, validate, expected, history)

        private suspend fun prepareTurn(target: AnthropicTarget, lease: AnthropicKeyLease, prompt: String,
            photos: NativePhotos?, current: () -> Boolean, validate: (LibraryImage, ImageContent) -> Unit,
            expected: ReplayScope?, history: NativeConversation?): AnthropicTurn = withContext(Dispatchers.IO) {
            preflight {
                val context = currentCoroutineContext()
                fun active() {
                    context.ensureActive()
                    if (!current()) throw CancellationException()
                }
                active()
                require(target.matches(lease) && (photos == null || target.model.supportsImages))
                val continuation = history?.let { NativeContinuation(it, target, lease) }
                require(expected == history?.summary?.scope)
                val scope = expected ?:
                    ReplayScope(lease.owner, lease.generation, target.workspace, target.model.id, ImageLimits.newId())
                val blocks = photos?.records.orEmpty().map { AnthropicUserBlock.Jpeg(it) } + AnthropicUserBlock.Text(prompt)
                AnthropicBlockRequest.preflight(scope, blocks, OUTPUT_TOKENS, continuation, ::active)
                val files = photos?.snapshot(scope, current).orEmpty()
                runInterruptible {
                    fromSnapshots(scope, blocks, OUTPUT_TOKENS, files, continuation,
                        { context.isActive && current() }, validate)
                }
            }
        }

        fun fromSnapshots(scope: ReplayScope, blocks: List<AnthropicUserBlock>, maxTokens: Int,
            files: List<NativeAttachment>, continuation: NativeContinuation?, current: () -> Boolean,
            validate: (LibraryImage, ImageContent) -> Unit): AnthropicTurn = preflight {
            require(blocks.size in 1..AnthropicBlockRequest.MAX_BLOCKS && files.size <= ImageLimits.MAX_BATCH)
            val user = blocks.toList()
            val sources = files.toList()
            require(sources.size == user.count { it is AnthropicUserBlock.Jpeg })
            fun active() {
                if (Thread.currentThread().isInterrupted || !current()) throw CancellationException()
            }
            val pinned = mutableListOf<NativeAttachment>()
            val attachments = AnthropicAttachments({ record, content ->
                active()
                validate(record, content)
                active()
            }) { _, id ->
                // Resolve only after request preflight. Own both arrays before validation and encoding.
                val source = sources.single { it.record.id == id }
                val file = source.content
                require(file.image.size <= ImageLimits.MAX_IMAGE_BYTES && file.thumbnail.size <= ImageLimits.MAX_THUMB_BYTES)
                val owned = ImageContent(file.image.copyOf(), file.thumbnail.copyOf(), file.width, file.height)
                NativeAttachment(source.scope, source.record, owned).also { pinned.add(it) }
            }
            AnthropicTurn(AnthropicBlockRequest(scope, user, maxTokens, attachments, continuation, ::active), pinned)
        }
    }

    /** Keep only canonical bytes and the same private snapshots that produced the wire body. */
    class Replay private constructor(
        val result: AnthropicResult.Completed,
        private val bytes: ByteArray,
        private val identity: AnthropicBlockRequest.Identity,
        private val files: List<NativeAttachment>,
    ) {
        /** Never export a mutable reference or strip attachments to fit the text archive. */
        fun textBytes(expected: ReplayScope, previous: NativeEntry?, slot: Int): ByteArray {
            require(files.isEmpty())
            return forArchive(expected, previous, slot) { _, _ -> error("unexpected image") }.first
        }

        fun forArchive(expected: ReplayScope, previous: NativeEntry?, slot: Int,
            validate: (LibraryImage, ImageContent) -> Unit): Pair<ByteArray, NativeExchange> {
            identity.checkImages()
            val appendTarget = identity.appendTarget
            if (previous == null) require(appendTarget == null)
            else requireNotNull(appendTarget).requireMatch(previous, slot)
            val attachments = AnthropicAttachments(validate) { _, id -> files.single { it.record.id == id } }
            val exchange = AnthropicReplayCodec.decode(expected, bytes, attachments)
            require(files.size == exchange.user.count { it is AnthropicUserBlock.Jpeg })
            return bytes.copyOf() to exchange
        }

        companion object {
            fun decodeText(expected: ReplayScope, bytes: ByteArray) =
                AnthropicReplayCodec.decode(expected, bytes, AnthropicAttachments { _, _ ->
                    throw IllegalArgumentException("Attachment reservation required")
                })

            fun verifyText(request: AnthropicBlockRequest, result: AnthropicResult): Replay {
                require(result is AnthropicResult.Completed && request.user.all { it is AnthropicUserBlock.Text })
                val bytes = AnthropicReplayCodec.encode(request, result)
                decodeText(request.scope, bytes)
                return Replay(result, bytes, request.token, emptyList())
            }

            suspend fun verify(turn: AnthropicTurn, result: AnthropicResult, current: () -> Boolean): Replay? {
                if (result !is AnthropicResult.Completed) return null
                return runInterruptible(Dispatchers.Default) {
                    try {
                        if (!current()) throw CancellationException()
                        val bytes = AnthropicReplayCodec.encode(turn.request, result)
                        // Already decoded on Android. A4a rechecks metadata and both digests on private copies.
                        val attachments = AnthropicAttachments({ _, _ ->
                            if (!current()) throw CancellationException()
                        }) { _, id -> turn.files.single { it.record.id == id } }
                        AnthropicReplayCodec.decode(turn.request.scope, bytes, attachments)
                        if (!current()) throw CancellationException()
                        Replay(result, bytes, turn.request.token, turn.files)
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (_: Exception) {
                        null
                    }
                }
            }
        }
    }
}
