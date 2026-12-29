package io.github.grassified.wristprompt.anthropic

import io.github.grassified.wristprompt.auth.AnthropicKeyLease
import io.github.grassified.wristprompt.auth.AnthropicKeyRepository
import io.github.grassified.wristprompt.protocol.decodeStreamObject
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.serialization.json.*
import okhttp3.*
import okhttp3.HttpUrl.Companion.toHttpUrl
import okio.Buffer
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume

internal const val WORKSPACE = "anthropic-workspace-id"
private const val LIMIT = 20
private const val MAX_BYTES = 256L * 1024
private val modelsUrl = "https://api.anthropic.com/v1/models".toHttpUrl()
internal fun validWorkspace(id: String) = id.length <= 128 && Regex("wrkspc_[a-zA-Z0-9]+").matches(id)

internal sealed interface NativeModel {
    val id: String
    val name: String
}

// Only the parser can mint a row. Never retain a key in picker state.
private class DiscoveredModel(
    override val id: String,
    override val name: String,
    val workspace: String,
    val epoch: Any,
    val owner: String,
    val generation: Long,
    val version: String,
    val images: Boolean,
    val discovery: AtomicBoolean,
) : NativeModel

internal val NativeModel.supportsImages: Boolean
    get() = this is DiscoveredModel && version == AnthropicMessages.VERSION && images && discovery.get()

internal fun NativeModel.matches(workspace: String, lease: AnthropicKeyLease) =
    this is DiscoveredModel && this.workspace == workspace && epoch === lease.epoch &&
        owner == lease.owner && generation == lease.generation

internal class CatalogFailure(val problem: AnthropicProblem) : Exception()
private fun fail(problem: AnthropicProblem = AnthropicProblem.MALFORMED): Nothing = throw CatalogFailure(problem)

private fun JsonObject.text(field: String) =
    (this[field] as? JsonPrimitive)?.takeIf { it.isString }?.content ?: fail()

private class Page(val rows: List<NativeModel>, val more: Boolean)

private fun parse(response: Response, workspace: String, lease: AnthropicKeyLease, current: AtomicBoolean): Page {
    if (response.code != 200) fail(AnthropicProblem.http(response.code))
    if (response.headers.values(WORKSPACE) != listOf(workspace)) fail(AnthropicProblem.CHECK_ACCESS)
    val encoding = response.headers.values("Content-Encoding")
    if (encoding.isNotEmpty() && !encoding.singleOrNull().equals("identity", true)) fail()
    val body = response.body
    if (body.contentLength() > MAX_BYTES) fail(AnthropicProblem.LIMIT)
    val buffer = Buffer()
    while (body.source().read(buffer, MAX_BYTES + 1 - buffer.size) != -1L) {
        if (buffer.size > MAX_BYTES) fail(AnthropicProblem.LIMIT)
    }
    val json = try {
        buffer.readByteArray().decodeToString(throwOnInvalidSequence = true)
    } catch (_: CharacterCodingException) {
        fail()
    }
    val root = decodeStreamObject(json)
    val data = root["data"] as? JsonArray ?: fail()
    if (data.size > LIMIT) fail(AnthropicProblem.LIMIT)
    val rows = data.map {
        val row = it as? JsonObject ?: fail()
        if (row.text("type") != "model") fail()
        val id = AnthropicModel(row.text("id")).id
        val name = row.text("display_name")
        if (name.length !in 1..160 || name.trim() != name ||
            name.any { c -> c.isISOControl() || Character.getType(c) == Character.FORMAT.toInt() ||
                c == '\u2028' || c == '\u2029' }) fail()
        val capabilities = row["capabilities"] as? JsonObject
        val input = capabilities?.get("image_input") as? JsonObject
        DiscoveredModel(id, name, workspace, lease.epoch, lease.owner, lease.generation,
            response.request.header("anthropic-version").orEmpty(), input?.get("supported") == JsonPrimitive(true), current)
    }
    val more = when (root["has_more"]) {
        JsonPrimitive(true) -> true
        JsonPrimitive(false) -> false
        else -> fail()
    }
    if (root["first_id"] != JsonPrimitive(rows.firstOrNull()?.id) ||
        root["last_id"] != JsonPrimitive(rows.lastOrNull()?.id) || (more && rows.isEmpty())) fail()
    return Page(rows, more)
}

internal class AnthropicCatalog private constructor(
    private val keys: AnthropicKeyRepository,
    fixture: ((Request, Call) -> Response)?,
) {
    companion object {
        // No runtime flag, intent or user setting can enable authenticated discovery in A2.
        private const val ENABLED = false
        fun production(keys: AnthropicKeyRepository) = if (ENABLED) AnthropicCatalog(keys, null) else null

        fun synthetic(keys: AnthropicKeyRepository, reply: (Request, Call) -> Response) =
            AnthropicCatalog(keys, reply)
    }

    // Refuse any second network exchange, including status-driven OkHttp follow-ups.
    private class Attempt(val epoch: Any) {
        val first = AtomicBoolean(true)
    }

    private val client = OkHttpClient.Builder()
        .followRedirects(false).followSslRedirects(false).retryOnConnectionFailure(false)
        .callTimeout(12, TimeUnit.SECONDS)
        .apply {
            // Application interceptor terminates fixture requests before DNS or network access.
            if (fixture != null) addInterceptor { fixture(it.request(), it.call()) }
        }
        .addNetworkInterceptor { chain ->
            val request = chain.request()
            val attempt = request.tag() as Attempt
            if (attempt.epoch !== keys.leaseEpoch.value || chain.call().isCanceled() ||
                !attempt.first.compareAndSet(true, false)) throw IOException()
            // Prevent OkHttp's 503 Retry-After: 0 follow-up.
            chain.proceed(request).newBuilder().removeHeader("Retry-After").build()
        }.build()

    private val discovery = AtomicReference<AtomicBoolean>()

    suspend fun load(lease: AnthropicKeyLease, workspace: String): List<NativeModel> {
        if (!validWorkspace(workspace)) fail(AnthropicProblem.CHECK_ACCESS)
        // Retire the prior receipt even on a failed refresh. Rows never capture the catalog or lease.
        val current = AtomicBoolean(true)
        discovery.getAndSet(current)?.set(false)
        return coroutineScope {
            val owner = coroutineContext.job
            val retirement = launch {
                keys.leaseEpoch.first { it !== lease.epoch }
                owner.cancel()
            }
            try {
                pages(lease, workspace, current)
            } finally {
                retirement.cancel()
            }
        }
    }

    private suspend fun pages(lease: AnthropicKeyLease, workspace: String, current: AtomicBoolean): List<NativeModel> {
        val rows = mutableListOf<NativeModel>()
        val seen = mutableSetOf<String>()
        repeat(10) {
            if (!keys.current(lease)) throw CancellationException()
            currentCoroutineContext().ensureActive()
            val url = modelsUrl.newBuilder().addQueryParameter("limit", LIMIT.toString())
            rows.lastOrNull()?.let { url.addQueryParameter("after_id", it.id) }
            val request = Request.Builder().url(url.build()).tag(Attempt(lease.epoch))
                .header("Authorization", "Bearer ${lease.key}")
                .header("anthropic-version", AnthropicMessages.VERSION)
                .header(WORKSPACE, workspace)
                .header("Accept", "application/json").header("Accept-Encoding", "identity").build()
            val page = read(request, workspace, lease, current)
            if (!keys.current(lease)) throw CancellationException()
            for (row in page.rows) {
                if (!seen.add(row.id)) fail()
                rows.add(row)
            }
            if (!page.more) return rows
        }
        fail(AnthropicProblem.LIMIT)
    }

    private suspend fun read(request: Request, workspace: String, lease: AnthropicKeyLease, current: AtomicBoolean): Page =
        suspendCancellableCoroutine<Result<Page>> { continuation ->
            val call = client.newCall(request)
            continuation.invokeOnCancellation { call.cancel() }
            if (!continuation.isActive || (request.tag() as Attempt).epoch !== keys.leaseEpoch.value) {
                continuation.cancel()
                return@suspendCancellableCoroutine
            }
            call.enqueue(object : Callback {
                override fun onFailure(call: Call, e: IOException) {
                    continuation.resume(Result.failure(CatalogFailure(AnthropicProblem.CHECK_CONNECTION)))
                }

                override fun onResponse(call: Call, response: Response) {
                    val result = response.use {
                        try {
                            Result.success(parse(it, workspace, lease, current))
                        } catch (e: Exception) {
                            call.cancel()
                            Result.failure(when (e) {
                                is CatalogFailure -> e
                                is IOException -> CatalogFailure(AnthropicProblem.CHECK_CONNECTION)
                                else -> CatalogFailure(AnthropicProblem.MALFORMED)
                            })
                        }
                    }
                    continuation.resume(result)
                }
            })
        }.getOrThrow()
}
