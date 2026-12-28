package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.anthropic.AnthropicProblem.*
import io.github.grassified.wristprompt.auth.AnthropicKeyLease
import io.github.grassified.wristprompt.auth.AnthropicKeyRepository
import io.github.grassified.wristprompt.storage.SecureStorageException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import okio.BufferedSink
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

private fun failed(problem: AnthropicProblem) = AnthropicResult.Incomplete(problem, "")

private class MessagesBody(messages: AnthropicRequest) : RequestBody() {
    private val bytes = messages.body.encodeToByteArray()
    override fun contentType() = "application/json".toMediaType()
    override fun contentLength() = bytes.size.toLong()
    override fun isOneShot() = true
    override fun writeTo(sink: BufferedSink) { sink.write(bytes) }
}

/** One foreground operation per instance. Stop cancels the caller's own Job. */
internal class AnthropicTextTransport private constructor(
    private val keys: AnthropicKeyRepository,
    fixture: ((Request, Call) -> Response)?,
) {
    companion object {
        private const val ENABLED = false
        fun production(keys: AnthropicKeyRepository) = if (ENABLED) AnthropicTextTransport(keys, null) else null

        fun synthetic(keys: AnthropicKeyRepository, reply: (Request, Call) -> Response) =
            AnthropicTextTransport(keys, reply)
    }

    internal class Operation(val owner: Job, val epoch: Any, val authorized: () -> Boolean = { true },
        val beforeDispatch: () -> Boolean = { true }) {
        val dispatched = AtomicBoolean()

        fun claim(slot: AtomicReference<Operation?>, currentEpoch: () -> Any): Boolean {
            while (true) {
                // A replacement can claim the slot between the epoch read and the swap.
                // Only displace the exact operation observed before validating this lease.
                val previous = slot.get()
                if (epoch !== currentEpoch() || !authorized()) return false
                owner.ensureActive()
                if (slot.compareAndSet(previous, this)) {
                    previous?.owner?.cancel()
                    return true
                }
            }
        }
    }

    private val active = AtomicReference<Operation?>()
    private fun current(op: Operation) =
        active.get() === op && op.owner.isActive && keys.leaseEpoch.value === op.epoch && op.authorized()

    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .connectTimeout(10, TimeUnit.SECONDS).writeTimeout(10, TimeUnit.SECONDS)
        .readTimeout(25, TimeUnit.SECONDS).callTimeout(90, TimeUnit.SECONDS)
        .apply {
            if (fixture != null) addInterceptor {
                val op = it.request().tag() as Operation
                if (!current(op) || !op.beforeDispatch()) throw IOException()
                fixture(it.request(), it.call())
            }
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val op = request.tag() as Operation
            if (!current(op) || !op.beforeDispatch() || chain.call().isCanceled() || !op.dispatched.compareAndSet(false, true))
                throw IOException()
            chain.proceed(request)
        }.build()

    suspend fun stream(
        lease: AnthropicKeyLease,
        workspace: String,
        selected: NativeModel,
        messages: AnthropicRequest,
        previewDelta: (String) -> Unit,
    ) = streamOwned(lease, workspace, selected, messages, { true }) { previewDelta(it) }

    suspend fun streamOwned(
        lease: AnthropicKeyLease,
        workspace: String,
        selected: NativeModel,
        messages: AnthropicRequest,
        authorized: () -> Boolean,
        beforeDispatch: () -> Boolean = { true },
        previewDelta: suspend (String) -> Unit,
    ): AnthropicResult {
        if (!authorized()) return failed(CANCELLED)
        if (!selected.matches(workspace, lease)) return failed(CHECK_ACCESS)
        if (messages is AnthropicBlockRequest && !messages.scope.matches(lease, workspace)) return failed(CHECK_ACCESS)
        val images = messages is AnthropicBlockRequest && messages.user.any { it is AnthropicUserBlock.Jpeg }
        if (images && !selected.supportsImages) return failed(UNSUPPORTED)
        if (selected.id != messages.model.id) return failed(MODEL_MISMATCH)
        return try {
            coroutineScope {
                val op = Operation(coroutineContext.job, lease.epoch, {
                    authorized() && (!images || selected.supportsImages)
                }, beforeDispatch)
                // Claim the slot before the first suspension, including the vault read.
                if (!op.claim(active) { keys.leaseEpoch.value }) return@coroutineScope failed(CHECK_KEY)
                val retirement = launch {
                    keys.leaseEpoch.first { it !== lease.epoch }
                    op.owner.cancel()
                }
                try {
                    if (!keys.current(lease)) return@coroutineScope failed(CHECK_KEY)
                    ensureActive()
                    val request = Request.Builder().url("https://api.anthropic.com${AnthropicMessages.PATH}")
                        .tag(op).header("Authorization", "Bearer ${lease.key}")
                        .header("anthropic-version", AnthropicMessages.VERSION)
                        .header(WORKSPACE, workspace).header("Accept", "text/event-stream")
                        .header("Accept-Encoding", "identity").header("Content-Type", "application/json")
                        .post(withContext(Dispatchers.Default) { MessagesBody(messages) }).build()
                    val call = client.newCall(request)
                    val reader = async(Dispatchers.IO) {
                        if (!current(op)) throw CancellationException()
                        read(call, workspace, messages, op, previewDelta)
                    }
                    // Cancel the socket before structured concurrency waits for a blocked reader.
                    val result = try {
                        reader.await()
                    } finally {
                        if (!reader.isCompleted || reader.isCancelled) call.cancel()
                    }
                    keys.withCurrent(lease) {
                        op.owner.ensureActive()
                        if (active.compareAndSet(op, null)) result else failed(CANCELLED)
                    } ?: failed(CANCELLED)
                } finally {
                    retirement.cancel()
                    active.compareAndSet(op, null)
                }
            }
        } catch (_: CancellationException) {
            currentCoroutineContext().ensureActive()
            failed(CANCELLED)
        } catch (_: SecureStorageException) {
            failed(CHECK_STORAGE)
        }
    }

    private suspend fun read(
        call: Call,
        workspace: String,
        messages: AnthropicRequest,
        op: Operation,
        previewDelta: suspend (String) -> Unit,
    ): AnthropicResult {
        val stream = AnthropicStream(messages, op.owner)
        try {
            call.execute().use { response ->
                fun reject(problem: AnthropicProblem): AnthropicResult {
                    call.cancel()
                    return failed(problem)
                }
                if (!current(op)) return reject(CANCELLED)
                if (response.code != 200) return reject(AnthropicProblem.http(response.code))
                if (response.headers.values(WORKSPACE) != listOf(workspace)) return reject(CHECK_ACCESS)
                val encoding = response.headers.values("Content-Encoding")
                val type = response.headers.values("Content-Type").singleOrNull()
                if (type == null || !SSE.matches(type) ||
                    (encoding.isNotEmpty() && !encoding.singleOrNull().equals("identity", true))
                ) return reject(MALFORMED)

                val source = response.body.source()
                val buffer = ByteArray(8192)
                while (current(op)) {
                    val count = source.read(buffer)
                    if (!current(op)) return reject(CANCELLED)
                    if (call.isCanceled()) throw IOException()
                    if (count == -1) return@use
                    if (!stream.feed(buffer, count = count)) {
                        call.cancel()
                        return@use
                    }
                    val delta = stream.takePreviewDelta()
                    if (delta.isNotEmpty() && current(op)) previewDelta(delta)
                }
                return reject(CANCELLED)
            }
        } catch (_: IOException) {
            return stream.finish(transportInterrupted = true)
        }
        return stream.finish()
    }
}

private val SSE = Regex("""text/event-stream(?:\s*;\s*charset=(?:utf-8|"utf-8"))?""", RegexOption.IGNORE_CASE)
